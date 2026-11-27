package it.helvia.lezioni;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public class MainActivity extends Activity {

    private static final int REQ_PICK = 11;
    private static final int BG = Color.parseColor("#F6F4F0");
    private static final int CARD = Color.WHITE;
    private static final int INK = Color.parseColor("#1C1C1C");
    private static final int MUTED = Color.parseColor("#7A7570");
    private static final int ACCENT = Color.parseColor("#E8572A");
    private static final int LINE = Color.parseColor("#E8E3DC");

    private final Handler ui = new Handler(Looper.getMainLooper());
    private LinearLayout jobsBox;
    private TextView emptyText;
    private EditText keyField, subjectField, customModel;
    private long shownVersion = -1;

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (JobStore.version() != shownVersion) renderJobs();
            ui.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        buildUi();
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        handleShare(getIntent());
        if (JobStore.next(this) != null) TranscribeService.start(this);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleShare(intent);
    }

    @Override protected void onResume() { super.onResume(); shownVersion = -1; ui.post(ticker); }
    @Override protected void onPause() { super.onPause(); ui.removeCallbacks(ticker); saveFields(); }

    // ---------------------------------------------------------------- UI

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private GradientDrawable round(int color, float radius, int stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radius));
        if (stroke != 0) g.setStroke(dp(1), stroke);
        return g;
    }

    private TextView text(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(round(CARD, 18, 0));
        c.setPadding(dp(18), dp(16), dp(18), dp(18));
        c.setElevation(dp(1));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(14);
        c.setLayoutParams(lp);
        return c;
    }

    private EditText field(String hint, String value) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setText(value);
        e.setTextSize(15);
        e.setTextColor(INK);
        e.setHintTextColor(Color.parseColor("#AAA49C"));
        e.setSingleLine(true);
        e.setBackground(round(Color.parseColor("#F7F5F2"), 12, LINE));
        e.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(8);
        e.setLayoutParams(lp);
        return e;
    }

    private TextView label(String s) {
        TextView t = text(s, 12.5f, MUTED, true);
        t.setAllCaps(true);
        t.setLetterSpacing(0.06f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.topMargin = dp(14);
        t.setLayoutParams(lp);
        return t;
    }

    private Button button(String s, boolean primary) {
        Button bt = new Button(this);
        bt.setText(s);
        bt.setAllCaps(false);
        bt.setTextSize(primary ? 16 : 13.5f);
        bt.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        bt.setTextColor(primary ? Color.WHITE : INK);
        bt.setBackground(round(primary ? ACCENT : Color.parseColor("#F1EEE9"), primary ? 16 : 12, 0));
        bt.setStateListAnimator(null);
        bt.setPadding(dp(14), 0, dp(14), 0);
        bt.setMinHeight(0);
        bt.setMinimumHeight(0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(primary ? -1 : -2, dp(primary ? 56 : 38));
        if (primary) lp.topMargin = dp(18); else lp.rightMargin = dp(8);
        bt.setLayoutParams(lp);
        return bt;
    }

    private CheckBox check(String s, final String key, boolean def) {
        CheckBox cb = new CheckBox(this);
        cb.setText(s);
        cb.setTextSize(14.5f);
        cb.setTextColor(INK);
        cb.setButtonTintList(android.content.res.ColorStateList.valueOf(ACCENT));
        cb.setChecked(Prefs.flag(this, key, def));
        cb.setOnCheckedChangeListener((v, on) -> Prefs.setFlag(this, key, on));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(4);
        cb.setLayoutParams(lp);
        return cb;
    }

    private void buildUi() {
        getWindow().getDecorView().setBackgroundColor(BG);
        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        sv.setBackgroundColor(BG);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(22), dp(18), dp(40));
        sv.addView(root);

        // Intestazione
        View bar = new View(this);
        bar.setBackground(round(ACCENT, 2, 0));
        root.addView(bar, new LinearLayout.LayoutParams(dp(34), dp(5)));
        TextView title = text("Helvia Lezioni", 28, INK, true);
        title.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        title.setPadding(0, dp(10), 0, 0);
        root.addView(title);
        root.addView(text("Carica le registrazioni delle lezioni, anche di ore: le trascrivo, sistemo i passaggi che non si sentono bene e ti consegno un PDF da studiare.", 14.5f, MUTED, false));

        // Nuova trascrizione
        LinearLayout nw = card();
        nw.addView(text("Nuova trascrizione", 18, INK, true));
        nw.addView(label("Materia o argomento (aiuta a capire i termini)"));
        subjectField = field("Es. Diritto privato — prof. Rossi", Prefs.subject(this));
        nw.addView(subjectField);
        nw.addView(label("Opzioni"));
        nw.addView(check("Segna tra [ ] le parti ricostruite", "markRecon", true));
        nw.addView(check("Aggiungi riassunto, concetti chiave e glossario", "summary", true));
        nw.addView(check("Mostra il minutaggio nel PDF", "timestamps", true));
        Button pick = button("＋  Carica registrazioni", true);
        pick.setOnClickListener(v -> pickFiles());
        nw.addView(pick);
        TextView hint = text("Puoi sceglierne più di una: vengono lavorate in fila, anche a schermo spento. Formati: m4a, mp3, aac, wav, ogg, opus, flac, webm. Puoi anche condividere un audio dall'app Registratore direttamente qui.", 12.5f, MUTED, false);
        hint.setPadding(0, dp(10), 0, 0);
        nw.addView(hint);
        root.addView(nw);

        // Lezioni
        LinearLayout jc = card();
        jc.addView(text("Le tue lezioni", 18, INK, true));
        emptyText = text("Ancora nessuna lezione. I PDF finiscono anche in Download › Lezioni.", 14, MUTED, false);
        emptyText.setPadding(0, dp(8), 0, 0);
        jc.addView(emptyText);
        jobsBox = new LinearLayout(this);
        jobsBox.setOrientation(LinearLayout.VERTICAL);
        jc.addView(jobsBox);
        root.addView(jc);

        // Impostazioni
        LinearLayout st = card();
        st.addView(text("Impostazioni", 18, INK, true));
        st.addView(label("Chiave API Gemini"));
        keyField = field("Incolla qui la chiave (inizia con AIza…)", Prefs.apiKey(this));
        keyField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        st.addView(keyField);
        TextView link = text("Non ce l'hai? Creala gratis su aistudio.google.com/apikey  ›", 13.5f, ACCENT, true);
        link.setPadding(0, dp(10), 0, 0);
        link.setOnClickListener(v -> startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/apikey"))));
        st.addView(link);

        st.addView(label("Modello"));
        final Spinner sp = new Spinner(this);
        ArrayAdapter<String> ad = new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, Prefs.MODEL_LABELS);
        sp.setAdapter(ad);
        sp.setBackground(round(Color.parseColor("#F7F5F2"), 12, LINE));
        LinearLayout.LayoutParams splp = new LinearLayout.LayoutParams(-1, dp(48));
        splp.topMargin = dp(8);
        st.addView(sp, splp);
        customModel = field("Nome del modello, es. gemini-2.5-pro", "");
        st.addView(customModel);
        String cur = Prefs.model(this);
        int sel = Prefs.MODELS.length;
        for (int i = 0; i < Prefs.MODELS.length; i++) if (Prefs.MODELS[i].equals(cur)) sel = i;
        sp.setSelection(sel);
        customModel.setVisibility(sel == Prefs.MODELS.length ? View.VISIBLE : View.GONE);
        if (sel == Prefs.MODELS.length) customModel.setText(cur);
        sp.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                boolean custom = pos == Prefs.MODELS.length;
                customModel.setVisibility(custom ? View.VISIBLE : View.GONE);
                if (!custom) Prefs.setModel(MainActivity.this, Prefs.MODELS[pos]);
            }
            @Override public void onNothingSelected(AdapterView<?> p) { }
        });
        TextView info = text("Con la chiave gratuita Google può usare i contenuti per migliorare i suoi servizi; con un account a pagamento no. Se Google ritira un modello, sceglierne un altro qui e premere Riprova: le parti già trascritte non vengono rifatte.", 12.5f, MUTED, false);
        info.setPadding(0, dp(12), 0, 0);
        st.addView(info);
        root.addView(st);

        setContentView(sv);
    }

    private void saveFields() {
        if (keyField == null) return;
        Prefs.setApiKey(this, keyField.getText().toString());
        Prefs.setSubject(this, subjectField.getText().toString());
        if (customModel.getVisibility() == View.VISIBLE && customModel.getText().length() > 0) {
            Prefs.setModel(this, customModel.getText().toString());
        }
    }

    private void renderJobs() {
        shownVersion = JobStore.version();
        List<JobStore.Job> jobs = JobStore.all(this);
        jobsBox.removeAllViews();
        emptyText.setVisibility(jobs.isEmpty() ? View.VISIBLE : View.GONE);
        for (final JobStore.Job j : jobs) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setBackground(round(Color.parseColor("#FAF8F5"), 14, LINE));
            row.setPadding(dp(14), dp(12), dp(14), dp(12));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.topMargin = dp(10);

            String name = !TextUtils.isEmpty(j.title) ? j.title : TranscribeService.stripExt(j.name);
            TextView nm = text(name, 15.5f, INK, true);
            row.addView(nm);
            if (!TextUtils.isEmpty(j.title)) row.addView(text(j.name, 12, MUTED, false));

            int stColor = JobStore.DONE.equals(j.status) ? Color.parseColor("#2E7D4F")
                    : JobStore.ERROR.equals(j.status) ? Color.parseColor("#C62828") : MUTED;
            String stTxt = JobStore.ERROR.equals(j.status) ? "Errore: " + j.error : j.stage;
            TextView stv = text(stTxt, 13, stColor, false);
            stv.setPadding(0, dp(4), 0, 0);
            row.addView(stv);

            boolean active = JobStore.RUNNING.equals(j.status) || JobStore.QUEUED.equals(j.status);
            if (active) {
                ProgressBar pb = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
                pb.setMax(100);
                pb.setProgress(j.progress);
                pb.setProgressTintList(android.content.res.ColorStateList.valueOf(ACCENT));
                LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(-1, dp(8));
                plp.topMargin = dp(8);
                row.addView(pb, plp);
            }

            LinearLayout btns = new LinearLayout(this);
            btns.setOrientation(LinearLayout.HORIZONTAL);
            btns.setPadding(0, dp(10), 0, 0);
            if (JobStore.DONE.equals(j.status) && !TextUtils.isEmpty(j.pdfUri)) {
                Button open = button("Apri PDF", false);
                open.setTextColor(Color.WHITE);
                open.setBackground(round(INK, 12, 0));
                open.setOnClickListener(v -> openPdf(j));
                btns.addView(open);
                Button share = button("Condividi", false);
                share.setOnClickListener(v -> sharePdf(j));
                btns.addView(share);
            }
            if (active) {
                Button cancel = button("Annulla", false);
                cancel.setOnClickListener(v -> JobStore.requestCancel(this, j.id));
                btns.addView(cancel);
            }
            if (JobStore.ERROR.equals(j.status) || JobStore.CANCELLED.equals(j.status)) {
                Button retry = button("Riprova", false);
                retry.setOnClickListener(v -> {
                    saveFields();
                    JobStore.retry(this, j.id, Prefs.model(this));
                    TranscribeService.start(this);
                });
                btns.addView(retry);
            }
            if (!active) {
                Button del = button("Elimina", false);
                del.setTextColor(MUTED);
                del.setOnClickListener(v -> new AlertDialog.Builder(this)
                        .setMessage("Togliere la lezione dall'elenco? Il PDF già salvato in Download resta.")
                        .setPositiveButton("Togli", (d, w) -> JobStore.remove(this, j.id))
                        .setNegativeButton("Annulla", null).show());
                btns.addView(del);
            }
            row.addView(btns);
            jobsBox.addView(row, lp);
        }
    }

    // ---------------------------------------------------------------- azioni

    private void pickFiles() {
        saveFields();
        if (Prefs.apiKey(this).isEmpty()) {
            new AlertDialog.Builder(this)
                    .setTitle("Serve la chiave API")
                    .setMessage("Inserisci la chiave Gemini in fondo, nelle Impostazioni. Si crea gratis in un minuto su aistudio.google.com/apikey.")
                    .setPositiveButton("Ok", null).show();
            return;
        }
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("audio/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"audio/*", "application/ogg", "video/mp4", "video/webm"});
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(i, REQ_PICK);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_PICK || res != RESULT_OK || data == null) return;
        List<Uri> uris = new ArrayList<>();
        ClipData cd = data.getClipData();
        if (cd != null) for (int i = 0; i < cd.getItemCount(); i++) uris.add(cd.getItemAt(i).getUri());
        else if (data.getData() != null) uris.add(data.getData());
        for (Uri u : uris) {
            try {
                getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) { }
        }
        enqueue(uris);
    }

    private void handleShare(Intent intent) {
        if (intent == null) return;
        List<Uri> uris = new ArrayList<>();
        if (Intent.ACTION_SEND.equals(intent.getAction())) {
            Uri u = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) uris.add(u);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())) {
            ArrayList<Uri> list = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) uris.addAll(list);
        }
        if (uris.isEmpty()) return;
        intent.setAction(Intent.ACTION_MAIN);
        if (Prefs.apiKey(this).isEmpty()) {
            Toast.makeText(this, "Inserisci prima la chiave API nelle Impostazioni", Toast.LENGTH_LONG).show();
            return;
        }
        // Le registrazioni condivise da altre app vanno copiate: il permesso di lettura scade.
        final List<Uri> src = uris;
        Toast.makeText(this, "Copio le registrazioni…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            List<Uri> copies = new ArrayList<>();
            for (Uri u : src) {
                try { copies.add(copyToPrivate(u)); } catch (Exception e) {
                    ui.post(() -> Toast.makeText(this, "Impossibile leggere un file: " + e.getMessage(), Toast.LENGTH_LONG).show());
                }
            }
            ui.post(() -> enqueue(copies));
        }).start();
    }

    private Uri copyToPrivate(Uri u) throws Exception {
        String name = displayName(u);
        java.io.File dir = new java.io.File(getFilesDir(), "shared");
        dir.mkdirs();
        java.io.File out = new java.io.File(dir, System.currentTimeMillis() + "_" + name.replaceAll("[^\\w.\\- ]", "_"));
        try (java.io.InputStream in = getContentResolver().openInputStream(u);
             java.io.OutputStream os = new java.io.FileOutputStream(out)) {
            if (in == null) throw new java.io.IOException("file non disponibile");
            byte[] b = new byte[1 << 16];
            int r;
            while ((r = in.read(b)) > 0) os.write(b, 0, r);
        }
        return Uri.fromFile(out);
    }

    private String displayName(Uri u) {
        if ("file".equals(u.getScheme())) {
            String n = u.getLastPathSegment();
            if (n != null) return n.replaceFirst("^\\d{13}_", "");
        }
        try (Cursor c = getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getString(0);
        } catch (Exception ignored) { }
        return "Registrazione";
    }

    private long size(Uri u) {
        if ("file".equals(u.getScheme())) return new java.io.File(u.getPath()).length();
        try (Cursor c = getContentResolver().query(u, new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getLong(0);
        } catch (Exception ignored) { }
        return 0;
    }

    private void enqueue(List<Uri> uris) {
        if (uris.isEmpty()) return;
        saveFields();
        for (Uri u : uris) {
            JobStore.Job j = new JobStore.Job();
            j.id = UUID.randomUUID().toString();
            j.uri = u.toString();
            j.name = displayName(u);
            String type = getContentResolver().getType(u);
            j.mime = type != null ? type : "";
            j.size = size(u);
            j.subject = Prefs.subject(this);
            j.model = Prefs.model(this);
            j.markRecon = Prefs.flag(this, "markRecon", true);
            j.summary = Prefs.flag(this, "summary", true);
            j.timestamps = Prefs.flag(this, "timestamps", true);
            j.created = System.currentTimeMillis();
            JobStore.add(this, j);
        }
        TranscribeService.start(this);
        Toast.makeText(this, uris.size() == 1 ? "Lezione aggiunta" : uris.size() + " lezioni aggiunte", Toast.LENGTH_SHORT).show();
        renderJobs();
    }

    private void openPdf(JobStore.Job j) {
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(Uri.parse(j.pdfUri), "application/pdf");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try { startActivity(i); } catch (Exception e) {
            Toast.makeText(this, "Nessuna app per aprire i PDF: lo trovi in Download › Lezioni", Toast.LENGTH_LONG).show();
        }
    }

    private void sharePdf(JobStore.Job j) {
        Intent i = new Intent(Intent.ACTION_SEND);
        i.setType("application/pdf");
        i.putExtra(Intent.EXTRA_STREAM, Uri.parse(j.pdfUri));
        i.putExtra(Intent.EXTRA_SUBJECT, j.title);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(i, "Condividi il PDF"));
    }
}
