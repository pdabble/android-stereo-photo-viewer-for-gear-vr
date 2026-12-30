package com.stereoviewer;

import android.content.ContentResolver;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.media.ExifInterface;
import android.net.Uri;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;

/** Turns a file into a left and a right picture. */
final class PhotoLoader {
    private static final int MAX_SIDE = 4096;
    private static final double MAX_PIXELS = 12e6;

    private PhotoLoader() { }

    /** @param rightFirst whether plain side-by-side files hold the right eye first (cross-eyed) */
    static StereoPhoto load(ContentResolver cr, PhotoItem item, Layout forced, boolean rightFirst,
                           boolean surround)
            throws IOException {
        StereoPhoto p = decodeEyes(cr, item, forced, rightFirst, surround);
        if (!p.kind.equals("2D") && p.surround == null) p.depthRange = Layout.depthRange(bothEyes(p));
        return p;
    }

    private static StereoPhoto decodeEyes(ContentResolver cr, PhotoItem item, Layout forced, boolean rightFirst,
                           boolean surround)
            throws IOException {
        byte[] data = read(cr, item.uri);
        if (item.rightUri != null) {
            byte[] r = read(cr, item.rightUri);
            return pair(upright(data, 0, data.length), upright(r, 0, r.length), "L/R files");
        }
        String n = item.name.toLowerCase(Locale.ROOT);
        JpegStereo js = JpegStereo.parse(data, n.endsWith(".mpo"));

        if (forced == Layout.AUTO && js.right != null) {
            return pair(upright(data, js.left[0], js.left[1]),
                    upright(data, js.right[0], js.right[1]), "MPO");
        }
        if (forced == Layout.AUTO && js.xmpRight != null) {
            Bitmap l = decode(data, 0, data.length);
            Bitmap r = decode(js.xmpRight, 0, js.xmpRight.length);
            if (js.panoWidth > 0 && surround) {
                StereoPhoto p = pair(l, r, "VR photo");
                p.surround = new float[]{(float) js.panoWidth, (float) js.panoHeight, (float) js.panoCenterLat};
                return p;
            }
            if (js.panoWidth > 0) {
                return pair(lookAhead(l, js), lookAhead(r, js), "VR photo");
            }
            return pair(l, r, "VR photo");
        }

        Bitmap b = upright(data, 0, data.length);
        int w = b.getWidth(), h = b.getHeight();
        Layout layout = forced;
        if (layout == Layout.AUTO) {
            if (js.jpsLayout == 2) layout = js.jpsHalfWidth ? Layout.SBS_HALF : Layout.SBS;
            else if (js.jpsLayout == 3) layout = js.jpsHalfHeight ? Layout.OU_HALF : Layout.OU;
            else if (js.jpsLayout == 4) layout = Layout.ANAGLYPH;
            else layout = Layout.detect(item.name, w, h, thumbnail(b));
        }
        boolean swap = rightFirst;
        if (js.jpsLayout != 0) swap = !js.jpsLeftFirst;
        else if (n.endsWith(".jps") || n.endsWith(".pns") || n.contains("cross")) swap = true;
        else if (n.contains("parallel")) swap = false;

        switch (layout) {
            case SBS:
            case SBS_HALF: {
                Rect a = new Rect(0, 0, w / 2, h), c = new Rect(w - w / 2, 0, w, h);
                float aspect = (w / 2f) / h * (layout == Layout.SBS_HALF ? 2 : 1);
                return new StereoPhoto(b, swap ? c : a, b, swap ? a : c, aspect, layout.label);
            }
            case OU:
            case OU_HALF: {
                Rect a = new Rect(0, 0, w, h / 2), c = new Rect(0, h - h / 2, w, h);
                boolean s = js.jpsLayout != 0 && swap;
                float aspect = w / (h / 2f) / (layout == Layout.OU_HALF ? 2 : 1);
                return new StereoPhoto(b, s ? c : a, b, s ? a : c, aspect, layout.label);
            }
            case ANAGLYPH:
                return pair(channel(b, 1, 0, 0), channel(b, 0, .5f, .5f), layout.label);
            default: {
                Rect all = new Rect(0, 0, w, h);
                return new StereoPhoto(b, all, b, all, (float) w / h, "2D");
            }
        }
    }

    private static StereoPhoto pair(Bitmap l, Bitmap r, String kind) {
        return new StereoPhoto(l, new Rect(0, 0, l.getWidth(), l.getHeight()),
                r, new Rect(0, 0, r.getWidth(), r.getHeight()),
                (float) l.getWidth() / l.getHeight(), kind);
    }

    private static byte[] read(ContentResolver cr, Uri uri) throws IOException {
        try (InputStream in = cr.openInputStream(uri)) {
            if (in == null) throw new IOException("Cannot open file");
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(1 << 16, in.available()));
            byte[] buf = new byte[1 << 16];
            for (int k; (k = in.read(buf)) > 0; ) out.write(buf, 0, k);
            return out.toByteArray();
        }
    }

    private static Bitmap decode(byte[] d, int off, int len) throws IOException {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(d, off, len, o);
        if (o.outWidth <= 0 || o.outHeight <= 0) throw new IOException("Not a picture Android can read");
        double scale = Math.min(1, Math.min((double) MAX_SIDE / Math.max(o.outWidth, o.outHeight),
                Math.sqrt(MAX_PIXELS / ((double) o.outWidth * o.outHeight))));
        int w = Math.max(1, (int) Math.round(o.outWidth * scale));
        int h = Math.max(1, (int) Math.round(o.outHeight * scale));
        o = new BitmapFactory.Options();
        while (scale * o.inSampleSize * 2 <= 1 || o.inSampleSize == 0) {
            o.inSampleSize = o.inSampleSize == 0 ? 1 : o.inSampleSize * 2;
        }
        o.inScaled = false;
        Bitmap b = BitmapFactory.decodeByteArray(d, off, len, o);
        if (b == null) throw new IOException("Picture is damaged");
        if (b.getWidth() <= w + 1) return b;
        return Bitmap.createScaledBitmap(b, w, h, true);
    }

    /** Decodes and applies the EXIF rotation. */
    private static Bitmap upright(byte[] d, int off, int len) throws IOException {
        Bitmap b = decode(d, off, len);
        int o = ExifInterface.ORIENTATION_NORMAL;
        try {
            o = new ExifInterface(new ByteArrayInputStream(d, off, len))
                    .getAttributeInt(ExifInterface.TAG_ORIENTATION, o);
        } catch (IOException | RuntimeException ignored) {
            // no readable EXIF
        }
        Matrix m = new Matrix();
        switch (o) {
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL: m.setScale(-1, 1); break;
            case ExifInterface.ORIENTATION_ROTATE_180: m.setRotate(180); break;
            case ExifInterface.ORIENTATION_FLIP_VERTICAL: m.setScale(1, -1); break;
            case ExifInterface.ORIENTATION_TRANSPOSE: m.setRotate(90); m.postScale(-1, 1); break;
            case ExifInterface.ORIENTATION_ROTATE_90: m.setRotate(90); break;
            case ExifInterface.ORIENTATION_TRANSVERSE: m.setRotate(270); m.postScale(-1, 1); break;
            case ExifInterface.ORIENTATION_ROTATE_270: m.setRotate(270); break;
            default: return b;
        }
        return Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
    }

    /** One thumbnail with the eyes next to each other, whatever the file looked like. */
    private static int[] bothEyes(StereoPhoto p) {
        int half = 768;
        Bitmap b = Bitmap.createBitmap(half * 2, half, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        c.drawBitmap(p.left, p.leftSrc, new Rect(0, 0, half, half), paint);
        c.drawBitmap(p.right, p.rightSrc, new Rect(half, 0, half * 2, half), paint);
        return thumbnail(b);
    }

    static int[] thumbnail(Bitmap b) {
        // Halving steps average all pixels; one big jump would only pick a few and look like noise.
        Bitmap t = b;
        while (t.getWidth() > Layout.N * 2 || t.getHeight() > Layout.N * 2) {
            t = Bitmap.createScaledBitmap(t, Math.max(Layout.N, t.getWidth() / 2),
                    Math.max(Layout.N, t.getHeight() / 2), true);
        }
        t = Bitmap.createScaledBitmap(t, Layout.N, Layout.N, true);
        int[] px = new int[Layout.N * Layout.N];
        t.getPixels(px, 0, Layout.N, 0, 0, Layout.N, Layout.N);
        for (int i = 0; i < px.length; i++) {
            int c = px[i];
            px[i] = ((c >> 16 & 255) * 3 + (c >> 8 & 255) * 6 + (c & 255)) / 10;
        }
        return px;
    }

    private static Bitmap channel(Bitmap b, float r, float g, float bl) {
        Bitmap out = Bitmap.createBitmap(b.getWidth(), b.getHeight(), Bitmap.Config.ARGB_8888);
        Paint p = new Paint();
        p.setColorFilter(new ColorMatrixColorFilter(new ColorMatrix(new float[]{
                r, g, bl, 0, 0, r, g, bl, 0, 0, r, g, bl, 0, 0, 0, 0, 0, 1, 0})));
        new Canvas(out).drawBitmap(b, 0, 0, p);
        return out;
    }

    /** Straight-ahead 90 degree view cut out of an equirectangular VR180 / panorama picture. */
    private static Bitmap lookAhead(Bitmap b, JpegStereo js) {
        final int cells = 48, size = 1600;
        double lon = Math.min(js.panoWidth / 2, Math.toRadians(50));
        double top = js.panoCenterLat + js.panoHeight / 2, bottom = js.panoCenterLat - js.panoHeight / 2;
        double latTop = Math.min(top, Math.toRadians(50)), latBottom = Math.max(bottom, Math.toRadians(-50));
        int x0 = (int) (b.getWidth() * (0.5 - lon / js.panoWidth));
        int x1 = (int) (b.getWidth() * (0.5 + lon / js.panoWidth));
        int y0 = (int) (b.getHeight() * (top - latTop) / js.panoHeight);
        int y1 = (int) (b.getHeight() * (top - latBottom) / js.panoHeight);
        if (x1 - x0 < 2 || y1 - y0 < 2) return b;
        Bitmap crop = Bitmap.createBitmap(b, x0, y0, x1 - x0, y1 - y0);
        float[] v = new float[(cells + 1) * (cells + 1) * 2];
        int k = 0;
        for (int j = 0; j <= cells; j++) {
            double lat = latTop + (latBottom - latTop) * j / cells;
            for (int i = 0; i <= cells; i++) {
                double a = -lon + 2 * lon * i / cells;
                v[k++] = (float) (size / 2.0 * (1 + Math.tan(a)));
                v[k++] = (float) (size / 2.0 * (1 - Math.tan(lat) / Math.cos(a)));
            }
        }
        Bitmap out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        new Canvas(out).drawBitmapMesh(crop, cells, cells, v, 0, null, 0, new Paint(Paint.FILTER_BITMAP_FLAG));
        return out;
    }
}
