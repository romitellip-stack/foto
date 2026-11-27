package it.helvia.lezioni;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * Converte qualsiasi registrazione leggibile dal telefono in parti WAV 16 kHz mono 16 bit:
 * il formato più semplice e sicuro per la Gemini API (è anche la qualità che usa internamente per il parlato).
 */
public final class Transcoder {

    public static final int OUT_RATE = 16000;

    public static String sourceMime(Context ctx, Uri uri) {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(ctx, uri, null);
            for (int i = 0; i < ex.getTrackCount(); i++) {
                String m = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("audio/")) return m;
            }
            return "nessuna traccia audio";
        } catch (Exception e) {
            return "non leggibile";
        } finally {
            ex.release();
        }
    }

    public static List<AudioSplitter.Chunk> toWavParts(Context ctx, Uri uri, File outDir, long segmentUs,
                                                       AudioSplitter.Progress progress, GeminiClient.Cancel cancel) throws IOException {
        MediaExtractor ex = new MediaExtractor();
        MediaCodec dec = null;
        WavOut out = null;
        List<AudioSplitter.Chunk> chunks = new ArrayList<>();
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
            ex.selectTrack(track);
            String mime = fmt.getString(MediaFormat.KEY_MIME);

            int srcRate = fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 44100;
            int srcCh = fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ? fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 1;
            int pcmEnc = AudioFormat.ENCODING_PCM_16BIT;

            boolean raw = "audio/raw".equals(mime);
            if (raw && fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) pcmEnc = fmt.getInteger(MediaFormat.KEY_PCM_ENCODING);
            if (!raw) {
                dec = MediaCodec.createDecoderByType(mime);
                dec.configure(fmt, null, null, 0);
                dec.start();
            }

            // ricampionamento lineare in streaming
            double step = srcRate / (double) OUT_RATE;
            double phase = 0;
            float prev = 0;
            long outSamples = 0;
            long segSamples = segmentUs * OUT_RATE / 1000000L;
            int index = 0;
            short[] block = new short[8192];
            int blockN = 0;

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            ByteBuffer rawBuf = raw ? ByteBuffer.allocateDirect(1 << 20) : null;
            boolean inEOS = false, outEOS = false;
            long loops = 0;

            while (!outEOS) {
                ByteBuffer pcm = null;
                if (raw) {
                    rawBuf.clear();
                    int n = ex.readSampleData(rawBuf, 0);
                    if (n < 0) { outEOS = true; }
                    else { rawBuf.position(0); rawBuf.limit(n); pcm = rawBuf; ex.advance(); }
                } else {
                    if (!inEOS) {
                        int i = dec.dequeueInputBuffer(2000);
                        if (i >= 0) {
                            ByteBuffer b = dec.getInputBuffer(i);
                            int n = ex.readSampleData(b, 0);
                            if (n < 0) {
                                dec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inEOS = true;
                            } else {
                                dec.queueInputBuffer(i, 0, n, Math.max(0, ex.getSampleTime()), 0);
                                ex.advance();
                            }
                        }
                    }
                    int o = dec.dequeueOutputBuffer(info, 2000);
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        MediaFormat of = dec.getOutputFormat();
                        if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) srcRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                        if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) srcCh = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                        if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) pcmEnc = of.getInteger(MediaFormat.KEY_PCM_ENCODING);
                        step = srcRate / (double) OUT_RATE;
                        continue;
                    }
                    if (o < 0) continue;
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outEOS = true;
                    ByteBuffer ob = dec.getOutputBuffer(o);
                    if (ob != null && info.size > 0) {
                        ob.position(info.offset);
                        ob.limit(info.offset + info.size);
                        pcm = ob;
                    }
                    if (pcm == null) { dec.releaseOutputBuffer(o, false); continue; }
                    // elaboriamo subito e rilasciamo il buffer
                    Object[] res = process(pcm, pcmEnc, srcCh, step, phase, prev, block, blockN);
                    dec.releaseOutputBuffer(o, false);
                    phase = (Double) res[0]; prev = (Float) res[1]; blockN = (Integer) res[2];
                    block = (short[]) res[3];
                    pcm = null;
                }
                if (pcm != null) {
                    Object[] res = process(pcm, pcmEnc, srcCh, step, phase, prev, block, blockN);
                    phase = (Double) res[0]; prev = (Float) res[1]; blockN = (Integer) res[2];
                    block = (short[]) res[3];
                }

                // scrittura del blocco nelle parti da N minuti
                int off = 0;
                while (off < blockN) {
                    if (out == null) {
                        out = new WavOut(new File(outDir, String.format("part_%03d.wav", index++)));
                    }
                    long room = segSamples - out.samples;
                    int k = (int) Math.min(room, blockN - off);
                    out.write(block, off, k);
                    off += k;
                    outSamples += k;
                    if (out.samples >= segSamples) {
                        long end = outSamples * 1000000L / OUT_RATE;
                        out.close();
                        chunks.add(new AudioSplitter.Chunk(out.file, "audio/wav", end - out.samples * 1000000L / OUT_RATE, end));
                        out = null;
                    }
                }
                blockN = 0;

                if ((++loops & 255) == 0) {
                    if (progress != null) progress.onProgress(outSamples * 1000000L / OUT_RATE);
                    if (cancel != null && cancel.isCancelled()) throw new GeminiClient.CancelledException();
                }
            }
            if (out != null) {
                long end = outSamples * 1000000L / OUT_RATE;
                long start = end - out.samples * 1000000L / OUT_RATE;
                boolean tiny = out.samples < OUT_RATE; // meno di 1 secondo: si scarta
                out.close();
                if (tiny && !chunks.isEmpty()) out.file.delete();
                else chunks.add(new AudioSplitter.Chunk(out.file, "audio/wav", start, end));
                out = null;
            }
            if (chunks.isEmpty() || outSamples < OUT_RATE / 2) throw new IOException("Il file audio è vuoto o non contiene suono leggibile");
            return chunks;
        } finally {
            if (out != null) try { out.close(); } catch (Exception ignored) { }
            if (dec != null) try { dec.stop(); } catch (Exception ignored) { }
            if (dec != null) dec.release();
            ex.release();
        }
    }

    /** PCM (16 bit, 8 bit o float, N canali) → mono 16 kHz. Restituisce {phase, prev, blockN, block}. */
    private static Object[] process(ByteBuffer pcm, int enc, int ch, double step, double phase, float prev,
                                    short[] block, int blockN) {
        pcm.order(ByteOrder.nativeOrder());
        int bytesPerSample = enc == AudioFormat.ENCODING_PCM_FLOAT ? 4 : enc == AudioFormat.ENCODING_PCM_8BIT ? 1 : 2;
        int frames = pcm.remaining() / (bytesPerSample * Math.max(1, ch));
        int need = blockN + (int) (frames / step) + 8;
        if (block.length < need) {
            short[] nb = new short[need * 2];
            System.arraycopy(block, 0, nb, 0, blockN);
            block = nb;
        }
        int base = pcm.position();
        for (int f = 0; f < frames; f++) {
            float sum = 0;
            for (int c = 0; c < ch; c++) {
                int pos = base + (f * ch + c) * bytesPerSample;
                float v;
                if (bytesPerSample == 2) v = pcm.getShort(pos) / 32768f;
                else if (bytesPerSample == 4) v = pcm.getFloat(pos);
                else v = ((pcm.get(pos) & 0xFF) - 128) / 128f;
                sum += v;
            }
            float s = sum / Math.max(1, ch);
            while (phase < 1.0) {
                float v = prev + (s - prev) * (float) phase;
                int iv = Math.round(v * 32767f);
                if (iv > 32767) iv = 32767; else if (iv < -32768) iv = -32768;
                if (blockN >= block.length) {
                    short[] nb = new short[block.length * 2];
                    System.arraycopy(block, 0, nb, 0, blockN);
                    block = nb;
                }
                block[blockN++] = (short) iv;
                phase += step;
            }
            phase -= 1.0;
            prev = s;
        }
        return new Object[]{phase, prev, blockN, block};
    }

    private static final class WavOut {
        final File file;
        final OutputStream os;
        long samples;
        private final byte[] tmp = new byte[16384 * 2];

        WavOut(File f) throws IOException {
            file = f;
            os = new BufferedOutputStream(new FileOutputStream(f), 1 << 16);
            os.write(new byte[44]);
        }

        void write(short[] s, int off, int n) throws IOException {
            while (n > 0) {
                int k = Math.min(n, tmp.length / 2);
                for (int i = 0; i < k; i++) {
                    short v = s[off + i];
                    tmp[2 * i] = (byte) (v & 0xFF);
                    tmp[2 * i + 1] = (byte) ((v >> 8) & 0xFF);
                }
                os.write(tmp, 0, k * 2);
                off += k; n -= k; samples += k;
            }
        }

        void close() throws IOException {
            os.close();
            RandomAccessFile raf = new RandomAccessFile(file, "rw");
            raf.write(AudioSplitter.wavHeader(samples * 2, OUT_RATE, 1, 16, false));
            raf.close();
        }
    }
}
