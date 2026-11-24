package it.helvia.lezioni;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.pdf.PdfDocument;
import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.style.BulletSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;

import java.io.IOException;
import java.io.OutputStream;
import java.util.List;

/** Impagina il testo (con titoli, elenchi, grassetti e parti ricostruite) in un PDF A4. */
public final class PdfMaker {

    public static final class Section {
        public final String heading;   // es. "Trascrizione" (può essere null)
        public final String timeLabel; // es. "00:20:00" (può essere null)
        public final String body;
        public Section(String heading, String timeLabel, String body) {
            this.heading = heading; this.timeLabel = timeLabel; this.body = body;
        }
    }

    private static final int W = 595, H = 842;           // A4 in punti
    private static final float ML = 58, MR = 58, MT = 64, MB = 64;
    private static final int ACCENT = Color.parseColor("#E8572A");
    private static final int INK = Color.parseColor("#1C1C1C");
    private static final int MUTED = Color.parseColor("#7A7570");
    private static final int RECON = Color.parseColor("#B5481F");

    private final PdfDocument doc = new PdfDocument();
    private PdfDocument.Page page;
    private Canvas canvas;
    private int pageNo = 0;
    private float y;
    private final float contentW = W - ML - MR;
    private final boolean markRecon;

    private final TextPaint body = paint(10.8f, Typeface.create(Typeface.SERIF, Typeface.NORMAL), INK);
    private final TextPaint h1 = paint(13.5f, Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD), INK);
    private final TextPaint h2 = paint(11.6f, Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD), INK);
    private final TextPaint small = paint(8.2f, Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL), MUTED);
    private final TextPaint time = paint(8.4f, Typeface.create(Typeface.MONOSPACE, Typeface.BOLD), ACCENT);

    public PdfMaker(boolean markRecon) { this.markRecon = markRecon; }

    private static TextPaint paint(float size, Typeface tf, int color) {
        TextPaint p = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        p.setTextSize(size);
        p.setTypeface(tf);
        p.setColor(color);
        return p;
    }

    public void write(String title, String subtitle, String note, List<Section> sections, OutputStream out) throws IOException {
        newPage();
        // Intestazione
        Paint bar = new Paint();
        bar.setColor(ACCENT);
        canvas.drawRect(ML, y, ML + 38, y + 4, bar);
        y += 18;
        TextPaint tp = paint(22f, Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD), INK);
        drawBlock(layout(title, tp, contentW, 1.1f), 0, false);
        if (subtitle != null && !subtitle.isEmpty()) {
            TextPaint st = paint(9.5f, Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL), MUTED);
            drawBlock(layout(subtitle, st, contentW, 1.3f), 6, false);
        }
        if (note != null && !note.isEmpty()) {
            drawBlock(layout(note, small, contentW, 1.3f), 8, false);
        }
        y += 14;
        Paint line = new Paint();
        line.setColor(Color.parseColor("#E4DFD8"));
        line.setStrokeWidth(0.8f);
        canvas.drawLine(ML, y, W - MR, y, line);
        y += 18;

        for (Section s : sections) {
            if (s.heading != null) {
                ensureSpace(70);
                drawBlock(layout(s.heading.toUpperCase(), sectionPaint(), contentW, 1.2f), 16, false);
                y += 6;
            }
            if (s.timeLabel != null) {
                ensureSpace(40);
                drawBlock(layout("▸ " + s.timeLabel, time, contentW, 1.2f), 10, false);
            }
            renderMarkdown(s.body);
        }
        finishPage();
        doc.writeTo(out);
        doc.close();
    }

    private TextPaint sectionPaint() {
        TextPaint p = paint(9.6f, Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD), ACCENT);
        p.setLetterSpacing(0.12f);
        return p;
    }

    private void renderMarkdown(String text) {
        String[] lines = text.replace("\r", "").split("\n");
        StringBuilder para = new StringBuilder();
        for (String raw : lines) {
            String l = raw.trim();
            boolean isHead = l.startsWith("#");
            boolean isBullet = l.startsWith("- ") || l.startsWith("* ") || l.startsWith("• ");
            boolean isNum = l.matches("^\\d{1,2}[.)] .*");
            if (l.isEmpty() || isHead || isBullet || isNum) {
                flushPara(para);
            }
            if (l.isEmpty()) continue;
            if (isHead) {
                int level = 0;
                while (level < l.length() && l.charAt(level) == '#') level++;
                String h = l.substring(level).trim().replace("**", "");
                ensureSpace(64);
                drawBlock(layout(inline(h), level <= 1 ? h1 : h2, contentW, 1.2f), level <= 1 ? 16 : 12, false);
                y += 3;
            } else if (isBullet) {
                SpannableStringBuilder sb = inline(l.substring(2).trim());
                sb.setSpan(new BulletSpan(10, ACCENT), 0, sb.length(), Spanned.SPAN_INCLUSIVE_EXCLUSIVE);
                drawBlock(layout(sb, body, contentW - 8, 1.32f), 4, true);
            } else if (isNum) {
                drawBlock(layout(inline(l), body, contentW - 8, 1.32f), 4, true);
            } else {
                if (para.length() > 0) para.append(' ');
                para.append(l);
            }
        }
        flushPara(para);
    }

    private void flushPara(StringBuilder para) {
        if (para.length() == 0) return;
        drawBlock(layout(inline(para.toString()), body, contentW, 1.38f), 8, false);
        para.setLength(0);
    }

    /** **grassetto**, *corsivo*, [parte ricostruita] */
    private SpannableStringBuilder inline(String s) {
        SpannableStringBuilder sb = new SpannableStringBuilder();
        int i = 0;
        int boldStart = -1, italStart = -1, reconStart = -1;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '*' && i + 1 < s.length() && s.charAt(i + 1) == '*') {
                if (boldStart < 0) boldStart = sb.length();
                else { span(sb, new StyleSpan(Typeface.BOLD), boldStart); boldStart = -1; }
                i += 2; continue;
            }
            if (c == '*' && italStart < 0 && i + 1 < s.length() && s.charAt(i + 1) != ' ') {
                italStart = sb.length(); i++; continue;
            }
            if (c == '*' && italStart >= 0) {
                span(sb, new StyleSpan(Typeface.ITALIC), italStart); italStart = -1; i++; continue;
            }
            if (c == '[' && reconStart < 0) {
                reconStart = sb.length();
                sb.append(markRecon ? "[" : "");
                i++; continue;
            }
            if (c == ']' && reconStart >= 0) {
                if (markRecon) sb.append("]");
                span(sb, new ForegroundColorSpan(RECON), reconStart);
                span(sb, new StyleSpan(Typeface.ITALIC), reconStart);
                reconStart = -1; i++; continue;
            }
            sb.append(c);
            i++;
        }
        return sb;
    }

    private static void span(SpannableStringBuilder sb, Object what, int start) {
        if (start < sb.length()) sb.setSpan(what, start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    private static StaticLayout layout(CharSequence text, TextPaint p, float width, float spacing) {
        return StaticLayout.Builder.obtain(text, 0, text.length(), p, (int) width)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(0, spacing)
                .setIncludePad(false)
                .setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY)
                .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NORMAL)
                .build();
    }

    private void ensureSpace(float needed) {
        if (y + needed > H - MB) newPage();
    }

    /** Disegna un blocco spezzandolo su più pagine se serve. */
    private void drawBlock(StaticLayout l, float spaceBefore, boolean indent) {
        if (y > MT + 1) y += spaceBefore;
        float x = ML + (indent ? 8 : 0);
        int n = l.getLineCount();
        int line = 0;
        while (line < n) {
            float avail = (H - MB) - y;
            int end = line;
            while (end < n && l.getLineBottom(end) - l.getLineTop(line) <= avail) end++;
            // evita una riga sola in fondo alla pagina se il paragrafo continua
            if (end == line + 1 && n - line > 2 && line == 0) end = line;
            if (end == line) { newPage(); continue; }
            int top = l.getLineTop(line), bottom = l.getLineBottom(end - 1);
            canvas.save();
            canvas.translate(x, y - top);
            canvas.clipRect(-20, top, contentW + 20, bottom);
            l.draw(canvas);
            canvas.restore();
            y += bottom - top;
            line = end;
            if (line < n) newPage();
        }
    }

    private void newPage() {
        finishPage();
        pageNo++;
        page = doc.startPage(new PdfDocument.PageInfo.Builder(W, H, pageNo).create());
        canvas = page.getCanvas();
        y = MT;
    }

    private void finishPage() {
        if (page == null) return;
        String footer = "Helvia Lezioni";
        String num = String.valueOf(pageNo);
        canvas.drawText(footer, ML, H - 34, small);
        canvas.drawText(num, W - MR - small.measureText(num), H - 34, small);
        doc.finishPage(page);
        page = null;
    }
}
