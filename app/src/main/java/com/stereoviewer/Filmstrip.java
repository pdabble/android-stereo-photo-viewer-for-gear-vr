package com.stereoviewer;

import android.content.ContentResolver;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** The current photo between its neighbours, two on either side. Used on the main thread. */
final class Filmstrip {
    static final int SIDE = 2, FRAMES = 2 * SIDE + 1;
    private static final int THUMB = 240;

    private final ContentResolver resolver;
    private final Runnable changed;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final LruCache<String, Bitmap> thumbs = new LruCache<>(60);
    /** Thumbnails made from the opened photo, which certainly show one eye only. */
    private final Set<String> exact = new HashSet<>();
    private final Set<String> asked = new HashSet<>();
    private final Paint box = new Paint(Paint.ANTI_ALIAS_FLAG), image = new Paint(Paint.FILTER_BITMAP_FLAG);

    private List<PhotoItem> items = new ArrayList<>();
    private int index;
    private volatile List<String> wanted = new ArrayList<>();
    boolean on = true;
    /** Goes up whenever the strip looks different. */
    int version;

    Filmstrip(ContentResolver resolver, Runnable changed) {
        this.resolver = resolver;
        this.changed = changed;
    }

    void shutdown() {
        worker.shutdownNow();
        ui.removeCallbacksAndMessages(null);
    }

    boolean visible() { return on && items.size() > 1; }

    /** With few photos the ends stay empty, so that none appears twice. */
    private boolean has(int offset) {
        int n = items.size();
        return offset >= -((n - 1) / 2) && offset <= n / 2;
    }

    private PhotoItem item(int offset) { return items.get(Math.floorMod(index + offset, items.size())); }

    void show(List<PhotoItem> list, int at) {
        items = list;
        index = at;
        version++;
        if (!visible()) return;
        List<String> keys = new ArrayList<>();
        for (int o = -SIDE; o <= SIDE; o++) if (has(o)) keys.add(item(o).uri.toString());
        wanted = keys;
        for (String key : keys) {
            if (thumbs.get(key) != null || !asked.add(key)) continue;
            worker.execute(() -> {
                // While swiping quickly, skip what has already gone by.
                Bitmap b = wanted.contains(key) ? thumbnail(resolver, Uri.parse(key)) : null;
                boolean skipped = b == null && !wanted.contains(key);
                ui.post(() -> {
                    if (skipped) asked.remove(key);
                    if (b == null || exact.contains(key)) return;
                    put(key, b);
                });
            });
        }
    }

    private void put(String key, Bitmap b) {
        thumbs.put(key, b);
        asked.remove(key);
        version++;
        changed.run();
    }

    /** A photo has been opened: now it is known which part of the file is the left eye. */
    void opened(PhotoItem item, StereoPhoto p) {
        String key = item.uri.toString();
        Rect r = p.leftSrc;
        // By the true aspect, since squeezed formats have narrow halves.
        int h = Math.min(THUMB, r.height()), w = Math.max(1, Math.min(4 * THUMB, Math.round(h * p.aspect)));
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        new Canvas(b).drawBitmap(p.left, r, new Rect(0, 0, b.getWidth(), b.getHeight()), image);
        exact.add(key);
        put(key, b);
    }

    void draw(Canvas c, float w, float h) {
        for (int o = -SIDE; o <= SIDE; o++) {
            if (!has(o)) continue;
            RectF r = frame(o, w, h);
            float line = h * 0.05f;
            if (o == 0) {
                box.setColor(0xFFFFC845);
                c.drawRect(r.left - line, r.top - line, r.right + line, r.bottom + line, box);
            }
            box.setColor(0xFF1A2530);
            c.drawRect(r, box);
            Bitmap b = thumbs.get(item(o).uri.toString());
            if (b == null) continue;
            // Fill the frame and cut off what sticks out.
            float s = Math.min(b.getWidth() / r.width(), b.getHeight() / r.height());
            int bw = Math.max(1, (int) (r.width() * s)), bh = Math.max(1, (int) (r.height() * s));
            int x = (b.getWidth() - bw) / 2, y = (b.getHeight() - bh) / 2;
            image.setAlpha(o == 0 ? 255 : 170);
            c.drawBitmap(b, new Rect(x, y, x + bw, y + bh), r, image);
            image.setAlpha(255);
        }
    }

    private static RectF frame(int offset, float w, float h) {
        float fh = h * 0.86f, fw = Math.min(fh * 4 / 3, w / FRAMES * 0.92f), step = Math.min(w / FRAMES, fw * 1.1f);
        float cx = w / 2 + offset * step;
        if (offset != 0) {
            fh *= 0.86f;
            fw *= 0.86f;
        }
        return new RectF(cx - fw / 2, (h - fh) / 2, cx + fw / 2, (h + fh) / 2);
    }

    /** @return how far the photo at this point of the strip is from the current one; 0 if none is there */
    int at(float x, float y, float w, float h) {
        for (int o = -SIDE; visible() && o <= SIDE; o++) if (has(o) && frame(o, w, h).contains(x, y)) return o;
        return 0;
    }

    /** Small picture of one eye. The first picture in an MPO is the left eye already. */
    static Bitmap thumbnail(ContentResolver cr, Uri uri) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            decode(cr, uri, o);
            if (o.outWidth <= 0) return null;
            int small = Math.min(o.outWidth, o.outHeight);
            o = new BitmapFactory.Options();
            o.inSampleSize = Math.max(1, Integer.highestOneBit(Math.max(1, small / 200)));
            Bitmap b = decode(cr, uri, o);
            if (b != null && b.getWidth() > 2 * b.getHeight()) b = Bitmap.createBitmap(b, 0, 0, b.getWidth() / 2, b.getHeight());
            return b;
        } catch (OutOfMemoryError | IOException | RuntimeException e) {
            return null;
        }
    }

    private static Bitmap decode(ContentResolver cr, Uri uri, BitmapFactory.Options o) throws IOException {
        try (InputStream in = cr.openInputStream(uri)) { return BitmapFactory.decodeStream(in, null, o); }
    }
}
