package it.helvia.lezioni;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** Client minimale per la Gemini API (Files API + generateContent), solo librerie di sistema. */
public final class GeminiClient {

    private static final String BASE = "https://generativelanguage.googleapis.com";

    public interface Progress { void onProgress(long done, long total); }
    public interface Cancel { boolean isCancelled(); }

    public interface StreamSource { InputStream open() throws IOException; }

    public static final class ApiException extends IOException {
        public final int code;
        public ApiException(int code, String msg) { super(msg); this.code = code; }
        public boolean retryable() { return code == 408 || code == 429 || code >= 500; }
    }

    public static final class CancelledException extends IOException {
        public CancelledException() { super("Annullata"); }
    }

    public static final class UploadedFile {
        public final String name, uri, mime;
        UploadedFile(String name, String uri, String mime) { this.name = name; this.uri = uri; this.mime = mime; }
    }

    private final String apiKey;

    public GeminiClient(String apiKey) { this.apiKey = apiKey.trim(); }

    private HttpURLConnection open(String url, String method) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(30000);
        c.setReadTimeout(15 * 60 * 1000);
        c.setRequestProperty("x-goog-api-key", apiKey);
        return c;
    }

    private static String readAll(InputStream in) throws IOException {
        if (in == null) return "";
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] b = new byte[16384];
        int n;
        while ((n = in.read(b)) > 0) bo.write(b, 0, n);
        in.close();
        return new String(bo.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String readResponse(HttpURLConnection c) throws IOException {
        int code = c.getResponseCode();
        if (code >= 200 && code < 300) return readAll(c.getInputStream());
        String body = readAll(c.getErrorStream());
        String msg = body;
        try {
            JSONObject e = new JSONObject(body).getJSONObject("error");
            msg = e.optString("message", body);
        } catch (Exception ignored) { }
        throw new ApiException(code, friendly(code, msg));
    }

    private static String friendly(int code, String msg) {
        if (code == 400 && msg.toLowerCase().contains("api key")) return "Chiave API non valida. Controllala nelle impostazioni.";
        if (code == 403) return "Accesso negato dalla Gemini API (chiave o permessi): " + msg;
        if (code == 404) return "Modello non trovato: scegli un altro modello nelle impostazioni. (" + msg + ")";
        if (code == 429) return "Limite di utilizzo raggiunto, riprovo tra poco. (" + msg + ")";
        return "Errore " + code + ": " + msg;
    }

    private static void writeJson(HttpURLConnection c, JSONObject body) throws IOException {
        byte[] data = body.toString().getBytes(StandardCharsets.UTF_8);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        c.setFixedLengthStreamingMode(data.length);
        OutputStream os = c.getOutputStream();
        os.write(data);
        os.close();
    }

    /** Caricamento "resumable" in un'unica sessione, con avanzamento. */
    public UploadedFile upload(StreamSource src, long length, String mime, String displayName,
                               Progress progress, Cancel cancel) throws Exception {
        HttpURLConnection c = open(BASE + "/upload/v1beta/files", "POST");
        c.setRequestProperty("X-Goog-Upload-Protocol", "resumable");
        c.setRequestProperty("X-Goog-Upload-Command", "start");
        c.setRequestProperty("X-Goog-Upload-Header-Content-Length", String.valueOf(length));
        c.setRequestProperty("X-Goog-Upload-Header-Content-Type", mime);
        JSONObject meta = new JSONObject().put("file", new JSONObject().put("display_name", displayName));
        writeJson(c, meta);
        int code = c.getResponseCode();
        if (code < 200 || code >= 300) readResponse(c);
        String uploadUrl = c.getHeaderField("x-goog-upload-url");
        if (uploadUrl == null) uploadUrl = c.getHeaderField("X-Goog-Upload-URL");
        c.disconnect();
        if (uploadUrl == null) throw new IOException("La Gemini API non ha restituito l'indirizzo di caricamento");

        HttpURLConnection u = open(uploadUrl, "POST");
        u.setDoOutput(true);
        u.setFixedLengthStreamingMode(length);
        u.setRequestProperty("X-Goog-Upload-Offset", "0");
        u.setRequestProperty("X-Goog-Upload-Command", "upload, finalize");
        u.setRequestProperty("Content-Type", mime);
        InputStream in = src.open();
        OutputStream os = u.getOutputStream();
        try {
            byte[] buf = new byte[256 * 1024];
            long done = 0;
            int n;
            long lastReport = 0;
            while ((n = in.read(buf)) > 0) {
                os.write(buf, 0, n);
                done += n;
                if (done - lastReport > 1024 * 1024 || done == length) {
                    lastReport = done;
                    if (progress != null) progress.onProgress(done, length);
                    if (cancel != null && cancel.isCancelled()) { u.disconnect(); throw new CancelledException(); }
                }
            }
        } finally {
            in.close();
        }
        os.close();
        JSONObject resp = new JSONObject(readResponse(u));
        JSONObject f = resp.has("file") ? resp.getJSONObject("file") : resp;
        return new UploadedFile(f.getString("name"), f.getString("uri"), f.optString("mimeType", mime));
    }

    /** Attende che il file sia elaborato lato Google (stato ACTIVE). */
    public void waitActive(UploadedFile f, Cancel cancel) throws Exception {
        long deadline = System.currentTimeMillis() + 20 * 60 * 1000;
        while (System.currentTimeMillis() < deadline) {
            HttpURLConnection c = open(BASE + "/v1beta/" + f.name, "GET");
            JSONObject o = new JSONObject(readResponse(c));
            String state = o.optString("state", "ACTIVE");
            if ("ACTIVE".equals(state)) return;
            if ("FAILED".equals(state)) throw new IOException("Google non è riuscito a elaborare il file audio");
            if (cancel != null && cancel.isCancelled()) throw new CancelledException();
            Thread.sleep(3000);
        }
        throw new IOException("Tempo scaduto in attesa dell'elaborazione del file");
    }

    public void delete(UploadedFile f) {
        try {
            HttpURLConnection c = open(BASE + "/v1beta/" + f.name, "DELETE");
            c.getResponseCode();
            c.disconnect();
        } catch (Exception ignored) { }
    }

    /** Genera testo; audio facoltativo. Restituisce il testo (le parti di "ragionamento" sono escluse). */
    public String generate(String model, String system, UploadedFile audio, String prompt) throws Exception {
        JSONObject body = new JSONObject();
        if (system != null) {
            body.put("systemInstruction", new JSONObject().put("parts",
                    new JSONArray().put(new JSONObject().put("text", system))));
        }
        JSONArray parts = new JSONArray();
        if (audio != null) {
            parts.put(new JSONObject().put("fileData", new JSONObject()
                    .put("mimeType", audio.mime).put("fileUri", audio.uri)));
        }
        parts.put(new JSONObject().put("text", prompt));
        body.put("contents", new JSONArray().put(new JSONObject().put("role", "user").put("parts", parts)));
        JSONObject cfg = new JSONObject();
        cfg.put("maxOutputTokens", 65536);
        if (model.startsWith("gemini-2")) cfg.put("temperature", 0.3);
        body.put("generationConfig", cfg);

        HttpURLConnection c = open(BASE + "/v1beta/models/" + model + ":generateContent", "POST");
        writeJson(c, body);
        JSONObject resp = new JSONObject(readResponse(c));

        JSONArray cands = resp.optJSONArray("candidates");
        if (cands == null || cands.length() == 0) {
            JSONObject fb = resp.optJSONObject("promptFeedback");
            String reason = fb != null ? fb.optString("blockReason", "sconosciuto") : "sconosciuto";
            throw new ApiException(500, "Nessuna risposta dal modello (motivo: " + reason + ")");
        }
        JSONObject cand = cands.getJSONObject(0);
        StringBuilder sb = new StringBuilder();
        JSONObject content = cand.optJSONObject("content");
        JSONArray ps = content != null ? content.optJSONArray("parts") : null;
        if (ps != null) {
            for (int i = 0; i < ps.length(); i++) {
                JSONObject p = ps.getJSONObject(i);
                if (p.optBoolean("thought", false)) continue;
                sb.append(p.optString("text", ""));
            }
        }
        String finish = cand.optString("finishReason", "");
        String text = sb.toString().trim();
        if (text.isEmpty()) {
            throw new ApiException(500, "Risposta vuota dal modello (" + finish + ")");
        }
        if ("MAX_TOKENS".equals(finish)) text += "\n\n[…testo troncato in questo punto…]";
        return text;
    }
}
