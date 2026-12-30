package com.stereoviewer;

import android.net.Uri;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** One entry in the list: a file, or two files forming a left/right pair. */
final class PhotoItem {
    final Uri uri;
    final Uri rightUri;
    final String name;
    final String folder;

    PhotoItem(Uri uri, Uri rightUri, String folder, String name) {
        this.uri = uri;
        this.rightUri = rightUri;
        this.folder = folder;
        this.name = name;
    }

    private static final Pattern EYE =
            Pattern.compile("(.*)[_\\- .](l|r|left|right)(\\.[^.]+)", Pattern.CASE_INSENSITIVE);

    /** Sorts by folder and natural name order, and joins name_L.jpg with name_R.jpg. */
    static List<PhotoItem> arrange(List<PhotoItem> in) {
        List<PhotoItem> items = new ArrayList<>(in);
        items.sort((a, b) -> {
            int c = naturalCompare(a.folder, b.folder);
            return c != 0 ? c : naturalCompare(a.name, b.name);
        });
        java.util.Map<String, PhotoItem> rights = new java.util.HashMap<>();
        java.util.Set<String> lefts = new java.util.HashSet<>();
        for (PhotoItem i : items) {
            String k = eyeKey(i);
            if (k == null) continue;
            if (isLeft(i)) lefts.add(k); else rights.put(k, i);
        }
        List<PhotoItem> out = new ArrayList<>();
        for (PhotoItem i : items) {
            String k = eyeKey(i);
            if (k == null || !rights.containsKey(k) || !lefts.contains(k)) out.add(i);
            else if (isLeft(i)) out.add(new PhotoItem(i.uri, rights.get(k).uri, i.folder, i.name));
        }
        return out;
    }

    private static String eyeKey(PhotoItem i) {
        Matcher m = EYE.matcher(i.name);
        if (!m.matches()) return null;
        return (i.folder + "/" + m.group(1) + m.group(3)).toLowerCase(Locale.ROOT);
    }

    private static boolean isLeft(PhotoItem i) {
        Matcher m = EYE.matcher(i.name);
        return m.matches() && m.group(2).toLowerCase(Locale.ROOT).startsWith("l");
    }

    static int naturalCompare(String a, String b) {
        int i = 0, j = 0;
        while (i < a.length() && j < b.length()) {
            char x = a.charAt(i), y = b.charAt(j);
            if (isDigit(x) && isDigit(y)) {
                int si = i, sj = j;
                while (i < a.length() && isDigit(a.charAt(i))) i++;
                while (j < b.length() && isDigit(b.charAt(j))) j++;
                int c = new java.math.BigInteger(a.substring(si, i))
                        .compareTo(new java.math.BigInteger(b.substring(sj, j)));
                if (c != 0) return c;
            } else {
                int c = Character.compare(Character.toLowerCase(x), Character.toLowerCase(y));
                if (c != 0) return c;
                i++;
                j++;
            }
        }
        int c = (a.length() - i) - (b.length() - j);
        return c != 0 ? c : a.compareTo(b);
    }

    private static boolean isDigit(char c) { return c >= '0' && c <= '9'; }

    static boolean isImage(String name, String mime) {
        return (mime != null && mime.startsWith("image/") && !mime.contains("svg"))
                || name.toLowerCase(Locale.ROOT)
                .matches(".*\\.(mpo|jps|pns|jpg|jpeg|jpe|png|webp|heic|heif|avif|bmp|gif)");
    }
}
