package me.hapke.inkside;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.pdf.PdfDocument;
import android.text.Html;
import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.style.BulletSpan;
import android.text.style.LeadingMarginSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.text.style.UnderlineSpan;
import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Turns a shared document into a PDF on the device, without the computer: images, plain
 * text, Markdown, CSV, HTML, Word (.docx), PowerPoint (.pptx), Excel (.xlsx), OpenDocument
 * (.odt/.ods/.odp), RTF and EPUB. The result is laid out afresh (A4, real text, so it can be
 * searched and selected) rather than a faithful copy of the original's look: what is wanted
 * is something to read and write on. Formats it cannot read (old binary .doc/.ppt/.xls,
 * Pages, …) report {@link Unsupported}; the caller decides what to do with them.
 * <p>
 * Everything here runs off the main thread.
 */
final class DocToPdf {
    private DocToPdf() {}

    /** This format is not one the device can lay out. */
    static final class Unsupported extends Exception {
        Unsupported(String what) {
            super(what);
        }
    }

    /** Biggest picture side drawn into a page: sharp on a tablet, small enough to keep files sane. */
    private static final int MAX_IMAGE_PX = 2200;
    /** Spreadsheets: more than this stays out (a whole sheet of formulas is not reading matter). */
    private static final int MAX_SHEET_ROWS = 3000;
    private static final int MAX_SHEET_COLS = 40;

    static boolean isPdf(byte[] data) {
        return data != null && data.length >= 5 && data[0] == '%' && data[1] == 'P' && data[2] == 'D'
                && data[3] == 'F' && data[4] == '-';
    }

    /** Lower-case extension without the dot, or "". */
    static String extension(String name) {
        if (name == null) return "";
        int dot = name.lastIndexOf('.');
        return dot >= 0 && dot < name.length() - 1 ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    }

    private static final java.util.Set<String> TEXT_EXTS = new java.util.HashSet<>(java.util.Arrays.asList(
            "txt", "text", "log", "ini", "cfg", "conf", "json", "xml", "yaml", "yml", "toml", "tex", "bib",
            "java", "kt", "c", "h", "cpp", "hpp", "cc", "cs", "py", "js", "mjs", "ts", "tsx", "jsx", "go",
            "rs", "rb", "php", "swift", "m", "jl", "r", "sql", "sh", "bash", "zsh", "lua", "pl", "scala",
            "hs", "ml", "css", "scss", "gradle", "properties", "srt", "vtt"));
    private static final java.util.Set<String> IMAGE_EXTS = new java.util.HashSet<>(java.util.Arrays.asList(
            "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "avif"));

    /** Whether {@link #convert} has a way to read this file (by name and type). */
    static boolean canConvert(String name, String mime) {
        String ext = extension(name);
        String m = mime != null ? mime.toLowerCase(Locale.ROOT) : "";
        if (IMAGE_EXTS.contains(ext) || m.startsWith("image/")) return true;
        if (TEXT_EXTS.contains(ext) || m.startsWith("text/")) return true;
        switch (ext) {
            case "md": case "markdown": case "csv": case "tsv": case "html": case "htm": case "xhtml":
            case "docx": case "docm": case "dotx": case "pptx": case "ppsx": case "xlsx": case "xlsm":
            case "odt": case "ods": case "odp": case "rtf": case "epub":
                return true;
            default:
                return false;
        }
    }

    /**
     * The document as PDF bytes. {@code data} is the file as shared, {@code name} its file
     * name (the extension picks the reader), {@code mime} what the sender said it was.
     */
    static byte[] convert(byte[] data, String name, String mime) throws Exception {
        if (isPdf(data)) return data;
        String ext = extension(name);
        String m = mime != null ? mime.toLowerCase(Locale.ROOT) : "";
        if (IMAGE_EXTS.contains(ext) || m.startsWith("image/")) return imagePdf(data);
        Doc doc = new Doc();
        switch (ext) {
            case "md": case "markdown":
                markdown(doc, decodeText(data));
                break;
            case "csv":
                delimited(doc, decodeText(data), guessDelimiter(decodeText(data), ','));
                break;
            case "tsv":
                delimited(doc, decodeText(data), '\t');
                break;
            case "html": case "htm": case "xhtml":
                html(doc, decodeText(data), null);
                break;
            case "docx": case "docm": case "dotx":
                docx(doc, unzip(data));
                break;
            case "pptx": case "ppsx":
                doc.landscape = true;
                pptx(doc, unzip(data));
                break;
            case "xlsx": case "xlsm":
                doc.landscape = true;
                xlsx(doc, unzip(data));
                break;
            case "odt": case "ods": case "odp":
                if (!"odt".equals(ext)) doc.landscape = true;
                odf(doc, unzip(data));
                break;
            case "rtf":
                plain(doc, rtfToText(data), false);
                break;
            case "epub":
                epub(doc, unzip(data));
                break;
            default:
                if (TEXT_EXTS.contains(ext) || m.startsWith("text/")) {
                    if (m.equals("text/html")) html(doc, decodeText(data), null);
                    else if (m.equals("text/markdown")) markdown(doc, decodeText(data));
                    else if (m.equals("text/csv")) delimited(doc, decodeText(data), ',');
                    else plain(doc, decodeText(data), !"txt".equals(ext) && !"text".equals(ext) && !ext.isEmpty());
                    break;
                }
                throw new Unsupported(ext.isEmpty() ? (m.isEmpty() ? "this file" : m) : "." + ext);
        }
        if (doc.blocks.isEmpty()) doc.blocks.add(Block.para(new SpannableStringBuilder("(empty document)"), Style.BODY));
        return render(doc);
    }

    /** A text file, whatever encoding it came in (UTF-8 unless it plainly is not). */
    static String decodeText(byte[] data) {
        if (data.length >= 2 && (data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xFE) {
            return new String(data, 2, data.length - 2, StandardCharsets.UTF_16LE);
        }
        if (data.length >= 2 && (data[0] & 0xFF) == 0xFE && (data[1] & 0xFF) == 0xFF) {
            return new String(data, 2, data.length - 2, StandardCharsets.UTF_16BE);
        }
        int start = data.length >= 3 && (data[0] & 0xFF) == 0xEF && (data[1] & 0xFF) == 0xBB
                && (data[2] & 0xFF) == 0xBF ? 3 : 0;
        java.nio.charset.CharsetDecoder dec = StandardCharsets.UTF_8.newDecoder();
        try {
            return dec.decode(java.nio.ByteBuffer.wrap(data, start, data.length - start)).toString();
        } catch (java.nio.charset.CharacterCodingException e) {
            return new String(data, Charset.forName("windows-1252"));
        }
    }

    // ---- the document model: blocks laid out one after another -------------------------

    enum Style { BODY, H1, H2, H3, MONO, CAPTION }

    static final class Block {
        CharSequence text;
        Style style = Style.BODY;
        /** Rows of cells; the first is a header when {@link #header}. */
        List<List<String>> rows;
        boolean header;
        Bitmap image;
        boolean pageBreak;

        static Block para(CharSequence text, Style style) {
            Block b = new Block();
            b.text = text;
            b.style = style;
            return b;
        }

        static Block table(List<List<String>> rows, boolean header) {
            Block b = new Block();
            b.rows = rows;
            b.header = header;
            return b;
        }

        static Block image(Bitmap bmp) {
            Block b = new Block();
            b.image = bmp;
            return b;
        }

        static Block pageBreak() {
            Block b = new Block();
            b.pageBreak = true;
            return b;
        }
    }

    static final class Doc {
        final List<Block> blocks = new ArrayList<>();
        boolean landscape;

        void para(CharSequence text, Style style) {
            if (text == null) return;
            CharSequence t = trimTrailing(text);
            if (t.length() == 0) return;
            blocks.add(Block.para(t, style));
        }

        void pageBreak() {
            if (!blocks.isEmpty() && !blocks.get(blocks.size() - 1).pageBreak) blocks.add(Block.pageBreak());
        }
    }

    private static CharSequence trimTrailing(CharSequence s) {
        int end = s.length();
        while (end > 0 && Character.isWhitespace(s.charAt(end - 1))) end--;
        int start = 0;
        while (start < end && s.charAt(start) == '\n') start++;
        return start == 0 && end == s.length() ? s : s.subSequence(start, end);
    }

    // ---- rendering ---------------------------------------------------------------------

    private static final float A4_W = 595f, A4_H = 842f, MARGIN = 54f;

    private static final class Pager {
        final PdfDocument pdf = new PdfDocument();
        final float pw, ph;
        PdfDocument.Page page;
        Canvas c;
        float y;
        int number;

        Pager(boolean landscape) {
            pw = landscape ? A4_H : A4_W;
            ph = landscape ? A4_W : A4_H;
        }

        float width() {
            return pw - 2 * MARGIN;
        }

        float bottom() {
            return ph - MARGIN;
        }

        void ensurePage() {
            if (page == null) newPage();
        }

        void newPage() {
            if (page != null) pdf.finishPage(page);
            number++;
            page = pdf.startPage(new PdfDocument.PageInfo.Builder(Math.round(pw), Math.round(ph), number).create());
            c = page.getCanvas();
            c.drawColor(Color.WHITE);
            y = MARGIN;
        }

        boolean pageEmpty() {
            return page == null || y <= MARGIN + 0.5f;
        }

        byte[] finish() throws java.io.IOException {
            ensurePage();
            pdf.finishPage(page);
            page = null;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            pdf.writeTo(out);
            pdf.close();
            return out.toByteArray();
        }
    }

    private static TextPaint paintFor(Style s) {
        TextPaint p = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(0xFF1B1B1F);
        switch (s) {
            case H1:
                p.setTextSize(20f);
                p.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
                break;
            case H2:
                p.setTextSize(15.5f);
                p.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
                break;
            case H3:
                p.setTextSize(12.5f);
                p.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
                break;
            case MONO:
                p.setTextSize(9f);
                p.setTypeface(Typeface.MONOSPACE);
                break;
            case CAPTION:
                p.setTextSize(9f);
                p.setColor(0xFF5F5E66);
                break;
            default:
                p.setTextSize(11f);
                p.setTypeface(Typeface.SERIF);
        }
        return p;
    }

    private static float spaceBefore(Style s) {
        switch (s) {
            case H1: return 14f;
            case H2: return 11f;
            case H3: return 8f;
            default: return 0f;
        }
    }

    private static float spaceAfter(Style s) {
        switch (s) {
            case MONO: return 2f;
            case H1: case H2: case H3: return 5f;
            default: return 6f;
        }
    }

    private static StaticLayout layout(CharSequence text, TextPaint paint, int width, float spacingMult) {
        return StaticLayout.Builder.obtain(text, 0, text.length(), paint, Math.max(10, width))
                .setLineSpacing(0f, spacingMult)
                .setIncludePad(false)
                .setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY)
                .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NORMAL)
                .build();
    }

    static byte[] render(Doc doc) throws java.io.IOException {
        Pager pg = new Pager(doc.landscape);
        for (Block b : doc.blocks) {
            if (b.pageBreak) {
                if (!pg.pageEmpty()) pg.newPage();
            } else if (b.image != null) {
                drawImage(pg, b.image);
            } else if (b.rows != null) {
                drawTable(pg, b);
            } else {
                drawText(pg, b.text, b.style);
            }
        }
        return pg.finish();
    }

    private static void drawText(Pager pg, CharSequence text, Style style) {
        pg.ensurePage();
        TextPaint paint = paintFor(style);
        StaticLayout l = layout(text, paint, Math.round(pg.width()), style == Style.MONO ? 1.05f : 1.18f);
        if (!pg.pageEmpty()) pg.y += spaceBefore(style);
        // A heading stays with what follows: never alone at the bottom of a page.
        if (style == Style.H1 || style == Style.H2 || style == Style.H3) {
            if (pg.y + l.getHeight() + 40f > pg.bottom() && !pg.pageEmpty()) pg.newPage();
        }
        int line = 0;
        int lines = l.getLineCount();
        while (line < lines) {
            float room = pg.bottom() - pg.y;
            int last = line;
            while (last < lines && l.getLineBottom(last) - l.getLineTop(line) <= room) last++;
            if (last == line) {
                if (!pg.pageEmpty()) {
                    pg.newPage();
                    continue;
                }
                last = line + 1; // a line taller than a page (a big picture): clipped
            }
            float top = l.getLineTop(line);
            float h = l.getLineBottom(last - 1) - top;
            pg.c.save();
            pg.c.translate(MARGIN, pg.y - top);
            // Layout.draw only draws the lines inside the clip, so each page holds its own text.
            pg.c.clipRect(0, top, pg.width() + 1, top + h);
            l.draw(pg.c);
            pg.c.restore();
            pg.y += h;
            line = last;
            if (line < lines) pg.newPage();
        }
        pg.y += spaceAfter(style);
    }

    private static void drawImage(Pager pg, Bitmap bmp) {
        pg.ensurePage();
        float maxW = pg.width();
        float maxH = pg.bottom() - MARGIN;
        float scale = Math.min(1f, Math.min(maxW / bmp.getWidth(), maxH / bmp.getHeight()));
        // Small pictures (icons, formulas) keep a readable size: about 150 dpi.
        float natural = 72f / 150f;
        scale = Math.min(scale, Math.max(natural, Math.min(maxW / bmp.getWidth(), maxH / bmp.getHeight()) * 0.5f));
        float w = bmp.getWidth() * scale, h = bmp.getHeight() * scale;
        if (pg.y + h > pg.bottom() && !pg.pageEmpty()) pg.newPage();
        android.graphics.RectF dst = new android.graphics.RectF(MARGIN, pg.y, MARGIN + w, pg.y + h);
        pg.c.drawBitmap(bmp, null, dst, new Paint(Paint.FILTER_BITMAP_FLAG));
        pg.y += h + 8f;
    }

    private static void drawTable(Pager pg, Block b) {
        List<List<String>> rows = b.rows;
        if (rows.isEmpty()) return;
        int cols = 0;
        for (List<String> r : rows) cols = Math.max(cols, r.size());
        if (cols == 0) return;
        // Column widths follow how much each holds, each at least a little.
        float[] weight = new float[cols];
        for (List<String> r : rows) {
            for (int i = 0; i < r.size(); i++) {
                String s = r.get(i) != null ? r.get(i) : "";
                int longest = 0;
                for (String part : s.split("\n")) longest = Math.max(longest, part.length());
                weight[i] = Math.max(weight[i], Math.min(longest, 40));
            }
        }
        float total = 0;
        for (int i = 0; i < cols; i++) {
            weight[i] = Math.max(weight[i], 3f);
            total += weight[i];
        }
        float width = pg.width();
        float pad = 3f;
        TextPaint body = paintFor(Style.BODY);
        body.setTextSize(cols > 8 ? 7.5f : cols > 5 ? 8.5f : 9.5f);
        body.setTypeface(Typeface.SANS_SERIF);
        TextPaint head = new TextPaint(body);
        head.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        // Each column at least as wide as its longest word ("Type", "ECTS" never broken up),
        // when they all fit; the rest of the width shared by how much each holds.
        float[] minW = new float[cols];
        float minTotal = 0;
        for (int i = 0; i < cols; i++) {
            float longest = 0;
            for (List<String> r : rows) {
                if (i >= r.size() || r.get(i) == null) continue;
                for (String w : r.get(i).split("\\s+")) {
                    if (w.length() > 18) continue; // URLs and the like may break
                    longest = Math.max(longest, head.measureText(w));
                }
            }
            minW[i] = longest + 2 * pad + 1;
            minTotal += minW[i];
        }
        float[] colW = new float[cols];
        if (minTotal < width) {
            float rest = width - minTotal;
            float extraTotal = 0;
            float[] extra = new float[cols];
            for (int i = 0; i < cols; i++) {
                extra[i] = Math.max(0f, width * weight[i] / total - minW[i]);
                extraTotal += extra[i];
            }
            for (int i = 0; i < cols; i++) {
                colW[i] = minW[i] + (extraTotal > 0 ? rest * extra[i] / extraTotal : rest / cols);
            }
        } else {
            for (int i = 0; i < cols; i++) colW[i] = width * weight[i] / total;
        }
        Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        line.setColor(0xFFB0AFB8);
        line.setStrokeWidth(0.5f);
        line.setStyle(Paint.Style.STROKE);
        Paint headBg = new Paint();
        headBg.setColor(0xFFEDEDF2);
        pg.ensurePage();
        pg.y += 2f;
        for (int ri = 0; ri < rows.size(); ri++) {
            List<String> r = rows.get(ri);
            boolean isHead = b.header && ri == 0;
            StaticLayout[] cells = new StaticLayout[cols];
            float rowH = 0;
            for (int i = 0; i < cols; i++) {
                String s = i < r.size() && r.get(i) != null ? r.get(i) : "";
                cells[i] = layout(s, isHead ? head : body, Math.round(colW[i] - 2 * pad), 1.05f);
                rowH = Math.max(rowH, cells[i].getHeight() + 2 * pad);
            }
            rowH = Math.min(rowH, pg.bottom() - MARGIN);
            if (pg.y + rowH > pg.bottom() && !pg.pageEmpty()) pg.newPage();
            float x = MARGIN;
            if (isHead) pg.c.drawRect(MARGIN, pg.y, MARGIN + width, pg.y + rowH, headBg);
            for (int i = 0; i < cols; i++) {
                pg.c.save();
                pg.c.clipRect(x, pg.y, x + colW[i], pg.y + rowH);
                pg.c.translate(x + pad, pg.y + pad);
                cells[i].draw(pg.c);
                pg.c.restore();
                pg.c.drawRect(x, pg.y, x + colW[i], pg.y + rowH, line);
                x += colW[i];
            }
            pg.y += rowH;
        }
        pg.y += 8f;
    }

    // ---- images ------------------------------------------------------------------------

    /** Decodes a picture no bigger than {@link #MAX_IMAGE_PX} on its long side, upright. */
    static Bitmap decodeImage(byte[] data, int maxPx) {
        try {
            ImageDecoder.Source src = ImageDecoder.createSource(java.nio.ByteBuffer.wrap(data));
            return ImageDecoder.decodeBitmap(src, (decoder, info, s) -> {
                int w = info.getSize().getWidth(), h = info.getSize().getHeight();
                int longest = Math.max(w, h);
                if (longest > maxPx) {
                    float k = maxPx / (float) longest;
                    decoder.setTargetSize(Math.max(1, Math.round(w * k)), Math.max(1, Math.round(h * k)));
                }
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                decoder.setMemorySizePolicy(ImageDecoder.MEMORY_POLICY_LOW_RAM);
            });
        } catch (Throwable t) {
            // Not a format ImageDecoder takes (or a broken file): the older decoder may still.
            try {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(data, 0, data.length, o);
                int sample = 1;
                while (Math.max(o.outWidth, o.outHeight) / sample > maxPx * 2) sample *= 2;
                o = new BitmapFactory.Options();
                o.inSampleSize = sample;
                return BitmapFactory.decodeByteArray(data, 0, data.length, o);
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    /** One page per picture, the page shaped like the picture (long side A4's). */
    private static byte[] imagePdf(byte[] data) throws Exception {
        Bitmap bmp = decodeImage(data, MAX_IMAGE_PX);
        if (bmp == null) throw new Exception("could not read the picture");
        try {
            float k = A4_H / Math.max(bmp.getWidth(), bmp.getHeight());
            int w = Math.max(1, Math.round(bmp.getWidth() * k));
            int h = Math.max(1, Math.round(bmp.getHeight() * k));
            // Narrow strips (screenshots of a long page) still get a usable page width.
            if (w < A4_W * 0.5f && h >= A4_H - 1) w = Math.round(A4_W * 0.5f);
            PdfDocument pdf = new PdfDocument();
            PdfDocument.Page page = pdf.startPage(new PdfDocument.PageInfo.Builder(w, h, 1).create());
            Canvas c = page.getCanvas();
            c.drawColor(Color.WHITE);
            float s = Math.min(w / (float) bmp.getWidth(), h / (float) bmp.getHeight());
            float dw = bmp.getWidth() * s, dh = bmp.getHeight() * s;
            c.drawBitmap(bmp, null, new android.graphics.RectF((w - dw) / 2f, (h - dh) / 2f,
                    (w + dw) / 2f, (h + dh) / 2f), new Paint(Paint.FILTER_BITMAP_FLAG));
            pdf.finishPage(page);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            pdf.writeTo(out);
            pdf.close();
            return out.toByteArray();
        } finally {
            bmp.recycle();
        }
    }

    // ---- plain text, Markdown, CSV ----------------------------------------------------

    /** {@code code}: source code and the like, in a fixed-width font, line by line. */
    static void plain(Doc doc, String text, boolean code) {
        String t = text.replace("\r\n", "\n").replace('\r', '\n').replace("\t", "    ");
        if (code) {
            // Chunks of lines: a whole file as one layout is slow to build and to page.
            String[] lines = t.split("\n", -1);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < lines.length; i++) {
                sb.append(lines[i]);
                if ((i + 1) % 60 == 0 || i == lines.length - 1) {
                    doc.para(sb.toString(), Style.MONO);
                    sb.setLength(0);
                } else {
                    sb.append('\n');
                }
            }
            return;
        }
        for (String p : t.split("\n[ \t]*\n")) doc.para(p, Style.BODY);
    }

    private static final Pattern MD_INLINE = Pattern.compile(
            "\\*\\*(.+?)\\*\\*|__(.+?)__|(?<![\\w*])\\*(?!\\s)(.+?)(?<!\\s)\\*(?![\\w*])|`([^`]+)`|\\[([^\\]]+)\\]\\(([^)]+)\\)");

    /** Bold, italic, inline code and links of one Markdown line. */
    static CharSequence mdInline(String s) {
        SpannableStringBuilder out = new SpannableStringBuilder();
        Matcher m = MD_INLINE.matcher(s);
        int last = 0;
        while (m.find()) {
            out.append(s, last, m.start());
            int start = out.length();
            if (m.group(1) != null || m.group(2) != null) {
                out.append(m.group(1) != null ? m.group(1) : m.group(2));
                out.setSpan(new StyleSpan(Typeface.BOLD), start, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (m.group(3) != null) {
                out.append(m.group(3));
                out.setSpan(new StyleSpan(Typeface.ITALIC), start, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (m.group(4) != null) {
                out.append(m.group(4));
                out.setSpan(new TypefaceSpan("monospace"), start, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else {
                out.append(m.group(5));
                out.setSpan(new UnderlineSpan(), start, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            last = m.end();
        }
        out.append(s, last, s.length());
        return out;
    }

    static void markdown(Doc doc, String text) {
        String[] lines = text.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        SpannableStringBuilder para = new SpannableStringBuilder();
        StringBuilder fence = null;
        List<List<String>> table = null;
        for (String raw : lines) {
            String line = raw.replace("\t", "    ");
            String trimmed = line.trim();
            if (fence != null) {
                if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                    doc.para(fence.toString(), Style.MONO);
                    fence = null;
                } else {
                    fence.append(fence.length() > 0 ? "\n" : "").append(line);
                }
                continue;
            }
            if (table != null && !(trimmed.startsWith("|") && trimmed.endsWith("|") && trimmed.length() > 1)) {
                doc.blocks.add(Block.table(table, true));
                table = null;
            }
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                flushPara(doc, para);
                fence = new StringBuilder();
                continue;
            }
            if (trimmed.startsWith("|") && trimmed.endsWith("|") && trimmed.length() > 1) {
                flushPara(doc, para);
                String inner = trimmed.substring(1, trimmed.length() - 1);
                if (inner.matches("[\\s:|-]+")) continue; // the |---|---| line
                List<String> cells = new ArrayList<>();
                for (String cell : inner.split("\\|", -1)) cells.add(mdInline(cell.trim()).toString());
                if (table == null) table = new ArrayList<>();
                table.add(cells);
                continue;
            }
            if (trimmed.isEmpty()) {
                flushPara(doc, para);
                continue;
            }
            int hashes = 0;
            while (hashes < trimmed.length() && hashes < 6 && trimmed.charAt(hashes) == '#') hashes++;
            if (hashes > 0 && hashes < trimmed.length() && trimmed.charAt(hashes) == ' ') {
                flushPara(doc, para);
                Style s = hashes == 1 ? Style.H1 : hashes == 2 ? Style.H2 : Style.H3;
                doc.para(mdInline(trimmed.substring(hashes + 1).trim()), s);
                continue;
            }
            if (trimmed.matches("(-{3,}|\\*{3,}|_{3,})")) {
                flushPara(doc, para);
                continue;
            }
            Matcher li = Pattern.compile("^(\\s*)([-*+]|\\d+[.)])\\s+(.*)$").matcher(line);
            if (li.matches()) {
                flushPara(doc, para);
                int depth = li.group(1).length() / 2;
                String marker = li.group(2).matches("\\d+[.)]") ? li.group(2) + " " : "•  ";
                SpannableStringBuilder item = new SpannableStringBuilder(marker);
                item.append(mdInline(li.group(3)));
                item.setSpan(new LeadingMarginSpan.Standard(12 + depth * 14, 24 + depth * 14), 0, item.length(),
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                doc.blocks.add(Block.para(item, Style.BODY));
                continue;
            }
            if (trimmed.startsWith(">")) {
                flushPara(doc, para);
                SpannableStringBuilder q = new SpannableStringBuilder(mdInline(trimmed.substring(1).trim()));
                q.setSpan(new StyleSpan(Typeface.ITALIC), 0, q.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                q.setSpan(new LeadingMarginSpan.Standard(18), 0, q.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                doc.blocks.add(Block.para(q, Style.BODY));
                continue;
            }
            if (para.length() > 0) para.append(line.endsWith("  ") ? "\n" : " ");
            para.append(mdInline(trimmed));
        }
        if (fence != null) doc.para(fence.toString(), Style.MONO);
        if (table != null) doc.blocks.add(Block.table(table, true));
        flushPara(doc, para);
    }

    private static void flushPara(Doc doc, SpannableStringBuilder para) {
        if (para.length() == 0) return;
        doc.para(new SpannableStringBuilder(para), Style.BODY);
        para.clear();
        para.clearSpans();
    }

    private static char guessDelimiter(String text, char fallback) {
        int nl = text.indexOf('\n');
        String first = nl >= 0 ? text.substring(0, nl) : text;
        int commas = first.length() - first.replace(",", "").length();
        int semis = first.length() - first.replace(";", "").length();
        int tabs = first.length() - first.replace("\t", "").length();
        if (tabs > commas && tabs > semis) return '\t';
        if (semis > commas) return ';';
        return fallback;
    }

    /** CSV with quotes ("a ""b""", newlines inside quotes) as a table. */
    static void delimited(Doc doc, String text, char delim) {
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (quoted) {
                if (ch == '"') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
                        cell.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    cell.append(ch);
                }
            } else if (ch == '"' && cell.length() == 0) {
                quoted = true;
            } else if (ch == delim) {
                row.add(cell.toString());
                cell.setLength(0);
            } else if (ch == '\n' || ch == '\r') {
                if (ch == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') i++;
                row.add(cell.toString());
                cell.setLength(0);
                rows.add(row);
                row = new ArrayList<>();
                if (rows.size() >= MAX_SHEET_ROWS) break;
            } else {
                cell.append(ch);
            }
        }
        if (cell.length() > 0 || !row.isEmpty()) {
            row.add(cell.toString());
            rows.add(row);
        }
        for (List<String> r : rows) while (r.size() > MAX_SHEET_COLS) r.remove(r.size() - 1);
        if (rows.size() > 0) {
            int cols = 0;
            for (List<String> r : rows) cols = Math.max(cols, r.size());
            if (cols > 6) doc.landscape = true;
            doc.blocks.add(Block.table(rows, true));
        }
    }

    // ---- HTML and EPUB -----------------------------------------------------------------

    private static final Pattern DROP_HTML = Pattern.compile(
            "(?is)<(script|style|head|noscript|svg)\\b.*?</\\1\\s*>|<!--.*?-->");
    private static final Pattern HTML_SPLIT = Pattern.compile(
            "(?i)(?=<h[1-6][\\s>])|(?=<table[\\s>])|</table\\s*>");

    interface Resources {
        /** The bytes of a file the page refers to, or null. */
        byte[] get(String src);
    }

    /** An HTML page: headings and paragraphs as text, tables as tables, pictures from {@code res}. */
    static void html(Doc doc, String html, Resources res) {
        String body = DROP_HTML.matcher(html).replaceAll("");
        Matcher bm = Pattern.compile("(?is)<body[^>]*>(.*)</body\\s*>").matcher(body);
        if (bm.find()) body = bm.group(1);
        // Pieces at headings and tables, so headings get their style and tables their grid.
        for (String piece : HTML_SPLIT.split(body)) {
            String p = piece.trim();
            if (p.isEmpty()) continue;
            Matcher h = Pattern.compile("(?is)^<h([1-6])[^>]*>(.*?)</h\\1\\s*>(.*)$").matcher(p);
            if (h.find()) {
                int lvl = Integer.parseInt(h.group(1));
                doc.para(fromHtml(h.group(2), null), lvl == 1 ? Style.H1 : lvl == 2 ? Style.H2 : Style.H3);
                p = h.group(3);
            }
            if (p.regionMatches(true, 0, "<table", 0, 6)) {
                List<List<String>> rows = htmlTable(p);
                if (!rows.isEmpty()) {
                    doc.blocks.add(Block.table(rows, p.toLowerCase(Locale.ROOT).contains("<th")));
                    continue;
                }
            }
            CharSequence text = fromHtml(p, res);
            for (CharSequence part : splitParagraphs(text)) doc.para(part, Style.BODY);
        }
    }

    private static List<List<String>> htmlTable(String table) {
        List<List<String>> rows = new ArrayList<>();
        Matcher tr = Pattern.compile("(?is)<tr[^>]*>(.*?)(?=<tr[\\s>]|</table|$)").matcher(table);
        while (tr.find() && rows.size() < MAX_SHEET_ROWS) {
            List<String> cells = new ArrayList<>();
            Matcher td = Pattern.compile("(?is)<t[dh][^>]*>(.*?)(?=<t[dh][\\s>]|</tr|$)").matcher(tr.group(1));
            while (td.find() && cells.size() < MAX_SHEET_COLS) {
                cells.add(fromHtml(td.group(1), null).toString().trim());
            }
            if (!cells.isEmpty()) rows.add(cells);
        }
        return rows;
    }

    @SuppressWarnings("deprecation")
    private static CharSequence fromHtml(String html, Resources res) {
        Html.ImageGetter getter = res == null ? null : src -> {
            byte[] b = res.get(src);
            Bitmap bmp = b != null ? decodeImage(b, 1400) : null;
            if (bmp == null) return null;
            Drawable d = new BitmapDrawable(android.content.res.Resources.getSystem(), bmp);
            // Points on the page: as wide as the text at most, never taller than about a page.
            float maxW = A4_W - 2 * MARGIN, maxH = (A4_H - 2 * MARGIN) * 0.85f;
            float k = Math.min(1f, Math.min(maxW / bmp.getWidth(), maxH / bmp.getHeight()));
            k = Math.min(k, 72f / 110f * 1.6f);
            d.setBounds(0, 0, Math.max(1, Math.round(bmp.getWidth() * k)), Math.max(1, Math.round(bmp.getHeight() * k)));
            return d;
        };
        Spanned s = Html.fromHtml(html, Html.FROM_HTML_MODE_LEGACY, getter, null);
        // Html marks list items with BulletSpans whose gap is in pixels; fine on paper too.
        return s;
    }

    /** Splits at blank lines so paragraphs page on their own (and the layouts stay small). */
    private static List<CharSequence> splitParagraphs(CharSequence text) {
        List<CharSequence> out = new ArrayList<>();
        int start = 0;
        String s = text.toString();
        int i;
        while ((i = s.indexOf("\n\n", start)) >= 0) {
            out.add(text.subSequence(start, i));
            start = i + 2;
            while (start < s.length() && s.charAt(start) == '\n') start++;
        }
        if (start < s.length()) out.add(text.subSequence(start, s.length()));
        return out;
    }

    static void epub(Doc doc, Map<String, byte[]> zip) throws Exception {
        byte[] container = zip.get("META-INF/container.xml");
        if (container == null) throw new Exception("not an EPUB (no container.xml)");
        Matcher rf = Pattern.compile("full-path=\"([^\"]+)\"").matcher(new String(container, StandardCharsets.UTF_8));
        if (!rf.find()) throw new Exception("EPUB without a package file");
        String opfPath = rf.group(1);
        byte[] opfBytes = zip.get(opfPath);
        if (opfBytes == null) throw new Exception("EPUB package file missing");
        String opf = new String(opfBytes, StandardCharsets.UTF_8);
        String base = opfPath.contains("/") ? opfPath.substring(0, opfPath.lastIndexOf('/') + 1) : "";
        Map<String, String> manifest = new HashMap<>();
        Matcher item = Pattern.compile("(?is)<item\\b([^>]*)>").matcher(opf);
        while (item.find()) {
            String attrs = item.group(1);
            String id = attr(attrs, "id"), href = attr(attrs, "href");
            if (id != null && href != null) manifest.put(id, base + urlDecode(href));
        }
        Matcher title = Pattern.compile("(?is)<dc:title[^>]*>(.*?)</dc:title>").matcher(opf);
        if (title.find()) doc.para(fromHtml(title.group(1), null), Style.H1);
        Matcher ref = Pattern.compile("(?is)<itemref\\b([^>]*)>").matcher(opf);
        while (ref.find()) {
            String path = manifest.get(attr(ref.group(1), "idref"));
            byte[] page = path != null ? zip.get(path) : null;
            if (page == null) continue;
            String dir = path.contains("/") ? path.substring(0, path.lastIndexOf('/') + 1) : "";
            html(doc, decodeText(page), src -> zip.get(resolvePath(dir, src)));
            doc.pageBreak();
        }
    }

    private static String attr(String attrs, String name) {
        Matcher m = Pattern.compile("(?:^|\\s)" + Pattern.quote(name) + "\\s*=\\s*[\"']([^\"']*)[\"']").matcher(attrs);
        return m.find() ? m.group(1) : null;
    }

    private static String urlDecode(String s) {
        try {
            return java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    /** {@code rel} against folder {@code dir} inside a zip ("../media/a.png"). */
    static String resolvePath(String dir, String rel) {
        if (rel == null) return "";
        rel = urlDecode(rel);
        int hash = rel.indexOf('#');
        if (hash >= 0) rel = rel.substring(0, hash);
        if (rel.startsWith("/")) return rel.substring(1);
        List<String> parts = new ArrayList<>();
        for (String p : (dir + rel).split("/")) {
            if (p.isEmpty() || p.equals(".")) continue;
            if (p.equals("..")) {
                if (!parts.isEmpty()) parts.remove(parts.size() - 1);
            } else {
                parts.add(p);
            }
        }
        return String.join("/", parts);
    }

    // ---- RTF ---------------------------------------------------------------------------

    /** The words of an RTF file (no layout): control words out, \par and \line as breaks. */
    static String rtfToText(byte[] data) {
        String s = new String(data, StandardCharsets.ISO_8859_1);
        StringBuilder out = new StringBuilder();
        java.util.ArrayDeque<Boolean> skip = new java.util.ArrayDeque<>();
        boolean skipping = false;
        int ucSkip = 1;
        int i = 0;
        while (i < s.length()) {
            char ch = s.charAt(i);
            if (ch == '{') {
                skip.push(skipping);
                i++;
                // Destinations that are not text: font and colour tables, pictures, metadata.
                Matcher m = Pattern.compile("\\G\\\\\\*?\\\\?(fonttbl|colortbl|stylesheet|info|pict|object|"
                        + "themedata|colorschememapping|datastore|latentstyles|listtable|listoverridetable|"
                        + "rsidtbl|generator|xmlnstbl|header|footer|fldinst)").matcher(s);
                if (m.find(i) && m.start() == i) skipping = true;
                if (s.startsWith("\\*", i)) skipping = true;
                continue;
            }
            if (ch == '}') {
                skipping = skip.isEmpty() ? false : skip.pop();
                i++;
                continue;
            }
            if (ch == '\\') {
                if (i + 1 >= s.length()) break;
                char n = s.charAt(i + 1);
                if (n == '\\' || n == '{' || n == '}') {
                    if (!skipping) out.append(n);
                    i += 2;
                    continue;
                }
                if (n == '\'') {
                    if (i + 3 < s.length() && !skipping) {
                        try {
                            int code = Integer.parseInt(s.substring(i + 2, i + 4), 16);
                            out.append(new String(new byte[]{(byte) code}, Charset.forName("windows-1252")));
                        } catch (Exception ignored) {
                        }
                    }
                    i += 4;
                    continue;
                }
                if (n == '~') {
                    if (!skipping) out.append('\u00A0');
                    i += 2;
                    continue;
                }
                if (n == '\n' || n == '\r') {
                    if (!skipping) out.append('\n');
                    i += 2;
                    continue;
                }
                int j = i + 1;
                while (j < s.length() && Character.isLetter(s.charAt(j))) j++;
                String word = s.substring(i + 1, j);
                int k = j;
                if (k < s.length() && (s.charAt(k) == '-' || Character.isDigit(s.charAt(k)))) {
                    k++;
                    while (k < s.length() && Character.isDigit(s.charAt(k))) k++;
                }
                String num = s.substring(j, k);
                if (k < s.length() && s.charAt(k) == ' ') k++;
                i = k;
                if (word.isEmpty()) {
                    i = j + 1;
                    continue;
                }
                if (skipping) continue;
                switch (word) {
                    case "par": case "line": case "sect": case "row":
                        out.append('\n');
                        break;
                    case "page":
                        out.append("\n\n");
                        break;
                    case "tab": case "cell":
                        out.append('\t');
                        break;
                    case "uc":
                        try {
                            ucSkip = Integer.parseInt(num);
                        } catch (Exception ignored) {
                        }
                        break;
                    case "u":
                        try {
                            int code = Integer.parseInt(num);
                            if (code < 0) code += 65536;
                            out.append((char) code);
                            // Skip the stand-in character(s) for readers without Unicode.
                            for (int c = 0; c < ucSkip && i < s.length(); c++) {
                                if (s.charAt(i) == '\\' && i + 1 < s.length() && s.charAt(i + 1) == '\'') i += 4;
                                else i++;
                            }
                        } catch (Exception ignored) {
                        }
                        break;
                    case "bullet":
                        out.append('•');
                        break;
                    case "emdash":
                        out.append('—');
                        break;
                    case "endash":
                        out.append('–');
                        break;
                    case "lquote":
                        out.append('‘');
                        break;
                    case "rquote":
                        out.append('’');
                        break;
                    case "ldblquote":
                        out.append('“');
                        break;
                    case "rdblquote":
                        out.append('”');
                        break;
                    default:
                        break;
                }
                continue;
            }
            if (ch == '\r' || ch == '\n') {
                i++;
                continue;
            }
            if (!skipping) out.append(ch);
            i++;
        }
        // RTF ends paragraphs with \par; a blank line between them pages them separately.
        return out.toString().replace("\n", "\n\n");
    }

    // ---- zips (Office Open XML, OpenDocument, EPUB) ---------------------------------

    /** Every entry of a zip, by name (only what a document can hold: capped at 200 MB). */
    static Map<String, byte[]> unzip(byte[] data) throws Exception {
        Map<String, byte[]> out = new HashMap<>();
        long total = 0;
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(data))) {
            ZipEntry e;
            byte[] buf = new byte[16384];
            while ((e = z.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                int n;
                while ((n = z.read(buf)) > 0) {
                    b.write(buf, 0, n);
                    total += n;
                    if (total > 200_000_000L) throw new Exception("document too big to convert");
                }
                out.put(e.getName(), b.toByteArray());
            }
        }
        if (out.isEmpty()) throw new Exception("not a document this app can read");
        return out;
    }

    private static XmlPullParser parser(byte[] xml) throws Exception {
        XmlPullParser p = Xml.newPullParser();
        // Namespaces off: tags read as "w:p", "a:t", which is all that is needed here.
        p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false);
        p.setInput(new ByteArrayInputStream(xml), null);
        return p;
    }

    /** Relationship id → target path, from a part's _rels file. */
    private static Map<String, String> rels(Map<String, byte[]> zip, String partPath) {
        Map<String, String> out = new HashMap<>();
        int slash = partPath.lastIndexOf('/');
        String dir = slash >= 0 ? partPath.substring(0, slash + 1) : "";
        String relsPath = dir + "_rels/" + partPath.substring(slash + 1) + ".rels";
        byte[] b = zip.get(relsPath);
        if (b == null) return out;
        try {
            XmlPullParser p = parser(b);
            for (int ev = p.getEventType(); ev != XmlPullParser.END_DOCUMENT; ev = p.next()) {
                if (ev == XmlPullParser.START_TAG && "Relationship".equals(p.getName())) {
                    String id = p.getAttributeValue(null, "Id");
                    String target = p.getAttributeValue(null, "Target");
                    if (id != null && target != null && !"External".equals(p.getAttributeValue(null, "TargetMode"))) {
                        out.put(id, resolvePath(dir, target));
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private static boolean onAttr(XmlPullParser p) {
        String v = p.getAttributeValue(null, "w:val");
        return v == null || !(v.equals("0") || v.equals("false") || v.equals("none"));
    }

    private static Bitmap zipImage(Map<String, byte[]> zip, String path) {
        byte[] b = path != null ? zip.get(path) : null;
        if (b == null) return null;
        String ext = extension(path);
        if (ext.equals("emf") || ext.equals("wmf") || ext.equals("svg")) return null;
        return decodeImage(b, MAX_IMAGE_PX);
    }

    /** Word: paragraphs with their headings, bold/italic/underline, lists, tables and pictures. */
    static void docx(Doc doc, Map<String, byte[]> zip) throws Exception {
        String part = "word/document.xml";
        byte[] xml = zip.get(part);
        if (xml == null) throw new Exception("not a Word document (no word/document.xml)");
        Map<String, Integer> headingStyles = docxHeadingStyles(zip.get("word/styles.xml"));
        Map<String, String> rel = rels(zip, part);
        XmlPullParser p = parser(xml);
        SpannableStringBuilder para = null;
        int heading = -1;
        boolean listItem = false;
        boolean bold = false, italic = false, underline = false, inRPr = false;
        int runStart = 0;
        List<Bitmap> pictures = new ArrayList<>();
        boolean pageBreakAfter = false;
        // Tables: depth > 0 while inside one; cells collect plain text.
        int tableDepth = 0;
        List<List<String>> rows = null;
        List<String> row = null;
        StringBuilder cell = null;
        boolean inText = false;
        for (int ev = p.getEventType(); ev != XmlPullParser.END_DOCUMENT; ev = p.next()) {
            String n = p.getName();
            if (ev == XmlPullParser.START_TAG) {
                switch (n) {
                    case "w:tbl":
                        if (tableDepth == 0) rows = new ArrayList<>();
                        tableDepth++;
                        break;
                    case "w:tr":
                        if (tableDepth == 1) row = new ArrayList<>();
                        break;
                    case "w:tc":
                        if (tableDepth == 1) cell = new StringBuilder();
                        break;
                    case "w:p":
                        if (tableDepth == 0) {
                            para = new SpannableStringBuilder();
                            heading = -1;
                            listItem = false;
                        } else if (cell != null && cell.length() > 0) {
                            cell.append('\n');
                        }
                        break;
                    case "w:pStyle":
                        if (tableDepth == 0) {
                            Integer h = headingStyles.get(p.getAttributeValue(null, "w:val"));
                            if (h != null) heading = h;
                        }
                        break;
                    case "w:outlineLvl":
                        if (tableDepth == 0 && heading < 0) {
                            try {
                                int lvl = Integer.parseInt(p.getAttributeValue(null, "w:val"));
                                if (lvl < 9) heading = lvl + 1;
                            } catch (Exception ignored) {
                            }
                        }
                        break;
                    case "w:numPr":
                        listItem = true;
                        break;
                    case "w:r":
                        bold = italic = underline = false;
                        if (para != null) runStart = para.length();
                        break;
                    case "w:rPr":
                        inRPr = true;
                        break;
                    case "w:b":
                        if (inRPr) bold = onAttr(p);
                        break;
                    case "w:i":
                        if (inRPr) italic = onAttr(p);
                        break;
                    case "w:u":
                        if (inRPr) underline = onAttr(p);
                        break;
                    case "w:t":
                        inText = true;
                        break;
                    case "w:tab":
                        if (!inRPr) append(tableDepth > 0 ? cell : null, para, "\t");
                        break;
                    case "w:br":
                    case "w:cr":
                        if ("page".equals(p.getAttributeValue(null, "w:type"))) pageBreakAfter = true;
                        else append(tableDepth > 0 ? cell : null, para, "\n");
                        break;
                    case "w:sym": {
                        String c = p.getAttributeValue(null, "w:char");
                        try {
                            int code = Integer.parseInt(c, 16);
                            if (code >= 0xF000) code -= 0xF000;
                            if (code == 0xB7 || code == 0xA7) code = 0x2022;
                            append(tableDepth > 0 ? cell : null, para, String.valueOf((char) code));
                        } catch (Exception ignored) {
                        }
                        break;
                    }
                    case "a:blip": {
                        String id = p.getAttributeValue(null, "r:embed");
                        Bitmap b = id != null ? zipImage(zip, rel.get(id)) : null;
                        if (b != null) pictures.add(b);
                        break;
                    }
                    default:
                        break;
                }
            } else if (ev == XmlPullParser.TEXT && inText) {
                append(tableDepth > 0 ? cell : null, para, p.getText());
            } else if (ev == XmlPullParser.END_TAG) {
                switch (n) {
                    case "w:t":
                        inText = false;
                        break;
                    case "w:rPr":
                        inRPr = false;
                        break;
                    case "w:r":
                        if (para != null && tableDepth == 0 && para.length() > runStart) {
                            if (bold) para.setSpan(new StyleSpan(Typeface.BOLD), runStart, para.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                            if (italic) para.setSpan(new StyleSpan(Typeface.ITALIC), runStart, para.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                            if (underline) para.setSpan(new UnderlineSpan(), runStart, para.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        }
                        break;
                    case "w:p":
                        if (tableDepth == 0 && para != null) {
                            if (listItem && heading < 0 && para.length() > 0) {
                                para.insert(0, "•  ");
                                para.setSpan(new LeadingMarginSpan.Standard(12, 24), 0, para.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                            }
                            Style s = heading == 0 || heading == 1 ? Style.H1 : heading == 2 ? Style.H2
                                    : heading > 2 ? Style.H3 : Style.BODY;
                            doc.para(para, s);
                            para = null;
                        }
                        if (tableDepth == 0) {
                            for (Bitmap b : pictures) doc.blocks.add(Block.image(b));
                            pictures.clear();
                            if (pageBreakAfter) doc.pageBreak();
                            pageBreakAfter = false;
                        }
                        break;
                    case "w:tc":
                        if (tableDepth == 1 && row != null && cell != null) row.add(cell.toString().trim());
                        cell = tableDepth == 1 ? null : cell;
                        break;
                    case "w:tr":
                        if (tableDepth == 1 && rows != null && row != null && rows.size() < MAX_SHEET_ROWS) rows.add(row);
                        if (tableDepth == 1) row = null;
                        break;
                    case "w:tbl":
                        tableDepth--;
                        if (tableDepth == 0 && rows != null) {
                            if (!rows.isEmpty()) doc.blocks.add(Block.table(rows, false));
                            rows = null;
                            for (Bitmap b : pictures) doc.blocks.add(Block.image(b));
                            pictures.clear();
                        }
                        break;
                    default:
                        break;
                }
            }
        }
    }

    private static void append(StringBuilder cell, SpannableStringBuilder para, String text) {
        if (text == null) return;
        if (cell != null) cell.append(text);
        else if (para != null) para.append(text);
    }

    /** Style id → heading level (0 = title), from styles.xml (names are English whatever the UI language). */
    private static Map<String, Integer> docxHeadingStyles(byte[] styles) {
        Map<String, Integer> out = new HashMap<>();
        out.put("Title", 0);
        for (int i = 1; i <= 9; i++) out.put("Heading" + i, i);
        if (styles == null) return out;
        try {
            XmlPullParser p = parser(styles);
            String id = null;
            for (int ev = p.getEventType(); ev != XmlPullParser.END_DOCUMENT; ev = p.next()) {
                if (ev != XmlPullParser.START_TAG) continue;
                if ("w:style".equals(p.getName())) {
                    id = p.getAttributeValue(null, "w:styleId");
                } else if ("w:name".equals(p.getName()) && id != null) {
                    String name = p.getAttributeValue(null, "w:val");
                    if (name == null) continue;
                    name = name.toLowerCase(Locale.ROOT);
                    if (name.equals("title")) out.put(id, 0);
                    else if (name.startsWith("heading ")) {
                        try {
                            out.put(id, Integer.parseInt(name.substring(8).trim()));
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** PowerPoint: a page per slide, its title as a heading, its text and pictures below. */
    static void pptx(Doc doc, Map<String, byte[]> zip) throws Exception {
        TreeMap<Integer, String> slides = new TreeMap<>();
        Pattern sp = Pattern.compile("ppt/slides/slide(\\d+)\\.xml");
        for (String name : zip.keySet()) {
            Matcher m = sp.matcher(name);
            if (m.matches()) slides.put(Integer.parseInt(m.group(1)), name);
        }
        if (slides.isEmpty()) throw new Exception("no slides in this presentation");
        // The order the presentation lists them in, when it says.
        List<String> ordered = new ArrayList<>();
        byte[] pres = zip.get("ppt/presentation.xml");
        if (pres != null) {
            Map<String, String> presRels = rels(zip, "ppt/presentation.xml");
            Matcher m = Pattern.compile("<p:sldId\\b[^>]*r:id=\"([^\"]+)\"").matcher(new String(pres, StandardCharsets.UTF_8));
            while (m.find()) {
                String path = presRels.get(m.group(1));
                if (path != null && zip.containsKey(path)) ordered.add(path);
            }
        }
        if (ordered.isEmpty()) ordered.addAll(slides.values());
        int number = 0;
        for (String path : ordered) {
            number++;
            if (number > 1) doc.pageBreak();
            Map<String, String> rel = rels(zip, path);
            XmlPullParser p = parser(zip.get(path));
            boolean title = false, inText = false;
            SpannableStringBuilder para = null;
            List<Bitmap> pictures = new ArrayList<>();
            boolean anyText = false;
            for (int ev = p.getEventType(); ev != XmlPullParser.END_DOCUMENT; ev = p.next()) {
                String n = p.getName();
                if (ev == XmlPullParser.START_TAG) {
                    if ("p:sp".equals(n)) title = false;
                    else if ("p:ph".equals(n)) {
                        String t = p.getAttributeValue(null, "type");
                        title = "title".equals(t) || "ctrTitle".equals(t);
                    } else if ("a:p".equals(n)) para = new SpannableStringBuilder();
                    else if ("a:t".equals(n)) inText = true;
                    else if ("a:br".equals(n) && para != null) para.append('\n');
                    else if ("a:blip".equals(n)) {
                        String id = p.getAttributeValue(null, "r:embed");
                        Bitmap b = id != null ? zipImage(zip, rel.get(id)) : null;
                        if (b != null) pictures.add(b);
                    }
                } else if (ev == XmlPullParser.TEXT && inText && para != null) {
                    para.append(p.getText());
                } else if (ev == XmlPullParser.END_TAG) {
                    if ("a:t".equals(n)) inText = false;
                    else if ("a:p".equals(n) && para != null) {
                        if (para.toString().trim().length() > 0) {
                            doc.para(para, title ? Style.H1 : Style.BODY);
                            anyText = true;
                        }
                        para = null;
                    }
                }
            }
            for (Bitmap b : pictures) doc.blocks.add(Block.image(b));
            if (!anyText && pictures.isEmpty()) doc.para("Slide " + number, Style.CAPTION);
        }
    }

    /** Excel: every sheet as a table (values as last calculated), headed by its name. */
    static void xlsx(Doc doc, Map<String, byte[]> zip) throws Exception {
        List<String> shared = new ArrayList<>();
        byte[] ss = zip.get("xl/sharedStrings.xml");
        if (ss != null) {
            XmlPullParser p = parser(ss);
            StringBuilder cur = null;
            boolean inT = false, inRph = false;
            for (int ev = p.getEventType(); ev != XmlPullParser.END_DOCUMENT; ev = p.next()) {
                String n = p.getName();
                if (ev == XmlPullParser.START_TAG) {
                    if ("si".equals(n)) cur = new StringBuilder();
                    else if ("t".equals(n)) inT = true;
                    else if ("rPh".equals(n)) inRph = true;
                } else if (ev == XmlPullParser.TEXT && inT && !inRph && cur != null) {
                    cur.append(p.getText());
                } else if (ev == XmlPullParser.END_TAG) {
                    if ("t".equals(n)) inT = false;
                    else if ("rPh".equals(n)) inRph = false;
                    else if ("si".equals(n) && cur != null) {
                        shared.add(cur.toString());
                        cur = null;
                    }
                }
            }
        }
        byte[] wb = zip.get("xl/workbook.xml");
        if (wb == null) throw new Exception("not an Excel workbook");
        Map<String, String> wbRels = rels(zip, "xl/workbook.xml");
        Matcher sheet = Pattern.compile("<sheet\\b([^>]*)/?>").matcher(new String(wb, StandardCharsets.UTF_8));
        boolean first = true;
        while (sheet.find()) {
            String attrs = sheet.group(1);
            String name = attr(attrs, "name");
            String path = wbRels.get(attr(attrs, "r:id"));
            byte[] xml = path != null ? zip.get(path) : null;
            if (xml == null) continue;
            List<List<String>> rows = sheetRows(xml, shared);
            if (rows.isEmpty()) continue;
            if (!first) doc.pageBreak();
            first = false;
            doc.para(name != null ? Html.fromHtml(name, Html.FROM_HTML_MODE_LEGACY).toString() : "Sheet", Style.H2);
            doc.blocks.add(Block.table(rows, false));
        }
    }

    private static int columnIndex(String ref) {
        int col = 0;
        for (int i = 0; i < ref.length(); i++) {
            char c = ref.charAt(i);
            if (c < 'A' || c > 'Z') break;
            col = col * 26 + (c - 'A' + 1);
        }
        return col - 1;
    }

    private static List<List<String>> sheetRows(byte[] xml, List<String> shared) throws Exception {
        XmlPullParser p = parser(xml);
        List<List<String>> rows = new ArrayList<>();
        List<String> row = null;
        String type = null;
        int col = 0;
        StringBuilder val = null;
        boolean inV = false;
        int maxCol = -1;
        for (int ev = p.getEventType(); ev != XmlPullParser.END_DOCUMENT; ev = p.next()) {
            String n = p.getName();
            if (ev == XmlPullParser.START_TAG) {
                if ("row".equals(n)) {
                    row = new ArrayList<>();
                    col = 0;
                } else if ("c".equals(n)) {
                    type = p.getAttributeValue(null, "t");
                    String r = p.getAttributeValue(null, "r");
                    if (r != null) col = columnIndex(r);
                    val = new StringBuilder();
                } else if ("v".equals(n) || "t".equals(n)) {
                    inV = true;
                }
            } else if (ev == XmlPullParser.TEXT && inV && val != null) {
                val.append(p.getText());
            } else if (ev == XmlPullParser.END_TAG) {
                if ("v".equals(n) || "t".equals(n)) inV = false;
                else if ("c".equals(n) && row != null && val != null) {
                    String v = val.toString();
                    if ("s".equals(type)) {
                        try {
                            v = shared.get(Integer.parseInt(v.trim()));
                        } catch (Exception ignored) {
                        }
                    } else if ("b".equals(type)) {
                        v = "1".equals(v.trim()) ? "TRUE" : "FALSE";
                    } else if (type == null || "n".equals(type)) {
                        v = tidyNumber(v);
                    }
                    if (col < MAX_SHEET_COLS) {
                        while (row.size() < col) row.add("");
                        row.add(v);
                        if (!v.trim().isEmpty()) maxCol = Math.max(maxCol, col);
                    }
                    col++;
                    val = null;
                } else if ("row".equals(n) && row != null) {
                    rows.add(row);
                    row = null;
                    if (rows.size() >= MAX_SHEET_ROWS) break;
                }
            }
        }
        // Empty rows at the end and empty columns at the right stay out.
        while (!rows.isEmpty() && String.join("", rows.get(rows.size() - 1)).trim().isEmpty()) rows.remove(rows.size() - 1);
        for (List<String> r : rows) while (r.size() > maxCol + 1) r.remove(r.size() - 1);
        return rows;
    }

    /** 0.30000000000000004 → 0.3: what the sheet showed, near enough. */
    private static String tidyNumber(String v) {
        try {
            double d = Double.parseDouble(v.trim());
            if (d == Math.rint(d) && Math.abs(d) < 1e15) return String.valueOf((long) d);
            String s = new java.math.BigDecimal(d).round(new java.math.MathContext(12)).stripTrailingZeros().toPlainString();
            return s;
        } catch (Exception e) {
            return v;
        }
    }

    /** OpenDocument text, spreadsheet or presentation (content.xml). */
    static void odf(Doc doc, Map<String, byte[]> zip) throws Exception {
        byte[] xml = zip.get("content.xml");
        if (xml == null) throw new Exception("not an OpenDocument file (no content.xml)");
        XmlPullParser p = parser(xml);
        Map<String, int[]> styles = new HashMap<>(); // name → {bold, italic}
        String styleName = null;
        SpannableStringBuilder para = null;
        int heading = 0;
        int listDepth = 0;
        int tableDepth = 0;
        List<List<String>> rows = null;
        List<String> row = null;
        StringBuilder cell = null;
        int cellRepeat = 1;
        java.util.ArrayDeque<Object[]> spans = new java.util.ArrayDeque<>();
        int pages = 0;
        int depth = 0;
        int paraDepth = -1;
        for (int ev = p.getEventType(); ev != XmlPullParser.END_DOCUMENT; ev = p.next()) {
            String n = p.getName();
            if (ev == XmlPullParser.START_TAG) {
                depth++;
                switch (n) {
                    case "style:style":
                        styleName = p.getAttributeValue(null, "style:name");
                        break;
                    case "style:text-properties":
                        if (styleName != null) {
                            boolean b = "bold".equals(p.getAttributeValue(null, "fo:font-weight"));
                            boolean it = "italic".equals(p.getAttributeValue(null, "fo:font-style"));
                            if (b || it) styles.put(styleName, new int[]{b ? 1 : 0, it ? 1 : 0});
                        }
                        break;
                    case "draw:page":
                        if (pages++ > 0) doc.pageBreak();
                        break;
                    case "table:table":
                        if (tableDepth == 0) {
                            rows = new ArrayList<>();
                            String tn = p.getAttributeValue(null, "table:name");
                            if (tn != null && doc.landscape && pages == 0) {
                                if (!doc.blocks.isEmpty()) doc.pageBreak();
                                doc.para(tn, Style.H2);
                            }
                        }
                        tableDepth++;
                        break;
                    case "table:table-row":
                        if (tableDepth == 1) row = new ArrayList<>();
                        break;
                    case "table:table-cell":
                    case "table:covered-table-cell":
                        if (tableDepth == 1) {
                            cell = new StringBuilder();
                            try {
                                String rep = p.getAttributeValue(null, "table:number-columns-repeated");
                                cellRepeat = rep != null ? Math.min(Integer.parseInt(rep), MAX_SHEET_COLS) : 1;
                            } catch (Exception e) {
                                cellRepeat = 1;
                            }
                        }
                        break;
                    case "text:list-item":
                        listDepth++;
                        break;
                    case "text:h":
                    case "text:p":
                        if (tableDepth > 0) {
                            if (cell != null && cell.length() > 0) cell.append('\n');
                        } else if (para == null) {
                            para = new SpannableStringBuilder();
                            paraDepth = depth;
                            heading = 0;
                            if ("text:h".equals(n)) {
                                try {
                                    heading = Integer.parseInt(p.getAttributeValue(null, "text:outline-level"));
                                } catch (Exception e) {
                                    heading = 1;
                                }
                            }
                            if (listDepth > 0) para.append("•  ");
                            pushStyle(spans, styles, p.getAttributeValue(null, "text:style-name"), para);
                        } else {
                            para.append('\n');
                        }
                        break;
                    case "text:span":
                        if (para != null && tableDepth == 0) pushStyle(spans, styles, p.getAttributeValue(null, "text:style-name"), para);
                        break;
                    case "text:s": {
                        int c = 1;
                        try {
                            c = Integer.parseInt(p.getAttributeValue(null, "text:c"));
                        } catch (Exception ignored) {
                        }
                        String sp = " ".repeat(Math.min(c, 40));
                        append(tableDepth > 0 ? cell : null, para, sp);
                        break;
                    }
                    case "text:tab":
                        append(tableDepth > 0 ? cell : null, para, "\t");
                        break;
                    case "text:line-break":
                        append(tableDepth > 0 ? cell : null, para, "\n");
                        break;
                    case "draw:image": {
                        Bitmap b = zipImage(zip, resolvePath("", p.getAttributeValue(null, "xlink:href")));
                        if (b != null && tableDepth == 0) {
                            if (para != null && para.toString().trim().length() > 0) {
                                doc.para(para, Style.BODY);
                                para = new SpannableStringBuilder();
                            }
                            doc.blocks.add(Block.image(b));
                        }
                        break;
                    }
                    default:
                        break;
                }
            } else if (ev == XmlPullParser.TEXT) {
                String t = p.getText();
                if (t == null) continue;
                // Only text inside paragraphs (whitespace between elements is not content).
                if (tableDepth > 0 && cell != null) cell.append(t.replace('\n', ' '));
                else if (para != null && tableDepth == 0) para.append(t.replace('\n', ' '));
            } else if (ev == XmlPullParser.END_TAG) {
                switch (n) {
                    case "style:style":
                        styleName = null;
                        break;
                    case "text:span":
                        if (para != null && tableDepth == 0) popStyle(spans, para);
                        break;
                    case "text:h":
                    case "text:p":
                        if (para != null && tableDepth == 0 && depth == paraDepth) {
                            popStyle(spans, para);
                            spans.clear();
                            if (listDepth > 0) {
                                para.setSpan(new LeadingMarginSpan.Standard(12 * listDepth, 12 * listDepth + 12), 0,
                                        para.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                            }
                            Style s = heading == 1 ? Style.H1 : heading == 2 ? Style.H2 : heading > 2 ? Style.H3 : Style.BODY;
                            doc.para(para, s);
                            para = null;
                            paraDepth = -1;
                        }
                        break;
                    case "text:list-item":
                        listDepth--;
                        break;
                    case "table:table-cell":
                    case "table:covered-table-cell":
                        if (tableDepth == 1 && row != null && cell != null) {
                            String v = cell.toString().trim();
                            for (int i = 0; i < cellRepeat && row.size() < MAX_SHEET_COLS; i++) row.add(v);
                            cell = null;
                        }
                        break;
                    case "table:table-row":
                        if (tableDepth == 1 && rows != null && row != null) {
                            while (!row.isEmpty() && row.get(row.size() - 1).isEmpty()) row.remove(row.size() - 1);
                            if (rows.size() < MAX_SHEET_ROWS) rows.add(row);
                            row = null;
                        }
                        break;
                    case "table:table":
                        tableDepth--;
                        if (tableDepth == 0 && rows != null) {
                            while (!rows.isEmpty() && rows.get(rows.size() - 1).isEmpty()) rows.remove(rows.size() - 1);
                            if (!rows.isEmpty()) doc.blocks.add(Block.table(rows, false));
                            rows = null;
                        }
                        break;
                    default:
                        break;
                }
                depth--;
            }
        }
    }

    private static void pushStyle(java.util.ArrayDeque<Object[]> spans, Map<String, int[]> styles, String name,
                                  SpannableStringBuilder para) {
        spans.push(new Object[]{styles.get(name), para.length()});
    }

    private static void popStyle(java.util.ArrayDeque<Object[]> spans, SpannableStringBuilder para) {
        if (spans.isEmpty()) return;
        Object[] top = spans.pop();
        int[] st = (int[]) top[0];
        int start = (Integer) top[1];
        if (st == null || start >= para.length()) return;
        if (st[0] == 1) para.setSpan(new StyleSpan(Typeface.BOLD), start, para.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (st[1] == 1) para.setSpan(new StyleSpan(Typeface.ITALIC), start, para.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    /** Reads a whole stream, refusing more than {@code max} bytes. */
    static byte[] readAll(InputStream in, int max) throws java.io.IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            if (out.size() > max) throw new java.io.IOException("file too big (over " + (max >> 20) + " MB)");
        }
        return out.toByteArray();
    }
}
