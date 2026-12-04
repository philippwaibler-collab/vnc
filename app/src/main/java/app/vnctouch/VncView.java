package app.vnctouch;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.SystemClock;
import android.text.InputType;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

/**
 * Zeigt den Bildschirm eines {@link RfbClient} an und übersetzt Touch-Gesten.
 *
 * Modus DIRECT (Touchscreen): Finger = Mauszeiger. Tippen = Klick, Gedrückthalten = Taste
 * gedrückt halten, Ziehen = Ziehen mit gedrückter Taste. Zwei Finger: Zoomen/Verschieben,
 * kurzer Zwei-Finger-Tipp = Rechtsklick.
 *
 * Modus TOUCHPAD: Finger bewegt einen Mauszeiger relativ. Tippen = Linksklick,
 * Doppeltippen und halten = Ziehen, Zwei-Finger-Tipp = Rechtsklick,
 * zwei Finger hoch/runter = Mausrad, zwei Finger spreizen = Zoom.
 */
public class VncView extends View {

    public enum Mode { DIRECT, TOUCHPAD }

    public interface ModListener { void onStickyModsCleared(); }

    // Modifikator-Flags für die Sondertasten-Leiste
    public static final int MOD_CTRL = 1, MOD_ALT = 2, MOD_SUPER = 4, MOD_SHIFT = 8;

    private RfbClient client;
    private Bitmap bmp;
    private final Paint bmpPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint cursorFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint cursorStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path cursorPath = new Path();

    private Mode mode = Mode.DIRECT;
    private float scale = 1f, minScale = 0.1f, maxScale = 8f, tx, ty;
    private boolean userZoomed;

    private int stickyMods;
    private ModListener modListener;

    // Gestenzustand
    private static final int IDLE = 0, PENDING = 1, PRESSED = 2, GESTURE = 3, MOVING = 4, DRAGGING = 5;
    private int state = IDLE;
    private final float slop;
    private final float density;
    private float downX, downY, lastX, lastY;
    private long downTime;
    private boolean moved;
    // Zwei-Finger
    private float gFocusX, gFocusY, gSpan, gStartFocusX, gStartFocusY, gStartSpan, wheelAcc;
    private long gStartTime;
    private boolean gMovedFar;
    private int gPointerCount;
    // Touchpad
    private float cursorX, cursorY;
    private long lastTapUpTime;
    private float lastTapX, lastTapY;

    private static final int PRESS_DELAY_MS = 70;
    private final Runnable pressRunnable = () -> {
        if (state == PENDING) {
            state = PRESSED;
            sendPointerView(downX, downY, 1);
        }
    };

    public VncView(Context ctx) {
        super(ctx);
        setFocusable(true);
        setFocusableInTouchMode(true);
        setBackgroundColor(Color.BLACK);
        slop = ViewConfiguration.get(ctx).getScaledTouchSlop();
        density = getResources().getDisplayMetrics().density;
        cursorFill.setColor(Color.WHITE);
        cursorStroke.setColor(Color.BLACK);
        cursorStroke.setStyle(Paint.Style.STROKE);
        cursorStroke.setStrokeWidth(1.5f * density);
        float d = density;
        cursorPath.moveTo(0, 0);
        cursorPath.lineTo(0, 17 * d);
        cursorPath.lineTo(4.5f * d, 13 * d);
        cursorPath.lineTo(7.5f * d, 20 * d);
        cursorPath.lineTo(10 * d, 19 * d);
        cursorPath.lineTo(7 * d, 12 * d);
        cursorPath.lineTo(12.5f * d, 12 * d);
        cursorPath.close();
    }

    // ---------------------------------------------------------------- Öffentliche API

    public void setClient(RfbClient c) {
        cancelGesture();
        client = c;
        userZoomed = false;
        syncBitmap();
        invalidate();
    }

    public RfbClient getClient() { return client; }

    public void setMode(Mode m) {
        cancelGesture();
        mode = m;
        if (m == Mode.TOUCHPAD && client != null) {
            cursorX = client.fbW / 2f;
            cursorY = client.fbH / 2f;
        }
        invalidate();
    }

    public Mode getMode() { return mode; }

    public void setModListener(ModListener l) { modListener = l; }

    public void setStickyMods(int mods) { stickyMods = mods; }

    public int getStickyMods() { return stickyMods; }

    /** Größe des Fernbildschirms hat sich geändert (UI-Thread). */
    public void onRemoteResize() {
        userZoomed = false;
        syncBitmap();
        invalidate();
    }

    /** Bereich neu zeichnen (UI-Thread). */
    public void onRemoteFrame(int x, int y, int w, int h) {
        RfbClient c = client;
        if (c == null) return;
        synchronized (c.lock) {
            if (bmp == null || bmp.getWidth() != c.fbW || bmp.getHeight() != c.fbH) {
                syncBitmap();
            } else if (x >= 0 && y >= 0 && x + w <= c.fbW && y + h <= c.fbH && w > 0 && h > 0) {
                bmp.setPixels(c.fb, y * c.fbW + x, c.fbW, x, y, w, h);
            }
        }
        invalidate();
    }

    /** Ansicht wieder an den Bildschirm anpassen. */
    public void fitToScreen() {
        userZoomed = false;
        fit();
        invalidate();
    }

    // ---------------------------------------------------------------- Darstellung

    private void syncBitmap() {
        RfbClient c = client;
        if (c == null || c.fbW <= 0 || c.fbH <= 0) {
            bmp = null;
            return;
        }
        synchronized (c.lock) {
            if (bmp == null || bmp.getWidth() != c.fbW || bmp.getHeight() != c.fbH) {
                bmp = Bitmap.createBitmap(c.fbW, c.fbH, Bitmap.Config.ARGB_8888);
                userZoomed = false;
            }
            bmp.setPixels(c.fb, 0, c.fbW, 0, 0, c.fbW, c.fbH);
            if (cursorX <= 0 && cursorY <= 0) { cursorX = c.fbW / 2f; cursorY = c.fbH / 2f; }
        }
        if (!userZoomed) fit();
    }

    private void fit() {
        if (bmp == null || getWidth() == 0 || getHeight() == 0) return;
        float s = Math.min(getWidth() / (float) bmp.getWidth(), getHeight() / (float) bmp.getHeight());
        scale = s;
        minScale = s;
        maxScale = Math.max(s * 6f, 3f * density);
        clampPan();
    }

    private void clampPan() {
        if (bmp == null) return;
        float cw = bmp.getWidth() * scale, ch = bmp.getHeight() * scale;
        float vw = getWidth(), vh = getHeight();
        tx = cw <= vw ? (vw - cw) / 2f : Math.max(vw - cw, Math.min(0, tx));
        ty = ch <= vh ? (vh - ch) / 2f : Math.max(vh - ch, Math.min(0, ty));
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        if (!userZoomed) fit(); else clampPan();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (bmp == null) return;
        canvas.save();
        canvas.translate(tx, ty);
        canvas.scale(scale, scale);
        bmpPaint.setFilterBitmap(scale < 1.5f);
        canvas.drawBitmap(bmp, 0, 0, bmpPaint);
        canvas.restore();
        if (mode == Mode.TOUCHPAD) {
            canvas.save();
            canvas.translate(tx + cursorX * scale, ty + cursorY * scale);
            canvas.drawPath(cursorPath, cursorFill);
            canvas.drawPath(cursorPath, cursorStroke);
            canvas.restore();
        }
    }

    private int toFbX(float vx) { return Math.round((vx - tx) / scale); }
    private int toFbY(float vy) { return Math.round((vy - ty) / scale); }

    private void sendPointerView(float vx, float vy, int mask) {
        if (client != null && client.isConnected()) client.pointer(toFbX(vx), toFbY(vy), mask);
    }

    private void sendPointerCursor(int mask) {
        if (client != null && client.isConnected()) client.pointer(Math.round(cursorX), Math.round(cursorY), mask);
    }

    // ---------------------------------------------------------------- Touch

    private void cancelGesture() {
        removeCallbacks(pressRunnable);
        if (state == PRESSED) sendPointerView(lastX, lastY, 0);
        if (state == DRAGGING) sendPointerCursor(0);
        state = IDLE;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (client == null || bmp == null) return true;
        int action = e.getActionMasked();
        int count = e.getPointerCount();

        if (action == MotionEvent.ACTION_POINTER_DOWN && count == 2 && state != GESTURE) {
            // Zweiter Finger: in Zoom-/Gestenmodus wechseln
            removeCallbacks(pressRunnable);
            if (state == PRESSED) sendPointerView(lastX, lastY, 0);   // gedrückte Taste lösen
            if (state == DRAGGING) sendPointerCursor(0);
            state = GESTURE;
            gStartTime = SystemClock.uptimeMillis();
            gMovedFar = false;
            wheelAcc = 0;
            gPointerCount = 2;
            resetGestureBase(e, -1);
            gStartFocusX = gFocusX; gStartFocusY = gFocusY; gStartSpan = gSpan;
            return true;
        }

        if (state == GESTURE) {
            handleGesture(e, action);
            return true;
        }

        if (mode == Mode.DIRECT) handleDirect(e, action);
        else handleTouchpad(e, action);
        return true;
    }

    private void resetGestureBase(MotionEvent e, int skipIndex) {
        float sx = 0, sy = 0; int n = 0;
        for (int i = 0; i < e.getPointerCount(); i++) {
            if (i == skipIndex) continue;
            sx += e.getX(i); sy += e.getY(i); n++;
        }
        if (n == 0) return;
        gFocusX = sx / n; gFocusY = sy / n;
        float span = 0;
        for (int i = 0; i < e.getPointerCount(); i++) {
            if (i == skipIndex) continue;
            span += (float) Math.hypot(e.getX(i) - gFocusX, e.getY(i) - gFocusY);
        }
        gSpan = n > 1 ? span / n : 0;
    }

    private void handleGesture(MotionEvent e, int action) {
        switch (action) {
            case MotionEvent.ACTION_POINTER_DOWN:
                gPointerCount = Math.max(gPointerCount, e.getPointerCount());
                resetGestureBase(e, -1);
                break;
            case MotionEvent.ACTION_MOVE: {
                if (e.getPointerCount() < 2) break;
                float oldFx = gFocusX, oldFy = gFocusY, oldSpan = gSpan;
                resetGestureBase(e, -1);
                if (Math.hypot(gFocusX - gStartFocusX, gFocusY - gStartFocusY) > slop * 1.5f
                        || Math.abs(gSpan - gStartSpan) > slop) gMovedFar = true;
                if (!gMovedFar) break;

                boolean zoomAllowed = true;
                if (mode == Mode.TOUCHPAD) {
                    // Senkrechte Bewegung ohne Spreizen = Mausrad
                    float spanChange = Math.abs(gSpan - gStartSpan);
                    float vertical = gFocusY - gStartFocusY;
                    if (spanChange < 40 * density && Math.abs(vertical) > spanChange) {
                        zoomAllowed = false;
                        wheelAcc += gFocusY - oldFy;
                        float step = 24 * density;
                        while (Math.abs(wheelAcc) >= step) {
                            int mask = wheelAcc < 0 ? 16 : 8; // Finger hoch = runter scrollen (wie Touchpad)
                            sendPointerCursor(mask);
                            sendPointerCursor(0);
                            wheelAcc -= Math.signum(wheelAcc) * step;
                        }
                    }
                }
                if (zoomAllowed) {
                    float factor = oldSpan > 10 && gSpan > 10 ? gSpan / oldSpan : 1f;
                    float ns = Math.max(minScale, Math.min(maxScale, scale * factor));
                    // Um den Fokuspunkt zoomen und mit ihm verschieben
                    float fbx = (oldFx - tx) / scale, fby = (oldFy - ty) / scale;
                    scale = ns;
                    tx = gFocusX - fbx * scale;
                    ty = gFocusY - fby * scale;
                    userZoomed = scale > minScale * 1.01f;
                    clampPan();
                    invalidate();
                }
                break;
            }
            case MotionEvent.ACTION_POINTER_UP:
                if (!gMovedFar && SystemClock.uptimeMillis() - gStartTime < 300 && gPointerCount == 2) {
                    // Zwei-Finger-Tipp = Rechtsklick
                    if (mode == Mode.DIRECT) {
                        float px = e.getX(0), py = e.getY(0);
                        sendPointerView(px, py, 0);
                        sendPointerView(px, py, 4);
                        sendPointerView(px, py, 0);
                    } else {
                        sendPointerCursor(4);
                        sendPointerCursor(0);
                    }
                    gMovedFar = true; // nur einmal auslösen
                }
                resetGestureBase(e, e.getActionIndex());
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                state = IDLE;
                break;
        }
    }

    private void handleDirect(MotionEvent e, int action) {
        float x = e.getX(), y = e.getY();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                downX = lastX = x; downY = lastY = y;
                state = PENDING;
                sendPointerView(x, y, 0); // Zeiger hinbewegen (Hover-Effekte)
                postDelayed(pressRunnable, PRESS_DELAY_MS);
                break;
            case MotionEvent.ACTION_MOVE:
                if (state == PENDING && Math.hypot(x - downX, y - downY) > slop) {
                    removeCallbacks(pressRunnable);
                    state = PRESSED;
                    sendPointerView(downX, downY, 1);
                }
                if (state == PRESSED) {
                    lastX = x; lastY = y;
                    sendPointerView(x, y, 1);
                }
                break;
            case MotionEvent.ACTION_UP:
                removeCallbacks(pressRunnable);
                if (state == PENDING) {
                    sendPointerView(downX, downY, 1);
                    sendPointerView(downX, downY, 0);
                } else if (state == PRESSED) {
                    sendPointerView(x, y, 0);
                }
                state = IDLE;
                break;
            case MotionEvent.ACTION_CANCEL:
                cancelGesture();
                break;
        }
    }

    private void handleTouchpad(MotionEvent e, int action) {
        float x = e.getX(), y = e.getY();
        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                downX = lastX = x; downY = lastY = y;
                downTime = SystemClock.uptimeMillis();
                moved = false;
                boolean doubleTap = downTime - lastTapUpTime < 300
                        && Math.hypot(x - lastTapX, y - lastTapY) < slop * 4;
                if (doubleTap) {
                    state = DRAGGING;
                    sendPointerCursor(1);
                } else {
                    state = MOVING;
                }
                break;
            }
            case MotionEvent.ACTION_MOVE: {
                if (!moved && Math.hypot(x - downX, y - downY) > slop) moved = true;
                if (!moved) break;
                float dx = x - lastX, dy = y - lastY;
                lastX = x; lastY = y;
                // Beschleunigung: schnelle Bewegungen gehen weiter
                float speed = (float) Math.hypot(dx, dy) / density;
                float accel = 1f + Math.min(2f, speed / 12f);
                float k = accel / scale;
                cursorX = Math.max(0, Math.min(bmp.getWidth() - 1, cursorX + dx * k));
                cursorY = Math.max(0, Math.min(bmp.getHeight() - 1, cursorY + dy * k));
                sendPointerCursor(state == DRAGGING ? 1 : 0);
                keepCursorVisible();
                invalidate();
                break;
            }
            case MotionEvent.ACTION_UP: {
                long now = SystemClock.uptimeMillis();
                boolean tap = !moved && now - downTime < 250;
                if (state == DRAGGING) {
                    sendPointerCursor(0);                 // beendet Ziehen bzw. zweiten Klick des Doppelklicks
                    lastTapUpTime = 0;
                } else if (tap) {
                    sendPointerCursor(1);
                    sendPointerCursor(0);
                    lastTapUpTime = now;
                    lastTapX = x; lastTapY = y;
                }
                state = IDLE;
                break;
            }
            case MotionEvent.ACTION_CANCEL:
                cancelGesture();
                break;
        }
    }

    private void keepCursorVisible() {
        float vx = tx + cursorX * scale, vy = ty + cursorY * scale;
        float m = 40 * density;
        boolean changed = false;
        if (vx < m) { tx += m - vx; changed = true; }
        if (vx > getWidth() - m) { tx -= vx - (getWidth() - m); changed = true; }
        if (vy < m) { ty += m - vy; changed = true; }
        if (vy > getHeight() - m) { ty -= vy - (getHeight() - m); changed = true; }
        if (changed) clampPan();
    }

    // ---------------------------------------------------------------- Tastatur

    @Override
    public boolean onCheckIsTextEditor() { return true; }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_FULLSCREEN
                | EditorInfo.IME_ACTION_NONE;
        return new BaseInputConnection(this, false) {
            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                String s = text.toString();
                for (int i = 0; i < s.length(); ) {
                    int cp = s.codePointAt(i);
                    i += Character.charCount(cp);
                    typeKeysym(charToKeysym(cp));
                }
                return true;
            }

            @Override
            public boolean setComposingText(CharSequence text, int newCursorPosition) {
                // Keine Vorschläge/Komposition: direkt übernehmen
                return commitText(text, newCursorPosition);
            }

            @Override
            public boolean deleteSurroundingText(int before, int after) {
                for (int i = 0; i < before; i++) typeKeysym(0xff08);
                for (int i = 0; i < after; i++) typeKeysym(0xffff);
                return true;
            }

            @Override
            public boolean sendKeyEvent(KeyEvent event) {
                handleKeyEvent(event);
                return true;
            }

            @Override
            public boolean performEditorAction(int actionCode) {
                typeKeysym(0xff0d);
                return true;
            }
        };
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK || isVolumeKey(keyCode)) return super.onKeyDown(keyCode, event);
        return handleKeyEvent(event) || super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK || isVolumeKey(keyCode)) return super.onKeyUp(keyCode, event);
        return handleKeyEvent(event) || super.onKeyUp(keyCode, event);
    }

    private static boolean isVolumeKey(int k) {
        return k == KeyEvent.KEYCODE_VOLUME_UP || k == KeyEvent.KEYCODE_VOLUME_DOWN || k == KeyEvent.KEYCODE_VOLUME_MUTE;
    }

    private boolean handleKeyEvent(KeyEvent ev) {
        if (client == null) return false;
        int a = ev.getAction();
        if (a == KeyEvent.ACTION_MULTIPLE && ev.getKeyCode() == KeyEvent.KEYCODE_UNKNOWN) {
            String chars = ev.getCharacters();
            if (chars != null) for (int i = 0; i < chars.length(); ) {
                int cp = chars.codePointAt(i);
                i += Character.charCount(cp);
                typeKeysym(charToKeysym(cp));
            }
            return true;
        }
        if (a != KeyEvent.ACTION_DOWN && a != KeyEvent.ACTION_UP) return false;
        boolean down = a == KeyEvent.ACTION_DOWN;
        int ks = specialKeysym(ev.getKeyCode());
        if (ks == 0) {
            int uc = ev.getUnicodeChar(ev.getMetaState() & ~(KeyEvent.META_CTRL_MASK | KeyEvent.META_ALT_MASK));
            if (uc == 0 || (uc & KeyCharacterMap.COMBINING_ACCENT) != 0) return false;
            ks = charToKeysym(uc);
        }
        if (down) applyStickyMods(true);
        client.key(ks, down);
        if (!down) applyStickyMods(false);
        return true;
    }

    /** Taste drücken und loslassen, inkl. eventuell aktivierter Strg/Alt-Sondertasten. */
    public void typeKeysym(int keysym) {
        if (client == null) return;
        applyStickyMods(true);
        client.key(keysym, true);
        client.key(keysym, false);
        applyStickyMods(false);
    }

    private void applyStickyMods(boolean down) {
        if (stickyMods == 0) return;
        if ((stickyMods & MOD_CTRL) != 0) client.key(0xffe3, down);
        if ((stickyMods & MOD_ALT) != 0) client.key(0xffe9, down);
        if ((stickyMods & MOD_SUPER) != 0) client.key(0xffeb, down);
        if ((stickyMods & MOD_SHIFT) != 0) client.key(0xffe1, down);
        if (!down) {
            stickyMods = 0;
            if (modListener != null) modListener.onStickyModsCleared();
        }
    }

    static int charToKeysym(int cp) {
        if (cp == '\n' || cp == '\r') return 0xff0d;
        if (cp == '\t') return 0xff09;
        if (cp == '\b') return 0xff08;
        if (cp >= 0x20 && cp <= 0x7e) return cp;
        if (cp >= 0xa0 && cp <= 0xff) return cp;
        return 0x01000000 | cp;
    }

    static int specialKeysym(int kc) {
        switch (kc) {
            case KeyEvent.KEYCODE_DEL: return 0xff08;
            case KeyEvent.KEYCODE_FORWARD_DEL: return 0xffff;
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER: return 0xff0d;
            case KeyEvent.KEYCODE_TAB: return 0xff09;
            case KeyEvent.KEYCODE_ESCAPE: return 0xff1b;
            case KeyEvent.KEYCODE_DPAD_LEFT: return 0xff51;
            case KeyEvent.KEYCODE_DPAD_UP: return 0xff52;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return 0xff53;
            case KeyEvent.KEYCODE_DPAD_DOWN: return 0xff54;
            case KeyEvent.KEYCODE_MOVE_HOME: return 0xff50;
            case KeyEvent.KEYCODE_MOVE_END: return 0xff57;
            case KeyEvent.KEYCODE_PAGE_UP: return 0xff55;
            case KeyEvent.KEYCODE_PAGE_DOWN: return 0xff56;
            case KeyEvent.KEYCODE_INSERT: return 0xff63;
            case KeyEvent.KEYCODE_SHIFT_LEFT: return 0xffe1;
            case KeyEvent.KEYCODE_SHIFT_RIGHT: return 0xffe2;
            case KeyEvent.KEYCODE_CTRL_LEFT: return 0xffe3;
            case KeyEvent.KEYCODE_CTRL_RIGHT: return 0xffe4;
            case KeyEvent.KEYCODE_ALT_LEFT: return 0xffe9;
            case KeyEvent.KEYCODE_ALT_RIGHT: return 0xfe03;
            case KeyEvent.KEYCODE_META_LEFT: return 0xffeb;
            case KeyEvent.KEYCODE_META_RIGHT: return 0xffec;
            default:
                if (kc >= KeyEvent.KEYCODE_F1 && kc <= KeyEvent.KEYCODE_F12) return 0xffbe + (kc - KeyEvent.KEYCODE_F1);
                return 0;
        }
    }
}
