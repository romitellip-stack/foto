package it.helvia.lezioni;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** Elenco delle lezioni da trascrivere, salvato sul telefono (sopravvive a chiusure e riavvii). */
public final class JobStore {

    public static final String QUEUED = "queued";
    public static final String RUNNING = "running";
    public static final String DONE = "done";
    public static final String ERROR = "error";
    public static final String CANCELLED = "cancelled";

    public static final class Job {
        public String id;
        public String uri;
        public String name;
        public String mime;
        public long size;
        public String subject = "";
        public String model;
        public boolean markRecon = true;
        public boolean summary = true;
        public boolean timestamps = true;
        public String status = QUEUED;
        public String stage = "In coda";
        public int progress;
        public String error = "";
        public String pdfUri = "";
        public String title = "";
        public long durationMs;
        public long created;
        public boolean cancelRequested;

        JSONObject toJson() throws Exception {
            JSONObject o = new JSONObject();
            o.put("id", id); o.put("uri", uri); o.put("name", name); o.put("mime", mime);
            o.put("size", size); o.put("subject", subject); o.put("model", model);
            o.put("markRecon", markRecon); o.put("summary", summary); o.put("timestamps", timestamps);
            o.put("status", status); o.put("stage", stage); o.put("progress", progress);
            o.put("error", error); o.put("pdfUri", pdfUri); o.put("title", title);
            o.put("durationMs", durationMs); o.put("created", created);
            o.put("cancelRequested", cancelRequested);
            return o;
        }

        static Job fromJson(JSONObject o) {
            Job j = new Job();
            j.id = o.optString("id"); j.uri = o.optString("uri"); j.name = o.optString("name");
            j.mime = o.optString("mime"); j.size = o.optLong("size"); j.subject = o.optString("subject");
            j.model = o.optString("model", "gemini-3.8-flash");
            j.markRecon = o.optBoolean("markRecon", true); j.summary = o.optBoolean("summary", true);
            j.timestamps = o.optBoolean("timestamps", true);
            j.status = o.optString("status", QUEUED); j.stage = o.optString("stage");
            j.progress = o.optInt("progress"); j.error = o.optString("error");
            j.pdfUri = o.optString("pdfUri"); j.title = o.optString("title");
            j.durationMs = o.optLong("durationMs"); j.created = o.optLong("created");
            j.cancelRequested = o.optBoolean("cancelRequested");
            return j;
        }
    }

    private static final Object LOCK = new Object();
    private static volatile long version = 1;

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences("jobs", Context.MODE_PRIVATE);
    }

    public static long version() { return version; }

    public static List<Job> all(Context c) {
        synchronized (LOCK) {
            List<Job> list = new ArrayList<>();
            try {
                JSONArray a = new JSONArray(prefs(c).getString("list", "[]"));
                for (int i = 0; i < a.length(); i++) list.add(Job.fromJson(a.getJSONObject(i)));
            } catch (Exception ignored) { }
            return list;
        }
    }

    private static void saveAll(Context c, List<Job> list) {
        try {
            JSONArray a = new JSONArray();
            for (Job j : list) a.put(j.toJson());
            prefs(c).edit().putString("list", a.toString()).commit();
            version++;
        } catch (Exception ignored) { }
    }

    public static Job get(Context c, String id) {
        for (Job j : all(c)) if (j.id.equals(id)) return j;
        return null;
    }

    public static void add(Context c, Job job) {
        synchronized (LOCK) {
            List<Job> list = all(c);
            list.add(0, job);
            saveAll(c, list);
        }
    }

    /** Salva i campi di avanzamento senza perdere un'eventuale richiesta di annullamento fatta nel frattempo. */
    public static void update(Context c, Job job) {
        synchronized (LOCK) {
            List<Job> list = all(c);
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).id.equals(job.id)) {
                    job.cancelRequested = job.cancelRequested || list.get(i).cancelRequested;
                    list.set(i, job);
                    saveAll(c, list);
                    return;
                }
            }
        }
    }

    public static boolean isCancelRequested(Context c, String id) {
        Job j = get(c, id);
        return j == null || j.cancelRequested;
    }

    public static void requestCancel(Context c, String id) {
        synchronized (LOCK) {
            List<Job> list = all(c);
            for (Job j : list) {
                if (j.id.equals(id)) {
                    j.cancelRequested = true;
                    if (QUEUED.equals(j.status)) { j.status = CANCELLED; j.stage = "Annullata"; }
                }
            }
            saveAll(c, list);
        }
    }

    public static void retry(Context c, String id, String model) {
        synchronized (LOCK) {
            List<Job> list = all(c);
            for (Job j : list) {
                if (j.id.equals(id)) {
                    j.status = QUEUED; j.stage = "In coda"; j.error = ""; j.cancelRequested = false;
                    j.model = model;
                }
            }
            saveAll(c, list);
        }
    }

    public static void remove(Context c, String id) {
        synchronized (LOCK) {
            List<Job> list = all(c);
            for (int i = list.size() - 1; i >= 0; i--) {
                if (!list.get(i).id.equals(id)) continue;
                // copia privata di un audio condiviso da un'altra app: si cancella insieme alla lezione
                String u = list.get(i).uri;
                if (u != null && u.startsWith("file://") && u.contains(c.getFilesDir().getAbsolutePath())) {
                    new File(android.net.Uri.parse(u).getPath()).delete();
                }
                list.remove(i);
            }
            saveAll(c, list);
        }
        deleteDir(jobDir(c, id));
    }

    /** Prossima lezione da lavorare (le più vecchie per prime). Quelle interrotte riprendono da dove erano. */
    public static Job next(Context c) {
        List<Job> list = all(c);
        for (int i = list.size() - 1; i >= 0; i--) {
            Job j = list.get(i);
            if ((QUEUED.equals(j.status) || RUNNING.equals(j.status)) && !j.cancelRequested) return j;
        }
        return null;
    }

    public static File jobDir(Context c, String id) {
        File d = new File(c.getFilesDir(), "jobs/" + id);
        if (!d.exists()) d.mkdirs();
        return d;
    }

    public static void deleteDir(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteDir(k);
        f.delete();
    }
}
