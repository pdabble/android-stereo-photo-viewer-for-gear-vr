package com.stereoviewer;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.text.TextPaint;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;

/**
 * Draws one frame per eye next to each other. Text and menus go into both eyes as well, so
 * they can be read inside the headset. All control is by swipe, tap and hold: no aiming.
 */
final class StereoView extends View {
    enum Output { HALF, FULL, FLAT }
    enum Gesture { LEFT, RIGHT, UP, DOWN, TAP, HOLD }

    interface Listener { void onGesture(Gesture g); }

    Output output = Output.HALF;
    StereoPhoto photo;
    boolean swap;
    float depth;
    float zoom = 1;
    boolean autoAlign = true;
    String caption;
    String[] message;
    String[] menu;
    int menuIndex;
    String menuHint;
    Browser browser;
    Filmstrip strip;
    /** Where the last touch ended, in the coordinates of drawOverlay; NaN if it was not a touch. */
    float tapX = Float.NaN, tapY = Float.NaN;
    /** What the last gesture came from: touch, scroll or key. */
    String source = "";
    private final RectF menuBox = new RectF();
    private float menuLine;
    Listener listener;

    private final Paint bitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
    private final TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Paint box = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF dst = new RectF();

    StereoView(Context c) {
        super(c);
        setBackgroundColor(Color.BLACK);
        setFocusable(true);
        setFocusableInTouchMode(true);
        setContentDescription("Stereo photo");
    }

    @Override protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        if (w == 0 || h == 0) return;
        if (output == Output.FLAT) {
            drawEye(c, w, h, true, false);
            return;
        }
        for (int eye = 0; eye < 2; eye++) {
            c.save();
            c.translate(eye * w / 2f, 0);
            c.clipRect(0, 0, w / 2f, h);
            float eyeWidth = w / 2f;
            if (output == Output.HALF) {
                c.scale(0.5f, 1);
                eyeWidth = w;
            }
            drawEye(c, eyeWidth, h, eye == 0, true);
            c.restore();
        }
    }

    private void drawEye(Canvas c, float w, float h, boolean leftEye, boolean stereo) {
        float below = stripHeight(w, h);
        h -= below;
        if (photo != null && message == null) {
            boolean left = leftEye != swap;
            float scale = Math.min(w / photo.aspect, h) * zoom;
            float pw = scale * photo.aspect, x = (w - pw) / 2, y = (h - scale) / 2;
            if (stereo) {
                float shift = depth * w + (autoAlign ? photo.comfortShift(swap, 0.02f) * pw : 0);
                x += (leftEye ? shift : -shift) / 2;
            }
            dst.set(x, y, x + pw, y + scale);
            c.drawBitmap(left ? photo.left : photo.right, left ? photo.leftSrc : photo.rightSrc, dst, bitmapPaint);
        }
        if (below > 0) {
            c.save();
            c.translate(0, h);
            strip.draw(c, w, below);
            c.restore();
        }
        // Captions stay on the picture; everything else may cover the whole screen.
        boolean captionOnly = browser == null && menu == null && message == null;
        drawOverlay(c, w, captionOnly ? h : h + below);
    }

    /** Room that the filmstrip takes at the bottom. */
    private float stripHeight(float w, float h) {
        return strip != null && strip.visible() ? Math.min(h * 0.17f, w * 0.15f) : 0;
    }

    /** @return the photo in the filmstrip under the last tap, counted from the current one; 0 for none */
    int tappedFrame() {
        if (Float.isNaN(tapX)) return 0;
        float w = output == Output.FULL ? getWidth() / 2f : getWidth(), h = getHeight(), below = stripHeight(w, h);
        return below > 0 ? strip.at(tapX, tapY - (h - below), w, below) : 0;
    }

    boolean hasOverlay() { return browser != null || menu != null || message != null || caption != null; }

    /** Menu, message or caption, whichever matters most. */
    void drawOverlay(Canvas c, float w, float h) {
        if (browser != null) {
            browser.draw(c, w, h);
            return;
        }
        // Sized by the smaller side, so it also fits the narrow eye of the full-width output.
        float line = Math.min(h / 14, w / 18);
        text.setTextSize(line * 0.62f);
        text.setTextAlign(Paint.Align.CENTER);
        if (menu != null) drawMenu(c, w, h, line);
        else if (message != null) drawLines(c, message, w / 2, h / 2, w, line);
        else if (caption != null && !caption.isEmpty()) drawLines(c, new String[]{caption}, w / 2, h - line * 1.4f, w, line);
    }

    private void drawLines(Canvas c, String[] lines, float cx, float cy, float w, float line) {
        float widest = 0;
        for (String s : lines) widest = Math.max(widest, text.measureText(s));
        widest = Math.min(widest, w * 0.86f);
        float top = cy - lines.length * line / 2;
        box.setColor(0xB0000000);
        c.drawRoundRect(cx - widest / 2 - line / 2, top - line * 0.2f, cx + widest / 2 + line / 2,
                top + lines.length * line + line * 0.2f, line / 3, line / 3, box);
        text.setColor(Color.WHITE);
        for (int i = 0; i < lines.length; i++) {
            c.drawText(fit(lines[i], w * 0.86f), cx, top + line * (i + 0.72f), text);
        }
    }

    /** Lines ending in a value (after ": ") get arrows: their left part lowers it, the rest raises it. */
    private void drawMenu(Canvas c, float w, float h, float line) {
        line = Math.min(line, h / (menu.length + 2.2f));
        text.setTextSize(line * 0.6f);
        float half = w * 0.46f, top = (h - (menu.length + 1) * line) / 2;
        menuLine = line;
        menuBox.set(w / 2 - half, top, w / 2 + half, top + menu.length * line);
        box.setColor(0xF0101820);
        c.drawRoundRect(menuBox.left, top - line / 2, menuBox.right, menuBox.bottom + line * 1.4f,
                line / 3, line / 3, box);
        for (int i = 0; i < menu.length; i++) {
            float y = top + i * line;
            boolean lit = i == menuIndex;
            box.setColor(lit ? 0xFF1F7A8C : 0xFF1A2530);
            c.drawRoundRect(menuBox.left + line / 4, y + line * 0.05f, menuBox.right - line / 4, y + line * 0.95f,
                    line / 4, line / 4, box);
            text.setColor(lit ? Color.WHITE : 0xFFC5CED6);
            c.drawText(fit(menu[i], half * 2 - line * 4), w / 2, y + line * 0.7f, text);
            if (menu[i].contains(": ")) {
                text.setTextSize(line * 1.1f);
                c.drawText("‹", menuBox.left + line, y + line * 0.82f, text);
                c.drawText("›", menuBox.right - line, y + line * 0.82f, text);
                text.setTextSize(line * 0.6f);
            }
        }
        if (menuHint != null) {
            text.setTextSize(line * 0.48f);
            text.setColor(0xFF8FA0AE);
            c.drawText(fit(menuHint, half * 2 - line), w / 2, menuBox.bottom + line * 0.85f, text);
        }
    }

    /** @return the menu line at this point, or -1 */
    int menuLineAt(float x, float y) {
        if (menu == null || !menuBox.contains(x, y)) return -1;
        return Math.min(menu.length - 1, (int) ((y - menuBox.top) / menuLine));
    }

    boolean onLeftArrow(float x) { return x < menuBox.left + menuBox.width() * 0.3f; }

    private String fit(String s, float w) {
        return TextUtils.ellipsize(s, text, w, TextUtils.TruncateAt.MIDDLE).toString();
    }

    // ---- input -------------------------------------------------------------------------------

    private float downX, downY;
    private boolean tracking, held;
    private long lastScroll;
    private final Runnable hold = () -> {
        held = true;
        send(Gesture.HOLD);
    };

    /** Finger travel that counts as a swipe. Small, since a headset may scale the pad down. */
    private float threshold() { return swipeDistance > 0 ? swipeDistance : Math.max(24, getWidth() * 0.04f); }

    /** Fixed swipe distance in touch units; 0 derives it from the view's size. */
    float swipeDistance;
    // Not View.postDelayed: in the headset this view is never attached to a window.
    private final Handler handler = new Handler(Looper.getMainLooper());

    /** Undoes what onDraw does to the overlay, so that a finger can point at things on the phone. */
    private void rememberTap(float x, float y) {
        float half = getWidth() / 2f;
        if (output != Output.FLAT && half > 0) {
            x = x % half;
            if (output == Output.HALF) x *= 2;
        }
        tapX = x;
        tapY = y;
    }

    /** Forgets a touch that has begun, because it turned out not to be one. */
    void cancelTouch() {
        handler.removeCallbacks(hold);
        tracking = false;
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        source = "touch";
        float dx = e.getX() - downX, dy = e.getY() - downY;
        boolean moved = Math.max(Math.abs(dx), Math.abs(dy)) > threshold();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = e.getX();
                downY = e.getY();
                tracking = true;
                held = false;
                handler.postDelayed(hold, 650);
                break;
            case MotionEvent.ACTION_MOVE:
                if (moved) handler.removeCallbacks(hold);
                break;
            case MotionEvent.ACTION_UP:
                handler.removeCallbacks(hold);
                if (tracking && !held) {
                    if (!moved) {
                        rememberTap(e.getX(), e.getY());
                        performClick();
                        tapX = tapY = Float.NaN;
                    }
                    else if (Math.abs(dx) >= Math.abs(dy)) send(dx < 0 ? Gesture.LEFT : Gesture.RIGHT);
                    else send(dy < 0 ? Gesture.UP : Gesture.DOWN);
                }
                tracking = false;
                break;
            case MotionEvent.ACTION_CANCEL:
                handler.removeCallbacks(hold);
                tracking = false;
                break;
            default:
                break;
        }
        return true;
    }

    @Override public boolean performClick() {
        super.performClick();
        send(Gesture.TAP);
        return true;
    }

    /** Some headset drivers and mice report swipes as scrolling. One burst is one swipe. */
    @Override public boolean onGenericMotionEvent(MotionEvent e) {
        if (e.getActionMasked() != MotionEvent.ACTION_SCROLL || !e.isFromSource(InputDevice.SOURCE_CLASS_POINTER))
            return super.onGenericMotionEvent(e);
        float x = e.getAxisValue(MotionEvent.AXIS_HSCROLL), y = e.getAxisValue(MotionEvent.AXIS_VSCROLL);
        boolean fresh = e.getEventTime() - lastScroll > 250;
        lastScroll = e.getEventTime();
        source = "scroll";
        if (fresh && (x != 0 || y != 0)) {
            if (Math.abs(x) >= Math.abs(y)) send(x > 0 ? Gesture.LEFT : Gesture.RIGHT);
            else send(y < 0 ? Gesture.UP : Gesture.DOWN);
        }
        return true;
    }

    @Override public boolean onKeyDown(int code, KeyEvent e) {
        Gesture g = gestureFor(code);
        if (g == null) return super.onKeyDown(code, e);
        source = "key";
        if (e.getRepeatCount() == 0) send(g);
        return true;
    }

    private static Gesture gestureFor(int code) {
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_PAGE_DOWN:
            case KeyEvent.KEYCODE_BUTTON_R1:
            case KeyEvent.KEYCODE_MEDIA_NEXT: return Gesture.LEFT;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_PAGE_UP:
            case KeyEvent.KEYCODE_BUTTON_L1:
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS: return Gesture.RIGHT;
            case KeyEvent.KEYCODE_DPAD_UP: return Gesture.DOWN;
            case KeyEvent.KEYCODE_DPAD_DOWN: return Gesture.UP;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_SPACE:
            case KeyEvent.KEYCODE_BUTTON_A: return Gesture.TAP;
            case KeyEvent.KEYCODE_MENU:
            case KeyEvent.KEYCODE_BUTTON_X:
            case KeyEvent.KEYCODE_BUTTON_START: return Gesture.HOLD;
            default: return null;
        }
    }

    private void send(Gesture g) { if (listener != null) listener.onGesture(g); }
}
