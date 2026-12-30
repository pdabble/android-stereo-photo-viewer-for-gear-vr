package com.stereoviewer;

import java.util.Locale;

/** How two eyes are packed in one picture, and how to guess it from name, shape and content. */
enum Layout {
    AUTO("Auto"), SBS("Side by side"), SBS_HALF("Side by side, squeezed"),
    OU("Over / under"), OU_HALF("Over / under, squeezed"),
    ANAGLYPH("Red / cyan"), FLAT("2D");

    final String label;
    Layout(String label) { this.label = label; }

    /** Size of the thumbnail given to {@link #detect}. */
    static final int N = 192;

    /** @param lum N x N brightness thumbnail of the whole picture, row by row */
    static Layout detect(String name, int w, int h, int[] lum) {
        String n = name.toLowerCase(Locale.ROOT);
        double aspect = (double) w / h;
        boolean half = has(n, "hsbs|halfsbs|half-sbs|h-sbs|hou|half-ou|h-ou");
        if (has(n, "anaglyph|redcyan|red-cyan")) return ANAGLYPH;
        if (has(n, "hsbs|halfsbs|sbs|3dh|lr|rl|parallel|crosseye|cross-eye|crossview|cross|crosseyed")
                || n.endsWith(".jps") || n.endsWith(".pns"))
            return half || (aspect > 1.7 && aspect < 1.85) ? SBS_HALF : SBS;
        if (has(n, "hou|ou|tab|3dv|overunder|over-under")) return half || aspect >= 1.2 ? OU_HALF : OU;

        double sbs = similarity(lum, true), ou = similarity(lum, false);
        if (aspect >= 1.05 && sbs > ou + 0.1 && sbs > (aspect >= 1.9 ? 0.42 : 0.5))
            return aspect > 1.7 && aspect < 1.85 ? SBS_HALF : SBS;
        if (aspect <= 1.85 && ou > sbs + 0.1 && ou > 0.5) return aspect >= 1.2 ? OU_HALF : OU;
        return FLAT;
    }

    private static boolean has(String name, String words) {
        return name.matches(".*(^|[^a-z0-9])(" + words + ")([^a-z0-9].*|$)");
    }

    /**
     * How well the two halves match, block by block, allowing each block its own sideways shift
     * (that shift is the depth) and a little vertical error, as two cameras are never level.
     * Works on edges, because skies and horizons match in any photo.
     */
    static double similarity(int[] lum, boolean sideBySide) {
        return match(lum, sideBySide, new java.util.TreeMap<>());
    }

    /**
     * Measures depth. Positive means further to the right in the right eye, that is, further away.
     * @param lum N x N thumbnail holding the left eye in its left half and the right eye in its right half
     * @return near, middle and far sideways shift as fractions of the picture width, or null if unclear
     */
    static float[] depthRange(int[] lum) {
        java.util.TreeMap<Integer, Double> shifts = new java.util.TreeMap<>();
        if (match(lum, true, shifts) < 0.42 || shifts.isEmpty()) return null;
        double total = 0;
        for (double v : shifts.values()) total += v;
        float[] out = new float[3];
        double[] at = {0.15, 0.5, 0.85};
        for (int i = 0; i < 3; i++) {
            double sum = 0;
            for (java.util.Map.Entry<Integer, Double> e : shifts.entrySet()) {
                sum += e.getValue();
                if (sum >= at[i] * total) { out[i] = e.getKey() / (N / 2f); break; }
            }
        }
        return out;
    }

    /** @param shifts receives the weight found at each sideways shift */
    private static double match(int[] lum, boolean sideBySide, java.util.Map<Integer, Double> shifts) {
        int w = sideBySide ? N / 2 : N, h = sideBySide ? N : N / 2;
        double[][] a = new double[h][w], b = new double[h][w];
        for (int y = R; y < h - R; y++)
            for (int x = R; x < w - R; x++) {
                a[y][x] = edge(lum, x, y);
                b[y][x] = sideBySide ? edge(lum, x + w, y) : edge(lum, x, y + h);
            }
        int bw = w / 4, bh = h / 4, reach = w / 5;
        double sum = 0, weight = 0;
        for (int by = 0; by < 4; by++)
            for (int bx = 0; bx < 4; bx++) {
                double best = 0, energy = 0;
                int bestShift = 0;
                for (int v = -3; v <= 3; v++) for (int s = -reach; s <= reach; s++) {
                    double ab = 0, aa = 0, bb = 0;
                    for (int y = by * bh; y < (by + 1) * bh; y++)
                        for (int x = bx * bw; x < (bx + 1) * bw; x++) {
                            int xs = x + s, ys = y + v;
                            if (xs < 0 || xs >= w || ys < 0 || ys >= h) continue;
                            ab += a[y][x] * b[ys][xs];
                            aa += a[y][x] * a[y][x];
                            bb += b[ys][xs] * b[ys][xs];
                        }
                    if (s == 0 && v == 0) energy = aa + bb;
                    double c = aa > 0 && bb > 0 ? ab / Math.sqrt(aa * bb) : 0;
                    if (c > best) { best = c; bestShift = s; }
                }
                double k = Math.sqrt(energy);
                sum += best * k;
                weight += k;
                if (best > 0.5 && k > 0) shifts.merge(bestShift, k, Double::sum);
            }
        return weight < 1 ? 0 : sum / weight;
    }

    private static final int R = 4;

    /** Local contrast: a 3 x 3 average minus a 9 x 9 one. Ignores both noise and broad shading. */
    private static double edge(int[] l, int x, int y) {
        int small = 0, large = 0;
        for (int j = -R; j <= R; j++)
            for (int i = -R; i <= R; i++) {
                int v = l[(y + j) * N + x + i];
                large += v;
                if (Math.abs(i) <= 1 && Math.abs(j) <= 1) small += v;
            }
        return small / 9.0 - large / 81.0;
    }
}
