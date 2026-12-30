package com.stereoviewer;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds stereo data inside a JPEG container: MPO (CIPA multi-picture), JPS descriptors, and
 * VR180 / Cardboard Camera files, which hide the right eye in extended XMP. No Android classes.
 */
final class JpegStereo {
    /** {offset, length} of the left and right JPEG within the file, or null. */
    int[] left, right;
    /** Right-eye JPEG from XMP, or null. */
    byte[] xmpRight;
    /** JPS layout byte: 2 side by side, 3 over-under, 4 anaglyph; 0 if there is no descriptor. */
    int jpsLayout;
    boolean jpsLeftFirst, jpsHalfWidth, jpsHalfHeight;
    /** Angles in radians covered by a panorama, or 0 if the picture is an ordinary flat one. */
    double panoWidth, panoHeight;
    /** Latitude of the picture's vertical centre; positive is up. */
    double panoCenterLat;

    private static final byte[] XMP = "http://ns.adobe.com/xap/1.0/\0".getBytes(StandardCharsets.ISO_8859_1);
    private static final byte[] XMP_EXT = "http://ns.adobe.com/xmp/extension/\0".getBytes(StandardCharsets.ISO_8859_1);

    static JpegStereo parse(byte[] d, boolean isMpo) {
        JpegStereo r = new JpegStereo();
        if (d.length < 4 || u8(d, 0) != 0xFF || u8(d, 1) != 0xD8) return r;
        String xmp = "";
        TreeMap<Long, byte[]> ext = new TreeMap<>();
        int p = 2;
        while (p + 4 <= d.length && u8(d, p) == 0xFF) {
            int m = u8(d, p + 1);
            if (m == 0xFF) { p++; continue; }
            if (m == 0xDA || m == 0xD9) break;
            int len = be16(d, p + 2);
            int s = p + 4, end = p + 2 + len;
            if (len < 2 || end > d.length) break;
            if (m == 0xE2 && starts(d, s, end, new byte[]{'M', 'P', 'F', 0})) {
                try { r.readMpf(d, s + 4, isMpo); } catch (IndexOutOfBoundsException ignored) { }
            } else if (m == 0xE3 && end - s >= 14
                    && starts(d, s, end, "_JPSJPS_".getBytes(StandardCharsets.ISO_8859_1))) {
                if (u8(d, s + 13) == 1) {
                    int flags = u8(d, s + 11);
                    r.jpsLayout = u8(d, s + 12);
                    r.jpsHalfHeight = (flags & 1) != 0;
                    r.jpsHalfWidth = (flags & 2) != 0;
                    r.jpsLeftFirst = (flags & 4) != 0;
                }
            } else if (m == 0xE1 && starts(d, s, end, XMP)) {
                xmp = new String(d, s + XMP.length, end - s - XMP.length, StandardCharsets.UTF_8);
            } else if (m == 0xE1 && starts(d, s, end, XMP_EXT) && end - s > XMP_EXT.length + 40) {
                int h = s + XMP_EXT.length + 36;
                ext.put(be32(d, h), Arrays.copyOfRange(d, h + 4, end));
            }
            p = end;
        }
        // MPO files with a missing or damaged index: the pictures simply follow each other.
        if (r.right == null && isMpo) r.scanConcatenated(d);
        if (r.right == null) r.readXmp(xmp, ext);
        return r;
    }

    private void readMpf(byte[] d, int t, boolean isMpo) {
        boolean le = u8(d, t) == 'I';
        int ifd = t + (int) u32(d, t + 4, le);
        int n = u16(d, ifd, le), count = 0, table = 0;
        for (int i = 0; i < n; i++) {
            int e = ifd + 2 + i * 12, tag = u16(d, e, le);
            if (tag == 0xB001) count = (int) u32(d, e + 8, le);
            if (tag == 0xB002) table = t + (int) u32(d, e + 8, le);
        }
        if (table == 0 || count < 2 || count > 1000) return;
        List<int[]> views = new ArrayList<>();
        boolean disparity = false;
        for (int i = 0; i < count; i++) {
            int e = table + i * 16;
            int type = (int) (u32(d, e, le) & 0xFFFFFF);
            long size = u32(d, e + 4, le), off = u32(d, e + 8, le);
            if (off != 0) off += t;
            if (type == 0x010001 || type == 0x010002) continue; // embedded preview
            if (off + 3 > d.length || u8(d, (int) off) != 0xFF || u8(d, (int) off + 1) != 0xD8) continue;
            if (type == 0x020002) disparity = true;
            views.add(new int[]{(int) off, (int) Math.min(size, d.length - off)});
        }
        // Plain phone JPEGs also use this index, for HDR gain maps, so an ordinary .jpg must say "disparity".
        if (views.size() >= 2 && (isMpo || disparity)) {
            left = views.get(0);
            right = views.get(1);
        }
    }

    private void scanConcatenated(byte[] d) {
        int end = jpegEnd(d, 0);
        for (int i = end; i > 0 && i + 3 < d.length; i++) {
            if (u8(d, i) == 0xFF && u8(d, i + 1) == 0xD8 && u8(d, i + 2) == 0xFF) {
                left = new int[]{0, end};
                right = new int[]{i, d.length - i};
                return;
            }
        }
    }

    /** Offset just after the EOI of the JPEG starting at {@code start}, or -1. */
    static int jpegEnd(byte[] d, int start) {
        int p = start + 2;
        while (p + 1 < d.length) {
            if (u8(d, p) != 0xFF) { p++; continue; }
            int m = u8(d, p + 1);
            if (m == 0xD9) return p + 2;
            if (m == 0xFF) p++;
            else if (m == 0 || m == 1 || (m >= 0xD0 && m <= 0xD8)) p += 2;
            else if (p + 3 < d.length) p += 2 + be16(d, p + 2);
            else return -1;
        }
        return -1;
    }

    private void readXmp(String xmp, TreeMap<Long, byte[]> ext) {
        if (!xmp.contains("GImage") && ext.isEmpty()) return;
        int total = 0;
        for (byte[] b : ext.values()) total += b.length;
        byte[] all = new byte[total];
        int o = 0;
        for (byte[] b : ext.values()) { System.arraycopy(b, 0, all, o, b.length); o += b.length; }
        String x = new String(all, StandardCharsets.ISO_8859_1);
        String data = quoted(x, "GImage:Data");
        if (data == null) data = quoted(xmp, "GImage:Data");
        if (data == null) return;
        try {
            xmpRight = Base64.getMimeDecoder().decode(data);
        } catch (IllegalArgumentException e) {
            return;
        }
        double fullW = num(xmp, "FullPanoWidthPixels"), fullH = num(xmp, "FullPanoHeightPixels");
        double w = num(xmp, "CroppedAreaImageWidthPixels"), h = num(xmp, "CroppedAreaImageHeightPixels");
        if (fullW > 0 && fullH > 0 && w > 0 && h > 0) {
            panoWidth = w / fullW * 2 * Math.PI;
            panoHeight = h / fullH * Math.PI;
            double top = num(xmp, "CroppedAreaTopPixels");
            panoCenterLat = Math.PI / 2 - (top + h / 2) / fullH * Math.PI;
        }
    }

    private static String quoted(String s, String attr) {
        int i = s.indexOf(attr + "=\"");
        if (i >= 0) {
            i += attr.length() + 2;
            int e = s.indexOf('"', i);
            return e < 0 ? null : s.substring(i, e);
        }
        i = s.indexOf("<" + attr + ">");
        if (i < 0) return null;
        i += attr.length() + 2;
        int e = s.indexOf('<', i);
        return e < 0 ? null : s.substring(i, e);
    }

    private static double num(String s, String name) {
        Matcher m = Pattern.compile("GPano:" + name + "(?:=\"|>)\\s*([0-9.]+)").matcher(s);
        return m.find() ? Double.parseDouble(m.group(1)) : 0;
    }

    private static boolean starts(byte[] d, int s, int end, byte[] sig) {
        if (s + sig.length > end) return false;
        for (int i = 0; i < sig.length; i++) if (d[s + i] != sig[i]) return false;
        return true;
    }

    private static int u8(byte[] d, int i) { return d[i] & 0xFF; }
    private static int be16(byte[] d, int i) { return u8(d, i) << 8 | u8(d, i + 1); }
    private static long be32(byte[] d, int i) { return (long) be16(d, i) << 16 | be16(d, i + 2); }
    private static int u16(byte[] d, int i, boolean le) {
        return le ? u8(d, i) | u8(d, i + 1) << 8 : be16(d, i);
    }
    private static long u32(byte[] d, int i, boolean le) {
        return le ? u16(d, i, true) | (long) u16(d, i + 2, true) << 16 : be32(d, i);
    }
}
