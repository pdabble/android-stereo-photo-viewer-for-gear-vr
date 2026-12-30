package com.stereoviewer;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;

/**
 * The app inside the headset, as a real Gear VR application. Photos hang in space or surround
 * you, and head tracking and lens correction come from the VR driver (Hellmet).
 */
public final class VrActivity extends ViewerActivity implements SurfaceHolder.Callback {
    /** The package that the Gear VR library asks for its driver. Hellmet installs under this name. */
    private static final String DRIVER = "com.oculus.systemdriver";
    /** Swipe length in touchpad units. Slow strokes across the whole pad give only about 300. */
    private static final float SWIPE = 60, SWIPE_CHOOSING = 110;
    /** Largest size of a photo at 100 % zoom, as tangents of half the angle: 80 x 64 degrees. */
    private static final float FIT_WIDTH = 0.84f, FIT_HEIGHT = 0.625f;

    private static final int PANEL_W = 1280, PANEL_H = 960;

    private long vr;
    private SurfaceView surface;
    private boolean hasSurface;
    private StereoPhoto shown;
    private boolean shownSwap;
    /** The filmstrip hangs just below the photo, but never so low that one cannot see it. As tangents. */
    private static final float STRIP_LOWEST = 0.625f;
    private float stripAt = STRIP_LOWEST + 0.13f;
    private int stripVersion = -1;
    private final Handler handler = new Handler(Looper.getMainLooper());

    static boolean available(Context c) {
        try {
            c.getPackageManager().getPackageInfo(DRIVER, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    @Override protected void onCreate(Bundle state) {
        if (available(this)) {
            System.loadLibrary("vrapi");
            System.loadLibrary("stereoviewer");
            vr = nativeCreate();
        }
        super.onCreate(state);
        if (vr == 0) onProblem("Hellmet is not installed on this phone");
    }

    @Override void createScreen() {
        view.swipeDistance = SWIPE;
        newSurface();
    }

    // ---- life cycle ----------------------------------------------------------------------------

    @Override protected void onResume() {
        super.onResume();
        if (vr != 0) nativeResumed(vr, true);
        handler.postDelayed(askForSurface, 1000);
    }

    /**
     * After the phone slept a second time, Android 9 was seen to resume us with a SurfaceView that
     * never gets its surface back, however often it is laid out. A new one gets a surface at once.
     */
    private final Runnable askForSurface = new Runnable() {
        @Override public void run() {
            if (hasSurface) return;
            android.util.Log.i("StereoViewer", "no surface, making a new view");
            newSurface();
            handler.postDelayed(this, 1500);
        }
    };

    private void newSurface() {
        if (surface != null) surface.getHolder().removeCallback(this);
        surface = new SurfaceView(this);
        surface.getHolder().addCallback(this);
        setContentView(surface);
    }

    @Override protected void onPause() {
        handler.removeCallbacks(askForSurface);
        handler.removeCallbacks(remoteHold);
        remotePress = false;
        if (vr != 0) nativeResumed(vr, false);
        super.onPause();
    }

    @Override protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
        long v = vr;
        vr = 0;
        if (v != 0) nativeDestroy(v);
    }

    @Override public void surfaceCreated(SurfaceHolder h) { }

    @Override public void surfaceChanged(SurfaceHolder h, int format, int w, int ht) {
        hasSurface = true;
        if (vr != 0) nativeSurface(vr, h.getSurface());
    }

    @Override public void surfaceDestroyed(SurfaceHolder h) {
        hasSurface = false;
        if (vr != 0) nativeSurface(vr, null);
    }

    /** VR cannot run: go on with the flat view and say why. Called from any thread. */
    void onProblem(String why) {
        handler.post(() -> {
            if (isFinishing()) return;
            startActivity(new Intent(this, MainActivity.class).setAction(Intent.ACTION_MAIN)
                    .putExtra(MainActivity.EXTRA_PROBLEM, why));
            finish();
        });
    }

    // ---- picture -------------------------------------------------------------------------------

    @Override boolean surround() { return true; }

    @Override void refresh() {
        if (vr == 0) return;
        StereoPhoto p = view.message == null || view.browser != null ? view.photo : null;
        boolean fresh = p != null && (p != shown || view.swap != shownSwap);
        Bitmap left = null, right = null;
        float[] s = new float[18];
        if (p != null) {
            Bitmap a = view.swap ? p.right : p.left, b = view.swap ? p.left : p.right;
            if (fresh) {
                left = plain(a);
                right = a == b ? null : plain(b);
                shown = p;
                shownSwap = view.swap;
            }
            s[0] = 1;
            corners(s, 1, a, view.swap ? p.rightSrc : p.leftSrc);
            corners(s, 5, b, view.swap ? p.leftSrc : p.rightSrc);
            float h = Math.min(FIT_WIDTH / p.aspect, FIT_HEIGHT) * view.zoom;
            float w = h * p.aspect;
            s[9] = w;
            s[10] = h;
            // depth moves both eyes together by that part of a 100 % wide picture
            float slide = view.depth * FIT_WIDTH;
            // Photos hang at infinity, so their background may not lie deeper than that.
            if (view.autoAlign) slide += p.comfortShift(view.swap, 0) * w;
            s[11] = slide;
            stripAt = (p.surround != null ? STRIP_LOWEST : Math.min(h, STRIP_LOWEST)) + 0.13f;
            if (p.surround != null) System.arraycopy(p.surround, 0, s, 12, 3);
            s[15] = view.menu != null || view.browser != null ? 0.3f : 1;
        }
        Bitmap panel = null;
        if (view.hasOverlay()) {
            // 2 means: something to choose from, so put it where the user looks and show the pointer.
            s[16] = view.menu != null || view.browser != null ? 2 : 1;
            panel = Bitmap.createBitmap(PANEL_W, PANEL_H, Bitmap.Config.ARGB_8888);
            view.drawOverlay(new Canvas(panel), PANEL_W, PANEL_H);
        }
        Bitmap strip = null;
        if (view.strip.visible() && !choosing()) {
            s[17] = stripAt;
            if (stripVersion != view.strip.version) {
                stripVersion = view.strip.version;
                strip = Bitmap.createBitmap(1200, 200, Bitmap.Config.ARGB_8888);
                view.strip.draw(new Canvas(strip), 1200, 200);
            }
        }
        nativeUpdate(vr, left, right, fresh, panel, strip, s);
    }

    private static void corners(float[] s, int at, Bitmap b, Rect r) {
        // Half a pixel inwards, so that the other eye does not bleed in at the seam.
        s[at] = (r.left + 0.5f) / b.getWidth();
        s[at + 1] = (r.top + 0.5f) / b.getHeight();
        s[at + 2] = (r.right - 0.5f) / b.getWidth();
        s[at + 3] = (r.bottom - 0.5f) / b.getHeight();
    }

    /** The graphics side reads 8 bits per channel; wide-colour files may decode to something else. */
    private static Bitmap plain(Bitmap b) {
        return b.getConfig() == Bitmap.Config.ARGB_8888 ? b : b.copy(Bitmap.Config.ARGB_8888, false);
    }

    // ---- menu ----------------------------------------------------------------------------------

    @Override String screenLine() { return "Straighten the view (look ahead, then tap)"; }

    @Override void changeScreen(int by) {
        if (vr != 0) nativeRecenter(vr);
        closeMenu();
    }

    @Override String lastLine() { return "Exit"; }

    @Override void lastAction() {
        if (vr != 0) nativeHome(vr);
        // In case the driver has no home to return to.
        handler.postDelayed(this::finishAffinity, 700);
    }

    @Override String[] folderPrompt() {
        return new String[]{"No photos chosen yet", "Tap to browse folders"};
    }

    @Override void pickFolder() {
        if (mayRead()) browse();
        else say("Stereo Viewer may not look into your folders yet.", "Take the phone out, open Stereo Viewer once",
                "and allow access to photos and files.");
    }

    @Override String menuHint() {
        return (byRemote ? "Point at a line and pull the trigger" : "Look at a line and tap the touchpad") + (lastInput.isEmpty() ? "" : "   ·   last input: " + lastInput);
    }

    // ---- touchpad and buttons --------------------------------------------------------------------

    private long lastTouch = -10000, lastBack = -10000, lastGestureAt = -10000;
    private StereoView.Gesture lastGesture;
    private String lastSource = "", lastInput = "";

    /**
     * Drivers may report one press in several ways: as a touch, as a key and in their own state.
     * The same gesture from a second source right after the first one is that same press.
     */
    @Override void onGesture(StereoView.Gesture g) {
        String source = view.source;
        long now = SystemClock.uptimeMillis();
        boolean echo = g == lastGesture && !source.equals(lastSource) && now - lastGestureAt < 500;
        android.util.Log.i("StereoViewer", "input " + g + " from " + source + (echo ? " (echo, ignored)" : ""));
        if (echo) return;
        lastGesture = g;
        lastSource = source;
        lastGestureAt = now;
        lastInput = g.name().toLowerCase(java.util.Locale.ROOT) + " (" + source + ")";
        // Touch positions on the pad say nothing about where the user looks.
        view.tapX = view.tapY = Float.NaN;
        // While choosing, a slightly crooked tap should not count as a swipe.
        super.onGesture(g);
        view.swipeDistance = choosing() ? SWIPE_CHOOSING : SWIPE;
    }

    private boolean choosing() { return view.menu != null || view.browser != null; }

    private volatile float gazeX, gazeY;
    private volatile boolean gazeWaiting, gazeRemote;
    private boolean byRemote;

    /** Where on the panel the user looks or points the remote, 0 to 1 from its top left. Render thread. */
    void onGaze(float x, float y, boolean remote) {
        gazeRemote = remote;
        gazeX = x * PANEL_W;
        gazeY = y * PANEL_H;
        if (gazeWaiting) return;
        gazeWaiting = true;
        handler.post(() -> {
            gazeWaiting = false;
            pointX = gazeX;
            pointY = gazeY;
            onPoint(pointX, pointY);
            if (byRemote != gazeRemote) {
                byRemote = gazeRemote;
                if (view.menu != null) {
                    view.menuHint = menuHint();
                    refresh();
                }
            }
        });
    }

    @Override public boolean dispatchTouchEvent(MotionEvent e) {
        lastTouch = SystemClock.uptimeMillis();
        if (remoteJustUsed()) {
            view.cancelTouch();
            return true;
        }
        if (vr != 0) nativeLooking(vr);
        return view.onTouchEvent(e);
    }

    // ---- the Gear VR Controller ----------------------------------------------------------------

    /** Finger travel on the remote's pad, which is about 300 units across. */
    private static final float REMOTE_SWIPE = 80, REMOTE_SWIPE_CHOOSING = 120;

    private long lastRemote = -10000;
    private boolean remoteHeld, remotePress, remoteTouched, remoteSwipe;
    private float remoteX, remoteY, remoteStartX, remoteStartY;
    private final Runnable remoteHold = () -> {
        remotePress = false;
        fromRemote(StereoView.Gesture.HOLD);
    };

    /** Drivers also pass the remote off as the headset's touchpad; those copies are to be ignored. */
    private boolean remoteJustUsed() { return SystemClock.uptimeMillis() - lastRemote < 400; }

    /**
     * State of the remote, every frame while it is used. Trigger and pad click do the same thing:
     * select in a menu, otherwise next photo, or the menu when held. Resting a finger on the pad
     * does nothing; moving it far enough is a swipe. Called from the render thread.
     */
    void onRemote(boolean touched, float x, float y, boolean held, boolean back) {
        handler.post(() -> {
            lastRemote = SystemClock.uptimeMillis();
            view.cancelTouch();
            if (back) back();
            if (held && !remoteHeld) {
                remoteSwipe = false;
                // At once in menus, because letting go of the trigger moves the hand.
                if (choosing()) fromRemote(StereoView.Gesture.TAP);
                else {
                    remotePress = true;
                    handler.postDelayed(remoteHold, 650);
                }
            } else if (!held && remoteHeld) {
                handler.removeCallbacks(remoteHold);
                if (remotePress) fromRemote(StereoView.Gesture.TAP);
                remotePress = false;
            }
            remoteHeld = held;
            if (touched && !remoteTouched) {
                remoteStartX = x;
                remoteStartY = y;
                remoteSwipe = !held;
            }
            if (touched) {
                remoteX = x;
                remoteY = y;
            } else if (remoteTouched && remoteSwipe) {
                float dx = remoteX - remoteStartX, dy = remoteY - remoteStartY;
                if (Math.max(Math.abs(dx), Math.abs(dy)) >= (choosing() ? REMOTE_SWIPE_CHOOSING : REMOTE_SWIPE)) {
                    if (Math.abs(dx) >= Math.abs(dy)) fromRemote(dx < 0 ? StereoView.Gesture.LEFT : StereoView.Gesture.RIGHT);
                    else fromRemote(dy < 0 ? StereoView.Gesture.UP : StereoView.Gesture.DOWN);
                }
            }
            remoteTouched = touched;
        });
    }

    private void fromRemote(StereoView.Gesture g) {
        view.source = "remote";
        onGesture(g);
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent e) {
        return view.onGenericMotionEvent(e) || super.dispatchGenericMotionEvent(e);
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        if (e.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (e.getAction() == KeyEvent.ACTION_UP && !e.isCanceled()) back();
            return true;
        }
        if (remoteJustUsed()) return true;
        if (e.getAction() == KeyEvent.ACTION_DOWN && view.onKeyDown(e.getKeyCode(), e)) return true;
        return super.dispatchKeyEvent(e);
    }

    /** Back never ends the show at once: it opens the menu, whose last line is the way out. */
    private void back() {
        long now = SystemClock.uptimeMillis();
        android.util.Log.i("StereoViewer", "input BACK");
        if (now - lastBack < 600) return; // the same press, reported twice
        lastBack = now;
        lastInput = "back";
        onBack();
        view.swipeDistance = choosing() ? SWIPE_CHOOSING : SWIPE;
    }

    private boolean padDown;
    private float padX, padY, padStartX, padStartY;
    private long padSince;

    /**
     * Touchpad state read straight from the driver, once per frame while touched. Drivers normally
     * send ordinary touches as well, so this waits a moment and steps in only if none arrived.
     * Called from the render thread.
     */
    void onPad(boolean down, float x, float y, int pressed) {
        handler.post(() -> {
            long now = SystemClock.uptimeMillis();
            if ((pressed & 2) != 0) handler.postDelayed(this::back, 150);
            if ((pressed & 1) != 0 && !down) unlessTouched(now, StereoView.Gesture.TAP);
            if (down && !padDown) {
                padStartX = x;
                padStartY = y;
                padSince = now;
            }
            if (down) {
                padX = x;
                padY = y;
            } else if (padDown) {
                float dx = padX - padStartX, dy = padY - padStartY;
                StereoView.Gesture g;
                if (Math.max(Math.abs(dx), Math.abs(dy)) < view.swipeDistance) {
                    g = now - padSince > 650 ? StereoView.Gesture.HOLD : StereoView.Gesture.TAP;
                } else if (Math.abs(dx) >= Math.abs(dy)) {
                    g = dx < 0 ? StereoView.Gesture.LEFT : StereoView.Gesture.RIGHT;
                } else {
                    g = dy < 0 ? StereoView.Gesture.UP : StereoView.Gesture.DOWN;
                }
                unlessTouched(padSince, g);
            }
            padDown = down;
        });
    }

    private void unlessTouched(long since, StereoView.Gesture g) {
        handler.postDelayed(() -> { if (lastTouch < since - 200) { view.source = "driver"; onGesture(g); } }, 150);
    }

    private native long nativeCreate();
    private native void nativeDestroy(long vr);
    private native void nativeResumed(long vr, boolean resumed);
    private native void nativeSurface(long vr, android.view.Surface s);
    private native void nativeUpdate(long vr, Bitmap left, Bitmap right, boolean photo, Bitmap panel, Bitmap strip,
                                     float[] scene);
    private native void nativeRecenter(long vr);
    private native void nativeLooking(long vr);
    private native void nativeHome(long vr);
}
