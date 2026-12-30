package com.stereoviewer;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.LruCache;
import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Folder browser with thumbnails. It draws itself into any canvas and is worked by pointing:
 * by looking in the headset, by finger on the phone.
 */
final class Browser {
    interface Listener {
        /** @param photo the photo to begin with, or null for the first one */
        void onPick(File folder, File photo);
        void onClosed();
        void onChanged();
    }

    static final int COLUMNS = 4, ROWS = 3, PAGE = COLUMNS * ROWS;
    private static final int NONE = -1, UP = 100, ALL = 101, CLOSE = 102, PREVIOUS = 103, NEXT = 104;

    private static final class Entry {
        final File file;
        final boolean folder;
        final String label;
        int photos;
        Entry(File file, boolean folder, String label) {
            this.file = file;
            this.folder = folder;
            this.label = label;
        }
    }

    private final Listener listener;
    private final android.content.ContentResolver resolver;
    private final List<File> volumes = new ArrayList<>();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService lister = Executors.newSingleThreadExecutor();
    private final ExecutorService painter = Executors.newFixedThreadPool(2);
    private final LruCache<String, Bitmap> thumbs = new LruCache<>(72);
    private final Set<String> asked = new HashSet<>();

    /** Null is the top level, which lists the phone's storage and any memory card. */
    private File folder;
    private List<Entry> entries = new ArrayList<>();
    private boolean loading;
    private volatile int generation;
    private volatile int page;
    private int hover = NONE;
    private float pointX = Float.NaN, pointY = Float.NaN;
    private int photoCount;

    private final RectF[] cells = new RectF[PAGE];
    private final RectF up = new RectF(), all = new RectF(), close = new RectF(), previous = new RectF(), next = new RectF();
    private final Paint box = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint image = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);

    Browser(Context c, Listener listener) {
        this.listener = listener;
        resolver = c.getContentResolver();
        for (int i = 0; i < PAGE; i++) cells[i] = new RectF();
        volumes.add(Environment.getExternalStorageDirectory());
        for (File f : c.getExternalFilesDirs(null)) {
            int cut = f == null ? -1 : f.getPath().indexOf("/Android/");
            if (cut > 0 && !volumes.contains(new File(f.getPath().substring(0, cut)))) {
                volumes.add(new File(f.getPath().substring(0, cut)));
            }
        }
    }

    void shutdown() {
        generation++;
        lister.shutdownNow();
        painter.shutdownNow();
        ui.removeCallbacksAndMessages(null);
    }

    void open(File start, File photo) {
        go(start != null && start.isDirectory() ? start : volumes.get(0), photo);
    }

    /** @param show the entry whose page to open at, or null */
    private void go(File to, File show) {
        int g = ++generation;
        folder = to;
        entries = new ArrayList<>();
        page = 0;
        photoCount = 0;
        hover = NONE;
        loading = true;
        synchronized (asked) { asked.clear(); }
        listener.onChanged();
        lister.execute(() -> {
            List<Entry> found = list(to);
            int photos = 0, at = 0;
            for (int i = 0; i < found.size(); i++) {
                if (!found.get(i).folder) photos++;
                if (found.get(i).file.equals(show)) at = i;
            }
            int count = photos, first = at / PAGE;
            ui.post(() -> {
                if (g != generation) return;
                entries = found;
                photoCount = count;
                page = first;
                loading = false;
                listener.onChanged();
            });
            // Counting comes second, because in big folders it takes a while.
            for (Entry e : found) {
                if (g != generation) return;
                if (e.folder) e.photos = countPhotos(e.file);
            }
            ui.post(() -> { if (g == generation) listener.onChanged(); });
        });
    }

    private List<Entry> list(File dir) {
        List<Entry> out = new ArrayList<>();
        if (dir == null) {
            for (int i = 0; i < volumes.size(); i++) {
                out.add(new Entry(volumes.get(i), true, i == 0 ? "Phone storage" : "Memory card"));
            }
            return out;
        }
        File[] files = dir.listFiles();
        if (files == null) return out;
        for (File f : files) {
            if (f.getName().startsWith(".")) continue;
            boolean isFolder = f.isDirectory();
            if (isFolder || PhotoItem.isImage(f.getName(), null)) out.add(new Entry(f, isFolder, f.getName()));
        }
        out.sort((a, b) -> a.folder != b.folder ? (a.folder ? -1 : 1) : PhotoItem.naturalCompare(a.label, b.label));
        return out;
    }

    private static int countPhotos(File dir) {
        String[] names = dir.list();
        int n = 0;
        if (names != null) for (String s : names) if (!s.startsWith(".") && PhotoItem.isImage(s, null)) n++;
        return n;
    }

    // ---- control -------------------------------------------------------------------------------

    private int pages() { return Math.max(1, (entries.size() + PAGE - 1) / PAGE); }

    /** @return whether the highlighted item changed */
    boolean point(float x, float y) {
        pointX = x;
        pointY = y;
        int now = at(x, y);
        if (now == hover) return false;
        hover = now;
        return true;
    }

    private int at(float x, float y) {
        if (up.contains(x, y)) return UP;
        if (all.contains(x, y)) return ALL;
        if (close.contains(x, y)) return CLOSE;
        if (previous.contains(x, y)) return PREVIOUS;
        if (next.contains(x, y)) return NEXT;
        for (int i = 0; i < PAGE; i++) {
            if (page * PAGE + i < entries.size() && cells[i].contains(x, y)) return i;
        }
        return NONE;
    }

    /** Opens whatever is highlighted. */
    void tap() {
        switch (hover) {
            case NONE: return;
            case UP: up(); return;
            case ALL: if (folder != null && !loading) listener.onPick(folder, null); return;
            case CLOSE: listener.onClosed(); return;
            case PREVIOUS: turn(-1); return;
            case NEXT: turn(1); return;
            default:
                int i = page * PAGE + hover;
                if (i >= entries.size()) return;
                Entry e = entries.get(i);
                if (e.folder) go(e.file, null);
                else listener.onPick(folder, e.file);
        }
    }

    void turn(int by) {
        int to = Math.max(0, Math.min(pages() - 1, page + by));
        if (to == page) return;
        page = to;
        synchronized (asked) { asked.clear(); }
        listener.onChanged();
    }

    /** One level up; closes the browser from the top level. */
    void up() {
        if (folder == null) listener.onClosed();
        else if (volumes.contains(folder) || folder.getParentFile() == null) go(null, folder);
        else go(folder.getParentFile(), folder);
    }

    // ---- drawing -------------------------------------------------------------------------------

    void draw(Canvas c, float w, float h) {
        paint(c, w, h);
        // A new folder or page may have put something else under a pointer that did not move.
        if (point(pointX, pointY)) paint(c, w, h);
    }

    private void paint(Canvas c, float w, float h) {
        float unit = Math.min(h / 24, w / 32), m = unit * 0.8f;
        text.setTextSize(unit);
        box.setColor(0xF0101820);
        c.drawRoundRect(0, 0, w, h, unit, unit, box);

        float bar = unit * 2.6f, y = m;
        up.set(m, y, m + unit * 5.5f, y + bar);
        close.set(w - m - unit * 4.5f, y, w - m, y + bar);
        button(c, up, folder == null ? "" : "‹  Up", UP);
        button(c, close, "Close", CLOSE);
        text.setTextAlign(Paint.Align.CENTER);
        text.setColor(Color.WHITE);
        c.drawText(TextUtils.ellipsize(title(), text, close.left - up.right - 2 * m, TextUtils.TruncateAt.START).toString(),
                (up.right + close.left) / 2, y + bar * 0.63f, text);

        float bottom = h - m - bar;
        previous.set(m, bottom, m + unit * 5.5f, bottom + bar);
        next.set(w - m - unit * 5.5f, bottom, w - m, bottom + bar);
        all.set(previous.right + m, bottom, next.left - m, bottom + bar);
        button(c, previous, page > 0 ? "‹  Page" : "", PREVIOUS);
        button(c, next, page < pages() - 1 ? "Page  ›" : "", NEXT);
        String pageText = pages() > 1 ? "     page " + (page + 1) + " of " + pages() : "";
        button(c, all, folder == null ? "" : "Show this folder" + (photoCount > 0 ? "  (" + photoCount + " photos)" : "")
                + pageText, ALL);

        float top = y + bar + m, cw = (w - 2 * m) / COLUMNS, ch = (bottom - m - top) / ROWS, gap = unit * 0.2f;
        for (int i = 0; i < PAGE; i++) {
            float x0 = m + i % COLUMNS * cw, y0 = top + i / COLUMNS * ch;
            cells[i].set(x0 + gap, y0 + gap, x0 + cw - gap, y0 + ch - gap);
            int n = page * PAGE + i;
            if (n < entries.size()) cell(c, cells[i], entries.get(n), i == hover, unit);
        }
        if (entries.isEmpty()) {
            text.setTextAlign(Paint.Align.CENTER);
            text.setColor(0xFFC5CED6);
            c.drawText(loading ? "Looking…" : "Nothing to show here", w / 2, (top + bottom) / 2, text);
        }
    }

    private String title() {
        if (folder == null) return "Where are your photos?";
        for (int i = 0; i < volumes.size(); i++) {
            String root = volumes.get(i).getPath();
            if (folder.getPath().equals(root) || folder.getPath().startsWith(root + "/")) {
                return (i == 0 ? "Phone storage" : "Memory card") + folder.getPath().substring(root.length()).replace("/", " / ");
            }
        }
        return folder.getPath();
    }

    /** An empty label hides the button and makes it untouchable. */
    private void button(Canvas c, RectF r, String label, int id) {
        if (label.isEmpty()) {
            r.setEmpty();
            return;
        }
        float round = r.height() / 5;
        box.setColor(hover == id ? 0xFF1F7A8C : 0xFF24313D);
        c.drawRoundRect(r, round, round, box);
        text.setTextAlign(Paint.Align.CENTER);
        text.setColor(Color.WHITE);
        c.drawText(TextUtils.ellipsize(label, text, r.width() * 0.94f, TextUtils.TruncateAt.END).toString(),
                r.centerX(), r.centerY() + text.getTextSize() * 0.35f, text);
    }

    private void cell(Canvas c, RectF r, Entry e, boolean lit, float unit) {
        box.setColor(lit ? 0xFF1F7A8C : 0xFF1A2530);
        c.drawRoundRect(r, unit / 2, unit / 2, box);
        float pad = unit * 0.35f, label = unit * 1.5f;
        RectF pic = new RectF(r.left + pad, r.top + pad, r.right - pad, r.bottom - label);
        if (e.folder) {
            float fh = Math.min(pic.height() * 0.62f, pic.width() * 0.4f), fw = fh * 1.35f;
            float x = pic.centerX() - fw / 2, y = pic.centerY() - fh / 2;
            box.setColor(0xFFE0B04A);
            Path p = new Path();
            p.addRoundRect(x, y, x + fw * 0.45f, y + fh * 0.4f, fh * 0.08f, fh * 0.08f, Path.Direction.CW);
            p.addRoundRect(x, y + fh * 0.16f, x + fw, y + fh, fh * 0.08f, fh * 0.08f, Path.Direction.CW);
            c.drawPath(p, box);
            if (e.photos > 0) {
                text.setTextAlign(Paint.Align.CENTER);
                text.setColor(0xFF20160A);
                c.drawText(String.valueOf(e.photos), pic.centerX(), y + fh * 0.58f + text.getTextSize() * 0.35f, text);
            }
        } else {
            Bitmap b = thumbs.get(e.file.getPath());
            if (b != null) {
                // Fill the frame and cut off what sticks out.
                float s = Math.min(b.getWidth() / pic.width(), b.getHeight() / pic.height());
                int bw = (int) (pic.width() * s), bh = (int) (pic.height() * s);
                int bx = (b.getWidth() - bw) / 2, by = (b.getHeight() - bh) / 2;
                c.drawBitmap(b, new Rect(bx, by, bx + bw, by + bh), pic, image);
            } else {
                box.setColor(0xFF2C3A47);
                c.drawRect(pic, box);
                request(e.file);
            }
        }
        text.setTextAlign(Paint.Align.CENTER);
        text.setColor(lit ? Color.WHITE : 0xFFC5CED6);
        text.setTextSize(unit * 0.85f);
        c.drawText(TextUtils.ellipsize(e.label, text, r.width() - 2 * pad, TextUtils.TruncateAt.MIDDLE).toString(),
                r.centerX(), r.bottom - unit * 0.5f, text);
        text.setTextSize(unit);
    }

    private void request(File f) {
        String key = f.getPath();
        synchronized (asked) { if (!asked.add(key)) return; }
        int g = generation, p = page;
        painter.execute(() -> {
            if (g != generation || p != page) return; // moved on; asked again when it is next seen
            Bitmap b = Filmstrip.thumbnail(resolver, android.net.Uri.fromFile(f));
            if (b == null) return;
            thumbs.put(key, b);
            ui.post(() -> { if (g == generation) listener.onChanged(); });
        });
    }
}
