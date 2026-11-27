package it.helvia.lezioni;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Locale;

final class Prefs {

    static final String[] MODELS = {
            "gemini-3.8-flash",
            "gemini-3.5-flash-lite",
            "gemini-3.1-pro-preview",
    };
    static final String[] MODEL_LABELS = {
            "Gemini 3.8 Flash — consigliato",
            "Gemini 3.5 Flash-Lite — più veloce/economico",
            "Gemini 3.1 Pro — massima qualità (lento)",
            "Altro modello (scrivi il nome)…",
    };

    private static SharedPreferences p(Context c) {
        return c.getApplicationContext().getSharedPreferences("settings", Context.MODE_PRIVATE);
    }

    static String apiKey(Context c) { return p(c).getString("apiKey", "").trim(); }
    static void setApiKey(Context c, String v) { p(c).edit().putString("apiKey", v.trim()).apply(); }

    /** Modelli ritirati da Google: si passa in automatico a quello consigliato. */
    static String model(Context c) {
        String m = p(c).getString("model", MODELS[0]);
        return isRetired(m) ? MODELS[0] : m;
    }

    static boolean isRetired(String m) {
        return m == null || m.isEmpty() || m.startsWith("gemini-1") || m.startsWith("gemini-2.0") || m.equals("gemini-2.5-flash");
    }
    static void setModel(Context c, String v) { p(c).edit().putString("model", v.trim()).apply(); }

    static String subject(Context c) { return p(c).getString("subject", ""); }
    static void setSubject(Context c, String v) { p(c).edit().putString("subject", v.trim()).apply(); }

    static boolean flag(Context c, String k, boolean def) { return p(c).getBoolean(k, def); }
    static void setFlag(Context c, String k, boolean v) { p(c).edit().putBoolean(k, v).apply(); }

    /** Converte il tipo del file nel formato che la Gemini API riconosce. */
    static String geminiMime(String mime, String name) {
        String m = mime == null ? "" : mime.toLowerCase(Locale.US);
        String n = name == null ? "" : name.toLowerCase(Locale.US);
        if (m.contains("mpeg") || m.contains("mp3") || n.endsWith(".mp3")) return "audio/mp3";
        if (m.contains("m4a") || m.contains("mp4") || n.endsWith(".m4a") || n.endsWith(".mp4")) return "audio/m4a";
        if (m.contains("aac") || n.endsWith(".aac")) return "audio/aac";
        if (m.contains("wav") || n.endsWith(".wav")) return "audio/wav";
        if (m.contains("flac") || n.endsWith(".flac")) return "audio/flac";
        if (m.contains("opus") || n.endsWith(".opus")) return "audio/ogg";
        if (m.contains("ogg") || n.endsWith(".ogg") || n.endsWith(".oga")) return "audio/ogg";
        if (m.contains("webm") || n.endsWith(".webm")) return "audio/webm";
        if (m.contains("aiff") || n.endsWith(".aiff") || n.endsWith(".aif")) return "audio/aiff";
        if (m.startsWith("audio/")) return m;
        return "audio/m4a";
    }
}
