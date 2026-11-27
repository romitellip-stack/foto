package it.helvia.lezioni;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Environment;
import android.os.IBinder;
import android.os.PowerManager;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Lavora le lezioni in coda in background (anche a schermo spento), una alla volta. */
public class TranscribeService extends Service {

    private static final String CH = "lavorazione";
    private static final String CH_DONE = "completate";
    private static final int NOTIF_ID = 7;
    /** Durata di ogni parte inviata al modello. 20 minuti ≈ 4.000 parole: margine ampio sul limite di output. */
    static final long SEGMENT_MS = 20 * 60 * 1000L;

    private Thread worker;
    private PowerManager.WakeLock wakeLock;

    public static void start(Context c) {
        c.startForegroundService(new Intent(c, TranscribeService.class));
    }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CH, "Trascrizione in corso", NotificationManager.IMPORTANCE_LOW));
        nm.createNotificationChannel(new NotificationChannel(CH_DONE, "Trascrizioni completate", NotificationManager.IMPORTANCE_DEFAULT));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(NOTIF_ID, buildNotif("Preparazione…", 0, true), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        if (worker == null || !worker.isAlive()) {
            PowerManager pm = getSystemService(PowerManager.class);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HelviaLezioni:trascrizione");
            wakeLock.acquire(12 * 60 * 60 * 1000L);
            worker = new Thread(this::loop, "trascrizione");
            worker.start();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }

    private Notification buildNotif(String text, int progress, boolean indeterminate) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CH)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle("Helvia Lezioni")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setProgress(100, progress, indeterminate)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(pi)
                .build();
    }

    private void notifyProgress(String text, int progress) {
        getSystemService(NotificationManager.class).notify(NOTIF_ID, buildNotif(text, progress, false));
    }

    private void notifyDone(JobStore.Job job, boolean ok) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 1, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(this, CH_DONE)
                .setSmallIcon(ok ? android.R.drawable.stat_sys_download_done : android.R.drawable.stat_notify_error)
                .setContentTitle(ok ? "PDF pronto" : "Trascrizione non riuscita")
                .setContentText(ok ? job.title : job.error)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build();
        getSystemService(NotificationManager.class).notify(job.id.hashCode(), n);
    }

    // ------------------------------------------------------------------------------------------

    private void loop() {
        try {
            JobStore.Job job;
            while ((job = JobStore.next(this)) != null) {
                job.status = JobStore.RUNNING;
                job.error = "";
                JobStore.update(this, job);
                try {
                    process(job);
                    job.status = JobStore.DONE;
                    job.stage = "Completata";
                    job.progress = 100;
                    JobStore.update(this, job);
                    notifyDone(job, true);
                } catch (GeminiClient.CancelledException ce) {
                    job.status = JobStore.CANCELLED;
                    job.stage = "Annullata";
                    JobStore.update(this, job);
                } catch (Throwable t) {
                    job.status = JobStore.ERROR;
                    job.stage = "Errore";
                    job.error = t.getMessage() != null ? t.getMessage() : t.toString();
                    JobStore.update(this, job);
                    notifyDone(job, false);
                }
            }
        } finally {
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
    }

    private void stage(JobStore.Job job, String text, int progress) {
        job.stage = text;
        job.progress = Math.max(0, Math.min(100, progress));
        JobStore.update(this, job);
        notifyProgress(job.name + "\n" + text, job.progress);
    }

    private void process(final JobStore.Job job) throws Exception {
        final String key = Prefs.apiKey(this);
        if (key.isEmpty()) throw new IOException("Inserisci la chiave API Gemini nelle impostazioni");
        final GeminiClient api = new GeminiClient(key);
        if (Prefs.isRetired(job.model)) { job.model = Prefs.model(this); JobStore.update(this, job); }
        final GeminiClient.Cancel cancel = () -> JobStore.isCancelRequested(this, job.id);
        final Uri uri = Uri.parse(job.uri);
        File dir = JobStore.jobDir(this, job.id);

        stage(job, "Analisi della registrazione…", 1);
        if (job.durationMs <= 0) job.durationMs = readDuration(uri);

        // 1) Preparazione delle parti: conversione in WAV 16 kHz mono a blocchi di 20 minuti
        List<Part> parts = new ArrayList<>();
        File cache = new File(getCacheDir(), "parts_" + job.id);
        List<AudioSplitter.Chunk> chunks = null;
        String convError = null;
        if (!allSegmentsDone(dir, job)) {
            JobStore.deleteDir(cache);
            cache.mkdirs();
            final long totalUs = job.durationMs * 1000;
            stage(job, "Conversione dell'audio…", 2);
            try {
                chunks = Transcoder.toWavParts(this, uri, cache, SEGMENT_MS * 1000, doneUs -> {
                    String pct = totalUs > 0 ? " " + Math.min(100, (int) (doneUs * 100 / totalUs)) + "%" : " " + Prompts.hms(doneUs / 1000);
                    stage(job, "Conversione dell'audio…" + pct, 2 + (totalUs > 0 ? (int) (3 * doneUs / totalUs) : 0));
                }, cancel);
            } catch (GeminiClient.CancelledException ce) {
                throw ce;
            } catch (Exception e) {
                convError = e.getMessage();
                JobStore.deleteDir(cache);
                cache.mkdirs();
                try {
                    // piano B: divisione senza conversione
                    chunks = AudioSplitter.split(this, uri, cache, SEGMENT_MS * 1000, null, cancel);
                } catch (GeminiClient.CancelledException ce) {
                    throw ce;
                } catch (Exception e2) {
                    chunks = null;
                }
            }
        }
        if (chunks != null) {
            for (AudioSplitter.Chunk c : chunks) parts.add(Part.chunk(c));
            long last = chunks.get(chunks.size() - 1).endUs / 1000;
            if (last > 0) job.durationMs = last;
        } else {
            // piano C (o tutto già trascritto): file originale, intervalli di tempo
            long dur = job.durationMs > 0 ? job.durationMs : SEGMENT_MS;
            for (long s = 0; s < dur; s += SEGMENT_MS) parts.add(Part.range(s, Math.min(dur, s + SEGMENT_MS)));
            if (convError != null && !allSegmentsDone(dir, job)) {
                stage(job, "Conversione non riuscita (" + convError + "): invio il file originale…", 4);
            }
        }
        final String srcInfo = "formato " + Transcoder.sourceMime(this, uri) + (job.name.contains(".") ? ", ." + job.name.substring(job.name.lastIndexOf('.') + 1) : "");

        // 2) Trascrizione parte per parte (le parti già fatte vengono saltate: si riprende dopo un'interruzione)
        int n = parts.size();
        GeminiClient.UploadedFile wholeUploaded = null;
        String previousTail = "";
        try {
            for (int i = 0; i < n; i++) {
                if (cancel.isCancelled()) throw new GeminiClient.CancelledException();
                File seg = new File(dir, String.format(Locale.US, "seg_%03d.txt", i));
                final int base = 5 + i * 85 / n;
                final int span = Math.max(1, 85 / n);
                final String label = n > 1 ? "Parte " + (i + 1) + " di " + n : "Registrazione";
                if (seg.exists() && seg.length() > 0) {
                    previousTail = tail(readText(seg), 700);
                    continue;
                }
                Part p = parts.get(i);
                GeminiClient.UploadedFile up;
                boolean temp;
                if (p.chunk != null) {
                    final File f = p.chunk.file;
                    up = withRetry(job, label, () -> api.upload(() -> new FileInputStream(f), f.length(), p.chunk.mime,
                            job.name + " " + (p.index() + 1), (d, t) -> stage(job, label + " · caricamento " + (d * 100 / Math.max(1, t)) + "%", base + (int) (span * 0.4 * d / Math.max(1, t))), cancel));
                    temp = true;
                } else {
                    if (wholeUploaded == null) {
                        final long len = job.size > 0 ? job.size : querySize(uri);
                        final String mime = Prefs.geminiMime(job.mime, job.name);
                        wholeUploaded = withRetry(job, label, () -> api.upload(() -> openUri(uri), len, mime, job.name,
                                (d, t) -> stage(job, "Caricamento registrazione " + (d * 100 / Math.max(1, t)) + "%", base + (int) (span * 0.4 * d / Math.max(1, t))), cancel));
                    }
                    up = wholeUploaded;
                    temp = false;
                }
                try {
                    stage(job, label + " · elaborazione audio…", base + (int) (span * 0.45));
                    final GeminiClient.UploadedFile fUp = up;
                    withRetry(job, label, () -> { api.waitActive(fUp, cancel); return null; });
                    stage(job, label + " · trascrizione e correzione…", base + (int) (span * 0.55));
                    final String prompt = Prompts.segment(job, i, n, p.startMs, p.endMs, p.chunk == null && n > 1, previousTail);
                    String text;
                    try {
                        text = withRetry(job, label, () -> api.generate(job.model, Prompts.system(job), fUp, prompt));
                    } catch (GeminiClient.ApiException ae) {
                        if (ae.code == 400) throw new IOException(ae.getMessage() + " [" + label + ", " + fUp.mime + ", " + srcInfo + "]");
                        throw ae;
                    }
                    text = Prompts.cleanOutput(text);
                    writeText(seg, text);
                    previousTail = tail(text, 700);
                } finally {
                    if (temp) {
                        api.delete(up);
                        p.chunk.file.delete();
                    }
                }
            }
        } finally {
            if (wholeUploaded != null) api.delete(wholeUploaded);
        }
        JobStore.deleteDir(cache);

        // 3) Titolo, riassunto, concetti chiave
        StringBuilder full = new StringBuilder();
        List<String> segTexts = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            String t = readText(new File(dir, String.format(Locale.US, "seg_%03d.txt", i)));
            segTexts.add(t);
            full.append(t).append("\n\n");
        }
        String title = stripExt(job.name);
        String summaryBody = null;
        if (job.summary) {
            File sf = new File(dir, "summary.txt");
            String s;
            if (sf.exists() && sf.length() > 0) {
                s = readText(sf);
            } else {
                stage(job, "Riassunto e concetti chiave…", 92);
                final String sp = Prompts.summary(job, full.toString());
                s = withRetry(job, "Riassunto", () -> api.generate(job.model, null, null, sp));
                writeText(sf, s);
            }
            String[] lines = s.trim().split("\n", 2);
            if (lines[0].toUpperCase(Locale.ITALIAN).startsWith("TITOLO:")) {
                String t = lines[0].substring(7).trim().replace("**", "").replace("#", "");
                if (!t.isEmpty()) title = t;
                summaryBody = lines.length > 1 ? lines[1].trim() : "";
            } else {
                summaryBody = s.trim();
            }
        }
        job.title = title;

        // 4) PDF
        stage(job, "Creazione del PDF…", 97);
        List<PdfMaker.Section> sections = new ArrayList<>();
        if (summaryBody != null && !summaryBody.isEmpty()) sections.add(new PdfMaker.Section("Sintesi della lezione", null, summaryBody));
        for (int i = 0; i < n; i++) {
            String heading = i == 0 ? "Trascrizione" : null;
            String time = job.timestamps && n > 1 ? Prompts.hms(parts.get(i).startMs) : null;
            sections.add(new PdfMaker.Section(heading, time, segTexts.get(i)));
        }
        String date = new SimpleDateFormat("d MMMM yyyy", Locale.ITALIAN).format(new Date());
        StringBuilder sub = new StringBuilder();
        if (!job.subject.isEmpty()) sub.append(job.subject).append("  ·  ");
        sub.append(date);
        if (job.durationMs > 0) sub.append("  ·  durata ").append(Prompts.hms(job.durationMs));
        sub.append("\nFile: ").append(job.name);
        String note = job.markRecon
                ? "Trascrizione corretta con intelligenza artificiale. Le parole tra [parentesi quadre] sono state ricostruite dal contesto perché l'audio non era chiaro: verificale."
                : "Trascrizione corretta con intelligenza artificiale: verifica sempre i passaggi importanti.";
        File tmpPdf = new File(dir, "lezione.pdf");
        OutputStream os = new FileOutputStream(tmpPdf);
        try {
            new PdfMaker(job.markRecon).write(title, sub.toString(), note, sections, os);
        } finally {
            os.close();
        }
        job.pdfUri = saveToDownloads(tmpPdf, safeName(title) + ".pdf").toString();
        tmpPdf.delete();
    }

    // ------------------------------------------------------------------------------------------

    private static final class Part {
        AudioSplitter.Chunk chunk;
        long startMs, endMs;
        int idx;
        static Part whole(long s, long e) { Part p = new Part(); p.startMs = s; p.endMs = e; return p; }
        static Part range(long s, long e) { return whole(s, e); }
        static Part chunk(AudioSplitter.Chunk c) {
            Part p = new Part(); p.chunk = c; p.startMs = c.startUs / 1000; p.endMs = c.endUs / 1000; return p;
        }
        int index() { return (int) (startMs / SEGMENT_MS); }
    }

    private interface Call<T> { T run() throws Exception; }

    /** Riprova automaticamente su errori temporanei (rete, limiti di utilizzo, server occupato). */
    private <T> T withRetry(JobStore.Job job, String label, Call<T> call) throws Exception {
        int attempt = 0;
        while (true) {
            try {
                return call.run();
            } catch (GeminiClient.CancelledException ce) {
                throw ce;
            } catch (Exception e) {
                boolean retry = (e instanceof GeminiClient.ApiException) ? ((GeminiClient.ApiException) e).retryable()
                        : (e instanceof IOException);
                if (!retry || attempt >= 7) throw e;
                attempt++;
                long wait = Math.min(300, 15L * (1L << Math.min(attempt, 5)));
                for (long s = wait; s > 0; s--) {
                    if (JobStore.isCancelRequested(this, job.id)) throw new GeminiClient.CancelledException();
                    job.stage = label + " · nuovo tentativo tra " + s + " s (" + shortMsg(e) + ")";
                    if (s % 5 == 0 || s == wait) JobStore.update(this, job);
                    Thread.sleep(1000);
                }
            }
        }
    }

    private static String shortMsg(Exception e) {
        String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        return m.length() > 80 ? m.substring(0, 80) + "…" : m;
    }

    private boolean allSegmentsDone(File dir, JobStore.Job job) {
        long dur = job.durationMs;
        if (dur <= 0) return false;
        int n = (int) Math.max(1, (dur + SEGMENT_MS - 1) / SEGMENT_MS);
        for (int i = 0; i < n; i++) {
            File f = new File(dir, String.format(Locale.US, "seg_%03d.txt", i));
            if (!f.exists() || f.length() == 0) return false;
        }
        return true;
    }

    private long readDuration(Uri uri) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(this, uri);
            String d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            return d == null ? 0 : Long.parseLong(d);
        } catch (Exception e) {
            return 0;
        } finally {
            try { r.release(); } catch (Exception ignored) { }
        }
    }

    private InputStream openUri(Uri uri) throws IOException {
        InputStream in = getContentResolver().openInputStream(uri);
        if (in == null) throw new IOException("Impossibile aprire la registrazione: è stata spostata o cancellata?");
        return in;
    }

    private long querySize(Uri uri) throws IOException {
        try (android.os.ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(uri, "r")) {
            if (pfd != null && pfd.getStatSize() > 0) return pfd.getStatSize();
        }
        throw new IOException("Impossibile leggere la dimensione del file");
    }

    private Uri saveToDownloads(File src, String displayName) throws IOException {
        ContentResolver cr = getContentResolver();
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, displayName);
        v.put(MediaStore.MediaColumns.MIME_TYPE, "application/pdf");
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Lezioni");
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri out = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        if (out == null) throw new IOException("Impossibile salvare il PDF nella cartella Download");
        try (InputStream in = new FileInputStream(src); OutputStream os = cr.openOutputStream(out)) {
            if (os == null) throw new IOException("Impossibile scrivere il PDF");
            byte[] b = new byte[65536];
            int r;
            while ((r = in.read(b)) > 0) os.write(b, 0, r);
        }
        v.clear();
        v.put(MediaStore.MediaColumns.IS_PENDING, 0);
        cr.update(out, v, null, null);
        return out;
    }

    static String readText(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            byte[] b = new byte[(int) f.length()];
            int off = 0, r;
            while (off < b.length && (r = in.read(b, off, b.length - off)) > 0) off += r;
            return new String(b, 0, off, StandardCharsets.UTF_8);
        }
    }

    static void writeText(File f, String s) throws IOException {
        File tmp = new File(f.getPath() + ".tmp");
        try (OutputStream os = new FileOutputStream(tmp)) {
            os.write(s.getBytes(StandardCharsets.UTF_8));
        }
        if (!tmp.renameTo(f)) throw new IOException("Impossibile salvare il testo");
    }

    private static String tail(String s, int n) {
        return s.length() <= n ? s : s.substring(s.length() - n);
    }

    static String stripExt(String name) {
        int i = name.lastIndexOf('.');
        return i > 0 ? name.substring(0, i) : name;
    }

    private static String safeName(String s) {
        String r = s.replaceAll("[\\\\/:*?\"<>|\\n\\r\\t]", " ").replaceAll("\\s+", " ").trim();
        if (r.length() > 80) r = r.substring(0, 80).trim();
        return r.isEmpty() ? "Lezione" : r;
    }
}
