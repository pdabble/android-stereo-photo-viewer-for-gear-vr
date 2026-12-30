package com.stereoviewer;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.net.Uri;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** Runs on real sample files. Set STEREO_SAMPLES to their folder and SHOTS to save screenshots. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, qualifiers = "w960dp-h540dp-land-xhdpi")
public class ViewerTest {
    private File dir;
    private MainActivity act;

    @Before public void samples() {
        String s = System.getenv("STEREO_SAMPLES");
        Assume.assumeTrue(s != null);
        dir = new File(s);
    }

    private PhotoItem item(String name) {
        Uri u = Uri.parse("content://t/" + name);
        shadowOf(RuntimeEnvironment.getApplication().getContentResolver()).registerInputStreamSupplier(u, () -> {
            try { return new FileInputStream(new File(dir, name)); } catch (Exception e) { throw new RuntimeException(e); }
        });
        return new PhotoItem(u, null, "", name);
    }

    private StereoPhoto load(String name) throws Exception {
        return PhotoLoader.load(RuntimeEnvironment.getApplication().getContentResolver(), item(name), Layout.AUTO, false, false);
    }

    @Test public void recognisesEveryFormat() throws Exception {
        String[][] want = {{"frozenpond.mpo", "MPO"}, {"sugarshack.mpo", "MPO"}, {"noindex.mpo", "MPO"},
                {"plainA.jpg", Layout.SBS.label}, {"plainB.jpg", Layout.OU.label},
                {"plainC.jpg", Layout.SBS_HALF.label}, {"plainD.jpg", Layout.OU_HALF.label},
                {"frozenpond1.jpg", Layout.SBS.label}, {"sugarshack1.jpg", Layout.SBS.label},
                {"garden.jps", Layout.SBS.label}, {"huge_sbs.jpg", Layout.SBS.label}, {"rot_sbs.jpg", Layout.SBS.label},
                {"aloe_anaglyph.jpg", Layout.ANAGLYPH.label}, {"scene.vr.jpg", "VR photo"},
                {"aloeL.jpg", "2D"}, {"baboon.jpg", "2D"}, {"building.jpg", "2D"}, {"butterfly.jpg", "2D"},
                {"fruits.jpg", "2D"}, {"home.jpg", "2D"}, {"left01.jpg", "2D"}, {"right02.jpg", "2D"},
                {"lena.jpg", "2D"}, {"messi5.jpg", "2D"}, {"rubberwhale1.png", "2D"}, {"squirrel_cls.jpg", "2D"}};
        StringBuilder bad = new StringBuilder();
        for (String[] w : want) {
            StereoPhoto p = load(w[0]);
            int[] t = PhotoLoader.thumbnail(p.left);
            System.out.printf("%-20s %-26s aspect %.2f  sbs %.2f ou %.2f%n", w[0], p.kind, p.aspect,
                    Layout.similarity(t, true), Layout.similarity(t, false));
            if (!p.kind.equals(w[1])) bad.append(w[0]).append(" -> ").append(p.kind).append("; ");
        }
        assertEquals("", bad.toString());
    }

    @Test public void eyesAreInTheRightOrder() throws Exception {
        assertTrue(load("plainA.jpg").leftSrc.left == 0);
        assertTrue("JPS holds the right eye first", load("garden.jps").leftSrc.left > 0);
        StereoPhoto vr = load("scene.vr.jpg");
        int l = vr.left.getPixel(800, 800), r = vr.right.getPixel(800, 800);
        assertTrue(Color.red(l) > 200 && Color.blue(l) < 80);
        assertTrue(Color.blue(r) > 200 && Color.red(r) < 80);
        assertEquals(4f / 3, load("huge_sbs.jpg").aspect, 0.01);
        assertTrue(load("huge_sbs.jpg").left.getWidth() >= 3900);
    }

    @Test public void alignsViewsThatAreStoredFarApart() throws Exception {
        for (String n : new String[]{"sugarshack.mpo", "frozenpond.mpo", "plainA.jpg", "garden.jps"}) {
            StereoPhoto p = load(n);
            System.out.printf("align %-16s aspect %s -> %.3f%n", n, Arrays.toString(p.depthRange), p.comfortShift(false, 0.02f));
        }
        assertEquals(0.14, load("sugarshack.mpo").comfortShift(false, 0.02f), 0.025);
        assertNull(load("aloeL.jpg").depthRange);
        StereoPhoto p = load("plainA.jpg");
        assertTrue("near things have negative shift", p.depthRange[1] < 0);
        assertEquals("both files hold the same eyes", p.depthRange[1], load("garden.jps").depthRange[1], 0.03);
    }

    @Test public void joinsPairsAndSortsNaturally() {
        List<PhotoItem> in = new ArrayList<>();
        for (String n : new String[]{"img10.jpg", "img2.jpg", "a_R.jpg", "a_L.jpg", "b_L.jpg"})
            in.add(new PhotoItem(Uri.parse("content://t/" + n), null, "", n));
        List<PhotoItem> out = PhotoItem.arrange(in);
        assertEquals(4, out.size());
        assertEquals("a_L.jpg", out.get(0).name);
        assertNotNull(out.get(0).rightUri);
        assertNull(out.get(1).rightUri);
        assertEquals("img2.jpg", out.get(2).name);
    }

    @Test public void swipesThroughPhotosAndUsesMenu() throws Exception {
        act = Robolectric.buildActivity(MainActivity.class, new Intent(Intent.ACTION_MAIN)).setup().visible().get();
        act.view.output = StereoView.Output.HALF;
        shot("0-start");
        List<PhotoItem> items = new ArrayList<>();
        for (String n : Arrays.asList("frozenpond.mpo", "plainC.jpg", "broken.jpg", "scene.vr.jpg", "sugarshack.mpo")) items.add(item(n));
        act.show(items, "");
        settle();
        assertEquals("MPO", act.view.photo.kind);
        shot("1-mpo");
        swipe(-300, 0);
        assertEquals(1, act.index);
        shot("2-half-sbs");
        swipe(-300, 0);
        assertNotNull("broken file shows a message", act.view.message);
        shot("3-broken");
        swipe(-300, 0);
        shot("4-vr180");
        swipe(300, 0);
        swipe(300, 0);
        assertEquals(1, act.index);
        assertNull(act.view.message);
        tap();
        assertEquals(2, act.index);
        swipe(300, 0);
        swipe(0, -300);
        assertTrue(act.view.zoom > 1);
        swipe(0, 300);
        assertEquals(1f, act.view.zoom, 0);

        hold();
        assertNotNull(act.view.menu);
        assertEquals(ViewerActivity.BROWSE, act.view.menuIndex);
        swipe(0, -300);
        assertEquals("swiping moves on", ViewerActivity.SWAP, act.view.menuIndex);
        shot("5-menu");
        tapLine(ViewerActivity.SWAP, 0.6f);
        assertTrue(act.view.swap);
        tapLine(ViewerActivity.DEPTH, 0.9f);
        assertTrue(act.view.depth > 0);
        tapLine(ViewerActivity.DEPTH, 0.1f);
        assertEquals("the left arrow lowers", 0, act.view.depth, 0);
        tapLine(ViewerActivity.CLOSE, 0.5f);
        assertNull(act.view.menu);
        swipe(-300, 0);
        assertFalse("swap belongs to one photo", act.view.swap);
        swipe(300, 0);
        assertTrue("and is remembered", act.view.swap);
        act.view.output = StereoView.Output.FULL;
        hold();
        shot("6-full");
        act.onBackPressed();
        assertNull(act.view.menu);
        swipe(300, 0);
        swipe(300, 0);
        assertEquals("wraps around", 4, act.index);
        act.view.output = StereoView.Output.HALF;
        shot("7-aligned");
        int w = act.view.getWidth(), h = act.view.getHeight();
        tapAt(w * 0.25f, h * 0.92f); // the current photo itself: an ordinary tap
        assertEquals(0, act.index);
        act.view.output = StereoView.Output.FLAT;
        shot("8-strip");
        float step = h * 0.17f * 0.86f * 4 / 3 * 1.1f;
        tapAt(w / 2f + 2 * step, h * 0.92f);
        assertEquals("a tap in the filmstrip goes to that photo", 2, act.index);
        tapAt(w / 2f - step, h * 0.92f);
        assertEquals(1, act.index);
    }

    /** Taps a menu line at a part of its width, on the left half of the squeezed picture. */
    private void tapLine(int line, float across) throws Exception {
        shot("menu-now");
        int w = act.view.getWidth() / 2, h = act.view.getHeight();
        for (int y = 0; y < h; y += 4) {
            if (act.view.menuLineAt(w, y) != line) continue;
            tapAt(w * across, y + 6);
            return;
        }
        fail("menu line " + line + " is not on the screen");
    }

    private void tapAt(float x, float y) throws Exception {
        long t = SystemClock.uptimeMillis();
        event(MotionEvent.ACTION_DOWN, t, x, y);
        event(MotionEvent.ACTION_UP, t, x, y);
        settle();
    }

    @Test public void browsesFolders() throws Exception {
        java.io.File root = android.os.Environment.getExternalStorageDirectory(), trip = new java.io.File(root, "Pictures/Trip");
        assertTrue(trip.mkdirs() && new java.io.File(root, "Pictures/Empty").mkdirs());
        for (int i = 1; i <= 14; i++) copy("garden.jps", new java.io.File(trip, "g" + i + ".jps"));
        copy("sugarshack.mpo", new java.io.File(trip, "sugar.mpo"));
        shadowOf(androidx()).grantPermissions(android.Manifest.permission.READ_EXTERNAL_STORAGE);
        act = Robolectric.buildActivity(MainActivity.class, new Intent(Intent.ACTION_MAIN)).setup().visible().get();
        tap();
        wait("b0-top");
        assertNotNull("a tap without photos opens the browser", act.view.browser);
        int w = act.view.getWidth(), h = act.view.getHeight();
        point(0, 0); // Pictures is the only folder
        wait("b1-pictures");
        point(1, 0); // after Empty comes Trip
        wait("b2-trip");
        swipe(-300, 0);
        wait("b3-page2");
        point(2, 0); // 13th and 14th, then sugar
        settle();
        assertNull(act.view.browser);
        assertEquals("sugar.mpo", act.items.get(act.index).name);
        assertEquals(15, act.items.size());
        assertEquals("MPO", act.view.photo.kind);
        act.browse();
        wait("b4-again");
        act.onBackPressed();
        act.onBackPressed();
        act.onBackPressed();
        assertNotNull(act.view.browser);
        act.onBackPressed();
        assertNull("Back leaves from the top", act.view.browser);
        assertEquals("sugar.mpo", act.items.get(act.index).name);
        act.onNewIntent(new Intent(Intent.ACTION_MAIN));
        assertEquals(15, act.items.size());
    }

    @Test public void folderPickerAndBrowserNameTheSamePhoto() {
        String root = android.os.Environment.getExternalStorageDirectory().getPath();
        assertEquals(root + "/DCIM/a b.jpg", ViewerActivity.path(Uri.parse(
                "content://com.android.externalstorage.documents/tree/primary%3ADCIM/document/primary%3ADCIM%2Fa%20b.jpg")));
        assertEquals("/storage/12AB-34CD/x", ViewerActivity.path(Uri.parse(
                "content://com.android.externalstorage.documents/tree/12AB-34CD%3Ax")));
        assertEquals("content://t/1", ViewerActivity.path(Uri.parse("content://t/1")));
    }

    private android.app.Application androidx() { return org.robolectric.RuntimeEnvironment.getApplication(); }

    private static void copy(String sample, java.io.File to) throws Exception {
        java.nio.file.Files.copy(java.nio.file.Paths.get(System.getenv("STEREO_SAMPLES"), sample), to.toPath());
    }

    /** Taps a cell of the browser by column and row. */
    private void point(int column, int row) throws Exception {
        tapAt(act.view.getWidth() * (column + 0.5f) / Browser.COLUMNS, act.view.getHeight() * (0.28f + row * 0.24f));
    }

    private void wait(String name) throws Exception {
        for (int i = 0; i < 60; i++) {
            shot(name);
            Thread.sleep(20);
            shadowOf(Looper.getMainLooper()).idle();
        }
        shot(name);
    }

    private void settle() throws Exception {
        for (int i = 0; i < 400; i++) {
            Thread.sleep(10);
            shadowOf(Looper.getMainLooper()).idle();
            String[] m = act.view.message;
            if (m == null || !(m[0].startsWith("Loading") || m[0].startsWith("Looking"))) return;
        }
        fail("photo never finished loading");
    }

    private void event(int action, long down, float x, float y) {
        MotionEvent e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0);
        act.view.dispatchTouchEvent(e);
        e.recycle();
    }

    private void swipe(float dx, float dy) throws Exception {
        long t = SystemClock.uptimeMillis();
        event(MotionEvent.ACTION_DOWN, t, 800, 500);
        event(MotionEvent.ACTION_MOVE, t, 800 + dx / 2, 500 + dy / 2);
        event(MotionEvent.ACTION_UP, t, 800 + dx, 500 + dy);
        settle();
    }

    private void tap() throws Exception { swipe(3, 2); }

    private void hold() throws Exception {
        long t = SystemClock.uptimeMillis();
        event(MotionEvent.ACTION_DOWN, t, 800, 500);
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(800));
        event(MotionEvent.ACTION_UP, t, 800, 500);
        settle();
    }

    private void shot(String name) throws Exception {
        String out = System.getenv("SHOTS");
        if (out == null) return;
        View v = act.view;
        Bitmap b = Bitmap.createBitmap(v.getWidth(), v.getHeight(), Bitmap.Config.ARGB_8888);
        v.draw(new Canvas(b));
        try (FileOutputStream f = new FileOutputStream(new File(out, name + ".png"))) {
            b.compress(Bitmap.CompressFormat.PNG, 100, f);
        }
    }
}
