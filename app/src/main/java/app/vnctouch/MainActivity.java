package app.vnctouch;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

public class MainActivity extends Activity {

    // ===================== Voreinstellungen (in der App per langem Druck änderbar) =====================
    private static final String[] DEF_NAME = {"Bildschirm 1", "Bildschirm 2"};
    private static final String[] DEF_HOST = {"192.168.100.110", "192.168.100.104"};
    private static final int[] DEF_PORT = {5900, 5900};
    private static final String[] DEF_PASS = {"wbbtx", "wbbtx"};
    /** Passwort, mit dem die Einstellungen geschützt sind. */
    private static final String SETTINGS_PASSWORD = "wbbtx";
    // ===================================================================================================

    private static final int ACCENT = 0xFF3D8BFD, PANEL = 0xFF1B2027, BTN = 0xFF2A313B, TEXT = 0xFFE6E9EE;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;

    private VncView vnc;
    private TextView status;
    private LinearLayout toolbar;
    private Button showBarBtn;
    private final Button[] screenBtn = new Button[2];
    private Button modeBtn, kbdBtn, ctrlBtn, altBtn, winBtn;

    private final RfbClient[] clients = new RfbClient[2];
    private int active = 0;
    private boolean running, keyboardShown;
    private final Runnable retry = () -> connect(active);

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("vnc", MODE_PRIVATE);
        active = prefs.getInt("active", 0);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // Ab Android 11 alle Ränder (Systemleisten, Tastatur) selbst behandeln – einheitlich bis Android 15+
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        buildUi();
        vnc.setMode(prefs.getBoolean("touchpad", false) ? VncView.Mode.TOUCHPAD : VncView.Mode.DIRECT);
        updateButtons();
    }

    @Override
    protected void onStart() {
        super.onStart();
        running = true;
        hideSystemBars();
        show(active);
    }

    @Override
    protected void onStop() {
        super.onStop();
        running = false;
        ui.removeCallbacks(retry);
        for (int i = 0; i < 2; i++) {
            if (clients[i] != null) clients[i].close();
            clients[i] = null;
        }
        vnc.setClient(null);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    // ------------------------------------------------------------------ Verbindungen

    private String name(int i) { return prefs.getString("name" + i, DEF_NAME[i]); }
    private String host(int i) { return prefs.getString("host" + i, DEF_HOST[i]); }
    private int port(int i) { return prefs.getInt("port" + i, DEF_PORT[i]); }
    private String pass(int i) { return prefs.getString("pass" + i, DEF_PASS[i]); }

    /** Auf Bildschirm i umschalten. Die andere Verbindung bleibt offen, holt aber keine Bilder. */
    private void show(int i) {
        ui.removeCallbacks(retry);
        if (clients[active] != null && active != i) clients[active].setPaused(true);
        active = i;
        prefs.edit().putInt("active", i).apply();
        updateButtons();
        RfbClient c = clients[i];
        if (c == null || c.isClosed()) {
            connect(i);
        } else {
            vnc.setClient(c);
            c.setPaused(false);
            if (c.isConnected()) hideStatus();
            else showStatus("Verbinde mit " + name(i) + " (" + host(i) + ") …");
        }
    }

    private void connect(int i) {
        if (!running) return;
        ui.removeCallbacks(retry);
        if (clients[i] != null) clients[i].close();
        RfbClient c = new RfbClient(host(i), port(i), pass(i), listener);
        clients[i] = c;
        if (i == active) {
            vnc.setClient(c);
            showStatus("Verbinde mit " + name(i) + " (" + host(i) + ") …");
        }
        c.start();
    }

    private int indexOf(RfbClient c) {
        for (int i = 0; i < 2; i++) if (clients[i] == c) return i;
        return -1;
    }

    private final RfbClient.Listener listener = new RfbClient.Listener() {
        @Override public void onConnected(RfbClient c, String desktopName) {
            ui.post(() -> {
                int i = indexOf(c);
                if (i == active) hideStatus();
                if (i != active) c.setPaused(true);
            });
        }

        @Override public void onResize(RfbClient c, int w, int h) {
            ui.post(() -> { if (vnc.getClient() == c) vnc.onRemoteResize(); });
        }

        @Override public void onFrame(RfbClient c, int x, int y, int w, int h) {
            ui.post(() -> { if (vnc.getClient() == c) vnc.onRemoteFrame(x, y, w, h); });
        }

        @Override public void onDisconnected(RfbClient c, String error) {
            ui.post(() -> {
                int i = indexOf(c);
                if (i < 0) return;
                clients[i] = null;
                if (i == active && running) {
                    showStatus((error != null ? error : "Verbindung getrennt.")
                            + "\n\nNeuer Versuch in 3 Sekunden … (tippen für sofort)");
                    ui.postDelayed(retry, 3000);
                }
            });
        }
    };

    // ------------------------------------------------------------------ Oberfläche

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private GradientDrawable bg(int color, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private Button button(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(TEXT);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setMinWidth(dp(44));
        b.setMinimumWidth(dp(44));
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(12), 0, dp(12), 0);
        b.setBackground(bg(BTN, 8));
        b.setStateListAnimator(null);
        b.setOnClickListener(l);
        b.setFocusable(false); // Tastatur-Fokus bleibt auf dem VNC-Bild
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40));
        lp.setMargins(dp(3), 0, dp(3), 0);
        toolbar.addView(b, lp);
        return b;
    }

    private void separator() {
        View v = new View(this);
        v.setBackgroundColor(0xFF3A424D);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(1), dp(28));
        lp.setMargins(dp(5), 0, dp(5), 0);
        toolbar.addView(v, lp);
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);

        // Werkzeugleiste
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setBackgroundColor(PANEL);
        toolbar = new LinearLayout(this);
        toolbar.setOrientation(LinearLayout.HORIZONTAL);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.setPadding(dp(4), dp(5), dp(4), dp(5));
        scroll.addView(toolbar);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        for (int i = 0; i < 2; i++) {
            final int idx = i;
            screenBtn[i] = button(name(i), v -> { if (active != idx || clients[idx] == null) show(idx); });
            screenBtn[i].setOnLongClickListener(v -> { openSettings(); return true; });
        }
        separator();
        modeBtn = button("", v -> {
            boolean tp = vnc.getMode() != VncView.Mode.TOUCHPAD;
            vnc.setMode(tp ? VncView.Mode.TOUCHPAD : VncView.Mode.DIRECT);
            prefs.edit().putBoolean("touchpad", tp).apply();
            updateButtons();
        });
        kbdBtn = button("⌨", v -> toggleKeyboard());
        ctrlBtn = button("Strg", v -> toggleMod(VncView.MOD_CTRL));
        altBtn = button("Alt", v -> toggleMod(VncView.MOD_ALT));
        winBtn = button("Win", v -> toggleMod(VncView.MOD_SUPER));
        button("Esc", v -> vnc.typeKeysym(0xff1b));
        button("Tab", v -> vnc.typeKeysym(0xff09));
        button("←", v -> vnc.typeKeysym(0xff51));
        button("↑", v -> vnc.typeKeysym(0xff52));
        button("↓", v -> vnc.typeKeysym(0xff54));
        button("→", v -> vnc.typeKeysym(0xff53));
        button("Entf", v -> vnc.typeKeysym(0xffff));
        button("Strg+Alt+Entf", v -> {
            RfbClient c = vnc.getClient();
            if (c == null) return;
            c.key(0xffe3, true); c.key(0xffe9, true); c.key(0xffff, true);
            c.key(0xffff, false); c.key(0xffe9, false); c.key(0xffe3, false);
        });
        separator();
        button("Anpassen", v -> vnc.fitToScreen());
        button("⚙", v -> openSettings());
        button("▴", v -> setToolbarVisible(false));

        // Bildbereich mit Statusanzeige
        FrameLayout frame = new FrameLayout(this);
        vnc = new VncView(this);
        vnc.setModListener(this::updateButtons);
        frame.addView(vnc, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        status = new TextView(this);
        status.setTextColor(TEXT);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        status.setGravity(Gravity.CENTER);
        status.setPadding(dp(20), dp(16), dp(20), dp(16));
        status.setBackground(bg(0xE6111418, 12));
        status.setOnClickListener(v -> { if (clients[active] == null) connect(active); });
        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        slp.setMargins(dp(24), dp(24), dp(24), dp(24));
        frame.addView(status, slp);

        showBarBtn = new Button(this);
        showBarBtn.setText("▾");
        showBarBtn.setTextColor(TEXT);
        showBarBtn.setBackground(bg(0x99000000, 20));
        showBarBtn.setStateListAnimator(null);
        showBarBtn.setFocusable(false);
        showBarBtn.setVisibility(View.GONE);
        showBarBtn.setOnClickListener(v -> setToolbarVisible(true));
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(dp(40), dp(40), Gravity.TOP | Gravity.END);
        blp.setMargins(0, dp(6), dp(6), 0);
        frame.addView(showBarBtn, blp);

        root.addView(frame, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        // Systemleisten, Kameraaussparung und Bildschirmtastatur berücksichtigen
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int l, t, r, btm;
            if (Build.VERSION.SDK_INT >= 30) {
                Insets in = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                l = in.left; t = in.top; r = in.right; btm = in.bottom;
                keyboardShown = insets.isVisible(WindowInsets.Type.ime());
                updateButtons();
            } else {
                l = t = r = btm = 0; // Android 8–10: das System passt das Fenster selbst an
            }
            v.setPadding(l, t, r, btm);
            return insets;
        });

        boolean barVisible = prefs.getBoolean("toolbar", true);
        scroll.setVisibility(barVisible ? View.VISIBLE : View.GONE);
        showBarBtn.setVisibility(barVisible ? View.GONE : View.VISIBLE);
    }

    private void setToolbarVisible(boolean visible) {
        ((View) toolbar.getParent()).setVisibility(visible ? View.VISIBLE : View.GONE);
        showBarBtn.setVisibility(visible ? View.GONE : View.VISIBLE);
        prefs.edit().putBoolean("toolbar", visible).apply();
    }

    private void updateButtons() {
        for (int i = 0; i < 2; i++) {
            screenBtn[i].setText(name(i));
            screenBtn[i].setBackground(bg(i == active ? ACCENT : BTN, 8));
        }
        boolean tp = vnc.getMode() == VncView.Mode.TOUCHPAD;
        modeBtn.setText(tp ? "🖱 Maus" : "☝ Touch");
        int m = vnc.getStickyMods();
        ctrlBtn.setBackground(bg((m & VncView.MOD_CTRL) != 0 ? ACCENT : BTN, 8));
        altBtn.setBackground(bg((m & VncView.MOD_ALT) != 0 ? ACCENT : BTN, 8));
        winBtn.setBackground(bg((m & VncView.MOD_SUPER) != 0 ? ACCENT : BTN, 8));
        kbdBtn.setBackground(bg(keyboardShown ? ACCENT : BTN, 8));
    }

    private void toggleMod(int flag) {
        vnc.setStickyMods(vnc.getStickyMods() ^ flag);
        updateButtons();
    }

    private void toggleKeyboard() {
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (keyboardShown) {
            imm.hideSoftInputFromWindow(vnc.getWindowToken(), 0);
            keyboardShown = false;
        } else {
            vnc.requestFocus();
            imm.restartInput(vnc);
            imm.showSoftInput(vnc, InputMethodManager.SHOW_IMPLICIT);
            keyboardShown = true;
        }
        updateButtons();
    }

    private void showStatus(String text) {
        status.setText(text);
        status.setVisibility(View.VISIBLE);
    }

    private void hideStatus() { status.setVisibility(View.GONE); }

    @SuppressWarnings("deprecation")
    private void hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION);
        }
    }

    // ------------------------------------------------------------------ Einstellungen

    private EditText field(LinearLayout parent, String label, String value, int inputType) {
        TextView l = new TextView(this);
        l.setText(label);
        l.setPadding(0, dp(10), 0, 0);
        parent.addView(l);
        EditText e = new EditText(this);
        e.setText(value);
        e.setSingleLine(true);
        e.setInputType(inputType);
        parent.addView(e);
        return e;
    }

    /** Einstellungen nur nach Eingabe des Passworts öffnen. */
    private void openSettings() {
        LinearLayout f = new LinearLayout(this);
        f.setOrientation(LinearLayout.VERTICAL);
        f.setPadding(dp(22), dp(6), dp(22), 0);
        EditText pw = field(f, "Passwort für die Einstellungen", "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        AlertDialog d = new AlertDialog.Builder(this)
                .setTitle("🔒 Einstellungen")
                .setView(f)
                .setPositiveButton("OK", (dlg, w) -> {
                    if (SETTINGS_PASSWORD.equals(pw.getText().toString())) {
                        editSettings();
                    } else {
                        new AlertDialog.Builder(this)
                                .setTitle("Falsches Passwort")
                                .setMessage("Die Einstellungen bleiben gesperrt.")
                                .setPositiveButton("OK", null)
                                .show();
                    }
                })
                .setNegativeButton("Abbrechen", null)
                .create();
        // Tastatur direkt öffnen
        d.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        d.show();
        pw.requestFocus();
    }

    private void header(LinearLayout parent, String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        t.setTextColor(ACCENT);
        t.setPadding(0, dp(18), 0, 0);
        parent.addView(t);
    }

    /** Beide Bildschirme bearbeiten: Bezeichnung, IP-Adresse, Port, VNC-Passwort. */
    private void editSettings() {
        LinearLayout f = new LinearLayout(this);
        f.setOrientation(LinearLayout.VERTICAL);
        f.setPadding(dp(22), 0, dp(22), dp(10));
        EditText[] eName = new EditText[2], eHost = new EditText[2], ePort = new EditText[2], ePass = new EditText[2];
        for (int i = 0; i < 2; i++) {
            header(f, "Taste " + (i + 1));
            eName[i] = field(f, "Bezeichnung", name(i), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
            eHost[i] = field(f, "IP-Adresse", host(i), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
            ePort[i] = field(f, "Port (Standard 5900)", String.valueOf(port(i)), InputType.TYPE_CLASS_NUMBER);
            ePass[i] = field(f, "VNC-Passwort", pass(i), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        }
        ScrollView sv = new ScrollView(this);
        sv.addView(f);

        AlertDialog d = new AlertDialog.Builder(this)
                .setTitle("Einstellungen")
                .setView(sv)
                .setPositiveButton("Speichern", null)   // wird unten belegt, damit bei Fehlern der Dialog offen bleibt
                .setNeutralButton("Standardwerte", (dlg, w) -> {
                    SharedPreferences.Editor e = prefs.edit();
                    for (int i = 0; i < 2; i++) e.remove("name" + i).remove("host" + i).remove("port" + i).remove("pass" + i);
                    e.apply();
                    applySettings();
                })
                .setNegativeButton("Abbrechen", null)
                .create();
        d.show();
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            int[] ports = new int[2];
            for (int i = 0; i < 2; i++) {
                String h = eHost[i].getText().toString().trim();
                if (!h.matches("[A-Za-z0-9.\\-:]+")) {
                    eHost[i].setError("Bitte eine gültige IP-Adresse eingeben");
                    eHost[i].requestFocus();
                    return;
                }
                int p;
                try { p = Integer.parseInt(ePort[i].getText().toString().trim()); } catch (NumberFormatException ex) { p = 5900; }
                if (p > 0 && p < 100) p += 5900; // Displaynummer wie ":1" erlauben
                if (p <= 0 || p > 65535) {
                    ePort[i].setError("Port 1–65535");
                    ePort[i].requestFocus();
                    return;
                }
                ports[i] = p;
            }
            SharedPreferences.Editor e = prefs.edit();
            for (int i = 0; i < 2; i++) {
                String n = eName[i].getText().toString().trim();
                e.putString("name" + i, n.isEmpty() ? DEF_NAME[i] : n)
                 .putString("host" + i, eHost[i].getText().toString().trim())
                 .putInt("port" + i, ports[i])
                 .putString("pass" + i, ePass[i].getText().toString());
            }
            e.apply();
            d.dismiss();
            applySettings();
        });
    }

    /** Neue Einstellungen übernehmen: Tasten beschriften, Verbindungen neu aufbauen. */
    private void applySettings() {
        updateButtons();
        for (int i = 0; i < 2; i++) {
            if (clients[i] != null) { clients[i].close(); clients[i] = null; }
        }
        connect(active);
    }
}
