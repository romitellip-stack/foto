package it.helvia.lezioni;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * Divide una registrazione lunga in parti da N minuti SENZA ricodificare l'audio
 * (copia i pacchetti così come sono: veloce e senza perdita di qualità).
 * Supporta m4a/aac/3gp (→ .m4a), mp3 (→ .mp3), opus/vorbis/ogg/webm (→ .webm), wav (→ .wav).
 */
public final class AudioSplitter {

    public static final class Chunk {
        public final File file;
        public final String mime;
        public final long startUs, endUs;
        Chunk(File file, String mime, long startUs, long endUs) {
            this.file = file; this.mime = mime; this.startUs = startUs; this.endUs = endUs;
        }
    }

    public interface Progress { void onProgress(long doneUs); }

    private enum Kind { MP4, MP3, WEBM, WAV }

    private interface Writer {
        void write(ByteBuffer buf, MediaCodec.BufferInfo info) throws IOException;
        void close() throws IOException;
    }

    /** @return le parti, oppure null se il formato non si può dividere senza ricodifica. */
    public static List<Chunk> split(Context ctx, Uri uri, File outDir, long segmentUs,
                                    Progress progress, GeminiClient.Cancel cancel) throws IOException {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(ctx, uri, null);
            int track = -1;
            MediaFormat fmt = null;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String m = f.getString(MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("audio/")) { track = i; fmt = f; break; }
            }
            if (track < 0) throw new IOException("Nel file non c'è una traccia audio");
            String mime = fmt.getString(MediaFormat.KEY_MIME);
            Kind kind;
            if (mime.equals("audio/mp4a-latm") || mime.equals("audio/3gpp") || mime.equals("audio/amr-wb")) kind = Kind.MP4;
            else if (mime.equals("audio/mpeg")) kind = Kind.MP3;
            else if (mime.equals("audio/opus") || mime.equals("audio/vorbis")) kind = Kind.WEBM;
            else if (mime.equals("audio/raw")) kind = Kind.WAV;
            else return null;

            ex.selectTrack(track);
            int maxSize = fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE) ? fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) : 0;
            ByteBuffer buf = ByteBuffer.allocateDirect(Math.max(maxSize, 2 * 1024 * 1024));
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

            List<Chunk> chunks = new ArrayList<>();
            Writer w = null;
            File cur = null;
            long chunkStart = 0, lastTime = 0;
            int index = 0;
            long loops = 0;

            while (true) {
                buf.clear();
                int n = ex.readSampleData(buf, 0);
                if (n < 0) break;
                long t = ex.getSampleTime();
                if (t < 0) t = lastTime;
                if (w == null || t >= chunkStart + segmentUs) {
                    if (w != null) {
                        w.close();
                        chunks.add(new Chunk(cur, outMime(kind), chunkStart, t));
                        chunkStart = chunkStart + segmentUs;
                        while (t >= chunkStart + segmentUs) chunkStart += segmentUs;
                    } else {
                        chunkStart = 0;
                    }
                    cur = new File(outDir, String.format("part_%03d.%s", index++, ext(kind)));
                    w = openWriter(kind, cur, fmt);
                }
                info.offset = 0;
                info.size = n;
                info.presentationTimeUs = Math.max(0, t - chunkStart);
                info.flags = (ex.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                buf.position(0);
                buf.limit(n);
                w.write(buf, info);
                lastTime = t;
                if ((++loops & 1023) == 0) {
                    if (progress != null) progress.onProgress(t);
                    if (cancel != null && cancel.isCancelled()) { w.close(); throw new GeminiClient.CancelledException(); }
                }
                ex.advance();
            }
            if (w != null) {
                w.close();
                chunks.add(new Chunk(cur, outMime(kind), chunkStart, lastTime));
            }
            if (chunks.isEmpty()) throw new IOException("Il file audio è vuoto");
            return chunks;
        } finally {
            ex.release();
        }
    }

    private static String ext(Kind k) {
        switch (k) { case MP3: return "mp3"; case WEBM: return "webm"; case WAV: return "wav"; default: return "m4a"; }
    }

    private static String outMime(Kind k) {
        switch (k) { case MP3: return "audio/mp3"; case WEBM: return "audio/webm"; case WAV: return "audio/wav"; default: return "audio/m4a"; }
    }

    private static Writer openWriter(Kind kind, File f, MediaFormat fmt) throws IOException {
        if (kind == Kind.MP3) {
            final OutputStream os = new BufferedOutputStream(new FileOutputStream(f), 1 << 16);
            final byte[] tmp = new byte[64 * 1024];
            return new Writer() {
                public void write(ByteBuffer b, MediaCodec.BufferInfo i) throws IOException {
                    byte[] arr = i.size <= tmp.length ? tmp : new byte[i.size];
                    b.get(arr, 0, i.size);
                    os.write(arr, 0, i.size);
                }
                public void close() throws IOException { os.close(); }
            };
        }
        if (kind == Kind.WAV) {
            final int rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
            final int ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            int enc = fmt.containsKey(MediaFormat.KEY_PCM_ENCODING) ? fmt.getInteger(MediaFormat.KEY_PCM_ENCODING) : AudioFormat.ENCODING_PCM_16BIT;
            final int bits = enc == AudioFormat.ENCODING_PCM_8BIT ? 8 : enc == AudioFormat.ENCODING_PCM_FLOAT ? 32 : 16;
            final boolean isFloat = enc == AudioFormat.ENCODING_PCM_FLOAT;
            final File file = f;
            final OutputStream os = new BufferedOutputStream(new FileOutputStream(f), 1 << 16);
            os.write(new byte[44]);
            final byte[] tmp = new byte[256 * 1024];
            final long[] total = {0};
            return new Writer() {
                public void write(ByteBuffer b, MediaCodec.BufferInfo i) throws IOException {
                    byte[] arr = i.size <= tmp.length ? tmp : new byte[i.size];
                    b.get(arr, 0, i.size);
                    os.write(arr, 0, i.size);
                    total[0] += i.size;
                }
                public void close() throws IOException {
                    os.close();
                    RandomAccessFile raf = new RandomAccessFile(file, "rw");
                    raf.write(wavHeader(total[0], rate, ch, bits, isFloat));
                    raf.close();
                }
            };
        }
        final MediaMuxer mux = new MediaMuxer(f.getAbsolutePath(), kind == Kind.WEBM
                ? MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM : MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        final int t = mux.addTrack(fmt);
        mux.start();
        return new Writer() {
            public void write(ByteBuffer b, MediaCodec.BufferInfo i) { mux.writeSampleData(t, b, i); }
            public void close() {
                try { mux.stop(); } catch (Exception ignored) { }
                mux.release();
            }
        };
    }

    private static byte[] wavHeader(long dataLen, int rate, int ch, int bits, boolean isFloat) {
        ByteBuffer h = ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        int byteRate = rate * ch * bits / 8;
        h.put("RIFF".getBytes()).putInt((int) Math.min(0xFFFFFFFFL, dataLen + 36)).put("WAVE".getBytes());
        h.put("fmt ".getBytes()).putInt(16).putShort((short) (isFloat ? 3 : 1)).putShort((short) ch)
                .putInt(rate).putInt(byteRate).putShort((short) (ch * bits / 8)).putShort((short) bits);
        h.put("data".getBytes()).putInt((int) Math.min(0xFFFFFFFFL, dataLen));
        return h.array();
    }
}
