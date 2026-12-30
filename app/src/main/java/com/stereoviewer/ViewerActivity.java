package com.stereoviewer;

import android.Manifest;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.OpenableColumns;
import android.view.WindowManager;
import java.io.File;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Everything the phone screen and the headset have in common: the photo list, loading ahead,
 * per-photo corrections, the menu and what each gesture does.
 */
abstract class ViewerActivity extends Activity {
    private static final int[] SLIDESHOW = {0, 5, 10, 20};

    StereoView view;
    List<PhotoItem> items = new ArrayList<>();
    int index;

    SharedPreferences prefs;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    /** Decoded photos (or the exception that stopped one) by uri: current, next and previous. */
    private final Map<String, Object> cache = new ConcurrentHashMap<>();
    /** Changes whenever the list or decoding options change, so late results are dropped. */
    private volatile int generation;
    private volatile int wanted;
    private boolean fromFolder;
    private String openedFolder;

    private final Runnable hideCaption = () -> { view.caption = null; refresh(); };
    private final Runnable slide = () -> go(1);

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("viewer", MODE_PRIVATE);
        view = new StereoView(this);
        view.zoom = prefs.getFloat("zoom", 1);
        view.autoAlign = prefs.getBoolean("align", true);
        view.strip = new Filmstrip(getContentResolver(), this::refresh);
        view.strip.on = prefs.getBoolean("filmstrip", true);
        view.listener = this::onGesture;
        createScreen();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        open(getIntent());
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
        // Tapping the icon again should just return to the current photo.
        if (!Intent.ACTION_MAIN.equals(i.getAction()) || items.isEmpty()) open(i);
    }

    @Override protected void onResume() {
        super.onResume();
        // The folder may have been changed on the phone while the headset view was waiting.
        if ((fromFolder || items.isEmpty()) && !java.util.Objects.equals(openedFolder, prefs.getString("folder", null))) {
            open(new Intent(Intent.ACTION_MAIN));
        }
        scheduleSlide();
    }

    @Override protected void onPause() {
        ui.removeCallbacks(slide);
        savePosition();
        super.onPause();
    }

    @Override protected void onDestroy() {
        generation++;
        ui.removeCallbacksAndMessages(null);
        worker.shutdownNow();
        view.strip.shutdown();
        if (view.browser != null) view.browser.shutdown();
        super.onDestroy();
    }

    /** Puts up the content view. */
    abstract void createScreen();

    /** Shows the current state of {@link #view}. */
    abstract void refresh();

    abstract void pickFolder();

    abstract String[] folderPrompt();

    /** Whether taps carry a position (finger) or go to what is highlighted (looking, keys). */
    abstract String menuHint();

    /** Two menu lines that differ between phone and headset. */
    abstract String screenLine();
    abstract void changeScreen(int by);
    abstract String lastLine();
    abstract void lastAction();

    /** Whether VR180 pictures stay whole, to be shown all around, or are cut to a flat view. */
    abstract boolean surround();

    @SuppressWarnings("deprecation")
    void open(Intent i) {
        List<Uri> uris = new ArrayList<>();
        if (Intent.ACTION_VIEW.equals(i.getAction()) && i.getData() != null) uris.add(i.getData());
        else if (Intent.ACTION_SEND.equals(i.getAction())) {
            Uri u = i.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) uris.add(u);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(i.getAction())) {
            List<Uri> l = i.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (l != null) uris.addAll(l);
        }
        if (!uris.isEmpty()) {
            fromFolder = false;
            list(() -> {
                List<PhotoItem> out = new ArrayList<>();
                for (Uri u : uris) out.add(new PhotoItem(u, null, "", nameOf(u)));
                return PhotoItem.arrange(out);
            });
            return;
        }
        String tree = prefs.getString("folder", null);
        openedFolder = tree;
        if (tree == null) {
            say(folderPrompt());
            return;
        }
        fromFolder = true;
        Uri u = Uri.parse(tree);
        list(() -> PhotoItem.arrange("file".equals(u.getScheme()) ? scanFiles(new File(u.getPath())) : scan(u)));
    }

    private interface Lister { List<PhotoItem> get() throws Exception; }

    private void list(Lister l) {
        int g = ++generation;
        cache.clear();
        items = new ArrayList<>();
        view.strip.show(items, 0);
        view.photo = null;
        say("Looking for photos…");
        worker.execute(() -> {
            List<PhotoItem> found;
            String error = null;
            try {
                found = l.get();
            } catch (Exception e) {
                found = new ArrayList<>();
                error = "The folder can no longer be opened";
            }
            List<PhotoItem> result = found;
            String why = error != null ? error : "No photos in this folder";
            ui.post(() -> { if (g == generation) show(result, why); });
        });
    }

    void show(List<PhotoItem> list, String ifEmpty) {
        items = list;
        index = 0;
        if (list.isEmpty()) {
            String[] prompt = folderPrompt();
            prompt[0] = ifEmpty;
            say(prompt);
            return;
        }
        String last = path(Uri.parse(prefs.getString("last", "")));
        for (int i = 0; fromFolder && i < list.size(); i++) {
            PhotoItem p = list.get(i);
            if (path(p.uri).equals(last) || (p.rightUri != null && path(p.rightUri).equals(last))) index = i;
        }
        display();
    }

    private String nameOf(Uri u) {
        try (Cursor c = getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && c.getString(0) != null) return c.getString(0);
        } catch (RuntimeException ignored) {
            // provider without names
        }
        String s = u.getLastPathSegment();
        return s == null ? "photo" : s;
    }

    /** Lists the chosen folder and everything below it. */
    private List<PhotoItem> scan(Uri tree) {
        List<PhotoItem> out = new ArrayList<>();
        scan(getContentResolver(), tree, DocumentsContract.getTreeDocumentId(tree), "", 0, out);
        return out;
    }

    private static void scan(ContentResolver cr, Uri tree, String id, String folder, int level, List<PhotoItem> out) {
        List<String[]> sub = new ArrayList<>();
        try (Cursor c = cr.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id), new String[]{
                Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE}, null, null, null)) {
            while (c != null && c.moveToNext()) {
                String name = c.getString(1), mime = c.getString(2);
                if (name == null || name.startsWith(".")) continue;
                if (Document.MIME_TYPE_DIR.equals(mime)) sub.add(new String[]{c.getString(0), folder + "/" + name});
                else if (PhotoItem.isImage(name, mime)) {
                    out.add(new PhotoItem(DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0)), null, folder, name));
                }
            }
        }
        if (level < 6) for (String[] s : sub) scan(cr, tree, s[0], s[1], level + 1, out);
    }

    private List<PhotoItem> scanFiles(File dir) {
        if (dir.listFiles() == null) throw new IllegalStateException();
        List<PhotoItem> out = new ArrayList<>();
        scanFiles(dir, "", 0, out);
        return out;
    }

    private static void scanFiles(File dir, String folder, int level, List<PhotoItem> out) {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            String name = f.getName();
            if (name.startsWith(".")) continue;
            if (f.isDirectory()) {
                if (level < 6) scanFiles(f, folder + "/" + name, level + 1, out);
            } else if (PhotoItem.isImage(name, null)) out.add(new PhotoItem(Uri.fromFile(f), null, folder, name));
        }
    }

    /**
     * The same photo is a file for the browser and a document for Android's folder picker.
     * This gives one name for both, so that corrections and position survive the change.
     */
    static String path(Uri u) {
        if ("file".equals(u.getScheme())) return u.getPath();
        if ("com.android.externalstorage.documents".equals(u.getAuthority())) {
            boolean one = u.getPathSegments().contains("document");
            String id = one ? DocumentsContract.getDocumentId(u) : DocumentsContract.getTreeDocumentId(u);
            int c = id.indexOf(':');
            if (c > 0) {
                String volume = id.substring(0, c);
                return (volume.equals("primary") ? Environment.getExternalStorageDirectory().getPath() : "/storage/" + volume)
                        + (c + 1 < id.length() ? "/" + id.substring(c + 1) : "");
            }
        }
        return u.toString();
    }

    // ---- browsing folders ----------------------------------------------------------------------

    boolean mayRead() {
        return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    void browse() {
        view.menu = null;
        ui.removeCallbacks(slide);
        File photo = null, start = null;
        if (!items.isEmpty() && path(items.get(index).uri).startsWith("/")) {
            photo = new File(path(items.get(index).uri));
            start = photo.getParentFile();
        } else if (prefs.contains("folder")) {
            String p = path(Uri.parse(prefs.getString("folder", "")));
            if (p.startsWith("/")) start = new File(p);
        }
        view.browser = new Browser(this, new Browser.Listener() {
            @Override public void onPick(File folder, File first) {
                closeBrowser();
                SharedPreferences.Editor e = prefs.edit().putString("folder", Uri.fromFile(folder).toString());
                if (first == null) e.remove("last");
                else e.putString("last", Uri.fromFile(first).toString());
                e.apply();
                open(new Intent(Intent.ACTION_MAIN));
            }

            @Override public void onClosed() {
                closeBrowser();
                if (!items.isEmpty()) display();
                scheduleSlide();
            }

            @Override public void onChanged() { refresh(); }
        });
        view.browser.open(start, photo);
    }

    private void closeBrowser() {
        view.browser.shutdown();
        view.browser = null;
        refresh();
    }

    // ---- showing -----------------------------------------------------------------------------

    void say(String... lines) {
        view.message = lines;
        refresh();
    }

    void go(int step) {
        if (items.isEmpty()) return;
        index = Math.floorMod(index + step, items.size());
        display();
    }

    private void display() {
        if (view.browser != null) return; // continues when it closes
        PhotoItem item = items.get(index);
        wanted = index;
        view.strip.show(items, index);
        String[] o = override(item);
        view.swap = o[1].equals("1");
        view.depth = Integer.parseInt(o[2]) / 200f;
        Object hit = cache.get(item.uri.toString());
        if (hit instanceof StereoPhoto) {
            view.photo = (StereoPhoto) hit;
            view.message = null;
            view.caption = (index + 1) + " / " + items.size() + "   " + item.name + "   " + view.photo.kind;
            ui.removeCallbacks(hideCaption);
            ui.postDelayed(hideCaption, 2500);
            scheduleSlide();
        } else if (hit != null) {
            view.photo = null;
            say(item.name, String.valueOf(hit));
            scheduleSlide();
        } else {
            // Keep the old photo out: its swap and depth settings no longer apply.
            view.photo = null;
            say("Loading " + (index + 1) + " / " + items.size());
        }
        if (view.menu != null) view.menu = menuLines();
        refresh();
        fill();
    }

    /** Loads the current photo and its neighbours, and drops everything else. */
    private void fill() {
        int n = items.size();
        int[] order = {index, (index + 1) % n, Math.floorMod(index - 1, n)};
        List<String> keep = new ArrayList<>();
        for (int i : order) keep.add(items.get(i).uri.toString());
        for (Iterator<String> it = cache.keySet().iterator(); it.hasNext(); ) if (!keep.contains(it.next())) it.remove();
        int g = generation;
        boolean rightFirst = prefs.getBoolean("rightFirst", false);
        for (int i : order) {
            PhotoItem item = items.get(i);
            String key = item.uri.toString();
            if (cache.containsKey(key)) continue;
            Layout layout = Layout.valueOf(override(item)[0]);
            worker.execute(() -> {
                int away = Math.floorMod(i - wanted, n);
                if (g != generation || cache.containsKey(key) || (away > 1 && away != n - 1)) return;
                Object result;
                try {
                    result = PhotoLoader.load(getContentResolver(), item, layout, rightFirst, surround());
                } catch (OutOfMemoryError e) {
                    cache.clear();
                    result = "Too large for this phone's memory";
                } catch (Exception e) {
                    result = e.getMessage() == null ? "Cannot be opened" : e.getMessage();
                }
                Object done = result;
                ui.post(() -> {
                    if (g != generation) return;
                    int d = Math.floorMod(i - index, n);
                    if (d <= 1 || d == n - 1) cache.put(key, done);
                    if (done instanceof StereoPhoto) view.strip.opened(item, (StereoPhoto) done);
                    if (i == index) display();
                });
            });
        }
    }

    private void scheduleSlide() {
        ui.removeCallbacks(slide);
        int s = prefs.getInt("slideshow", 0);
        if (s > 0 && items.size() > 1 && view.menu == null && view.browser == null) ui.postDelayed(slide, s * 1000L);
    }

    private void savePosition() {
        if (fromFolder && !items.isEmpty()) {
            prefs.edit().putString("last", items.get(index).uri.toString()).apply();
        }
    }

    // ---- per-photo corrections: layout | swapped | depth ---------------------------------------

    private String[] override(PhotoItem i) {
        return prefs.getString("photo:" + path(i.uri), prefs.getString("photo:" + i.uri, "AUTO|0|0")).split("\\|");
    }

    private void setOverride(int field, String value) {
        PhotoItem i = items.get(index);
        String[] o = override(i);
        o[field] = value;
        prefs.edit().putString("photo:" + path(i.uri), String.join("|", o)).apply();
    }

    // ---- control -----------------------------------------------------------------------------

    void onGesture(StereoView.Gesture g) {
        if (view.browser != null) {
            switch (g) {
                case LEFT: case UP: view.browser.turn(1); break;
                case RIGHT: case DOWN: view.browser.turn(-1); break;
                // A tap that took a little long is still meant as a tap.
                case TAP: case HOLD:
                    boolean finger = !Float.isNaN(view.tapX);
                    Browser b = view.browser;
                    if (finger) b.point(view.tapX, view.tapY);
                    b.tap();
                    if (finger) b.point(Float.NaN, Float.NaN);
                    break;
            }
            return;
        }
        if (view.menu != null) {
            menuGesture(g);
            return;
        }
        if (g == StereoView.Gesture.HOLD) {
            openMenu();
            return;
        }
        if (items.isEmpty()) {
            if (g == StereoView.Gesture.TAP) pickFolder();
            return;
        }
        int forward = prefs.getBoolean("reverse", false) ? -1 : 1;
        switch (g) {
            case LEFT: go(forward); break;
            case RIGHT: go(-forward); break;
            case TAP:
                int frame = view.tappedFrame();
                go(frame != 0 ? frame : 1);
                break;
            case UP: setZoom(view.zoom * 1.15f); break;
            case DOWN: setZoom(view.zoom / 1.15f); break;
            default: break;
        }
    }

    /** The Back button: one step out of the browser, else the menu on and off. */
    void onBack() {
        if (view.browser != null) view.browser.up();
        else if (view.menu != null) closeMenu();
        else openMenu();
    }

    void openMenu() {
        view.menuIndex = BROWSE;
        swipedX = Float.NaN;
        view.menu = menuLines();
        view.menuHint = menuHint();
        ui.removeCallbacks(slide);
        refresh();
    }

    /** Something is being pointed at, in overlay coordinates. */
    void onPoint(float x, float y) {
        if (view.browser != null) {
            if (view.browser.point(x, y)) refresh();
        } else if (view.menu != null) {
            // After a swipe the highlight stays where it was moved, until the user clearly points elsewhere.
            if (!Float.isNaN(swipedX)) {
                if (Math.hypot(x - swipedX, y - swipedY) < 90) return;
                swipedX = Float.NaN;
            }
            int line = view.menuLineAt(x, y);
            if (line >= 0 && line != view.menuIndex) {
                view.menuIndex = line;
                refresh();
            }
        }
    }

    private void setZoom(float z) {
        z = Math.max(0.4f, Math.min(4, z));
        if (Math.abs(z - 1) < 0.06f) z = 1;
        view.zoom = z;
        prefs.edit().putFloat("zoom", z).apply();
        refresh();
    }

    static final int BROWSE = 0, SWAP = 1, LAYOUT = 2, DEPTH = 3, ZOOM = 4, ORDER = 5, OUTPUT = 6,
            SLIDES = 7, DIRECTION = 8, ALIGN = 9, STRIP = 10, CLOSE = 11, LAST = 12;

    private String[] menuLines() {
        String[] o = items.isEmpty() ? new String[]{"AUTO", "0", "0"} : override(items.get(index));
        int s = prefs.getInt("slideshow", 0);
        return new String[]{
                "Browse folders",
                "This photo, swap eyes: " + (o[1].equals("1") ? "yes" : "no"),
                "This photo, format: " + Layout.valueOf(o[0]).label,
                "This photo, depth shift: " + o[2],
                String.format(Locale.ROOT, "Zoom: %d%%", Math.round(view.zoom * 100)),
                "All side-by-side files: " + (prefs.getBoolean("rightFirst", false) ? "right eye first" : "left eye first"),
                screenLine(),
                "Slideshow: " + (s == 0 ? "off" : s + " s"),
                "Swipe direction: " + (prefs.getBoolean("reverse", false) ? "reversed" : "normal"),
                "Align eyes automatically: " + (view.autoAlign ? "yes" : "no"),
                "Filmstrip: " + (view.strip.on ? "on" : "off"),
                "Close menu",
                lastLine()};
    }

    /** Set where the user points while the menu is open; NaN if nowhere. */
    float pointX = Float.NaN, pointY = Float.NaN;
    private float swipedX = Float.NaN, swipedY;

    private void menuGesture(StereoView.Gesture g) {
        int n = view.menu.length;
        switch (g) {
            case UP:
            case DOWN:
                view.menuIndex = (view.menuIndex + (g == StereoView.Gesture.UP ? 1 : n - 1)) % n;
                swipedX = pointX;
                swipedY = pointY;
                break;
            // A tap that took a little long is still meant as a tap.
            case HOLD:
            case TAP:
                float x = Float.isNaN(view.tapX) ? pointX : view.tapX, y = Float.isNaN(view.tapX) ? pointY : view.tapY;
                int line = view.menuLineAt(x, y);
                if (!Float.isNaN(view.tapX)) {
                    if (line < 0) { closeMenu(); return; }
                    view.menuIndex = line;
                }
                if (view.menuIndex == CLOSE) { closeMenu(); return; }
                if (view.menuIndex == BROWSE) {
                    // Not closeMenu(): with nothing shown in between, the browser would open elsewhere.
                    view.menu = null;
                    scheduleSlide();
                    pickFolder();
                    return;
                }
                if (view.menuIndex == LAST) { closeMenu(); lastAction(); return; }
                change(line == view.menuIndex && view.onLeftArrow(x) ? -1 : 1);
                break;
            // A finger moving right raises the value.
            case RIGHT: change(1); break;
            case LEFT: change(-1); break;
        }
        if (view.menu != null) {
            view.menu = menuLines();
            view.menuHint = menuHint();
        }
        refresh();
    }

    private void change(int by) {
        if (items.isEmpty() && view.menuIndex >= SWAP && view.menuIndex <= DEPTH) return;
        String[] o = items.isEmpty() ? null : override(items.get(index));
        switch (view.menuIndex) {
            case SWAP:
                setOverride(1, o[1].equals("1") ? "0" : "1");
                display();
                break;
            case LAYOUT:
                Layout[] all = Layout.values();
                setOverride(0, all[Math.floorMod(Layout.valueOf(o[0]).ordinal() + by, all.length)].name());
                reload();
                break;
            case DEPTH:
                setOverride(2, String.valueOf(Math.max(-20, Math.min(20, Integer.parseInt(o[2]) + by))));
                display();
                break;
            case ZOOM: setZoom(by > 0 ? view.zoom * 1.15f : view.zoom / 1.15f); break;
            case ORDER: toggle("rightFirst"); reload(); break;
            case OUTPUT: changeScreen(by); break;
            case SLIDES:
                int at = 0;
                for (int i = 0; i < SLIDESHOW.length; i++) if (SLIDESHOW[i] == prefs.getInt("slideshow", 0)) at = i;
                prefs.edit().putInt("slideshow", SLIDESHOW[Math.floorMod(at + by, SLIDESHOW.length)]).apply();
                break;
            case DIRECTION: toggle("reverse"); break;
            case ALIGN:
                view.autoAlign = !view.autoAlign;
                prefs.edit().putBoolean("align", view.autoAlign).apply();
                break;
            case STRIP:
                view.strip.on = !view.strip.on;
                prefs.edit().putBoolean("filmstrip", view.strip.on).apply();
                view.strip.show(items, index);
                break;
            default: break;
        }
    }

    private void toggle(String key) { prefs.edit().putBoolean(key, !prefs.getBoolean(key, false)).apply(); }

    private void reload() {
        generation++;
        cache.clear();
        if (!items.isEmpty()) display();
    }

    void closeMenu() {
        view.menu = null;
        refresh();
        scheduleSlide();
    }
}
