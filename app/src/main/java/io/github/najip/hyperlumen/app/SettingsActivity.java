package io.github.najip.hyperlumen.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.OutputStream;
import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;

import io.github.najip.hyperlumen.Prefs;

/**
 * The settings screen. Built in code (no layouts), so the whole UI is in this one file.
 *
 * Four tabs: Look (on/off, quality, the lit edge, with a live preview), Glass (liquid glass and
 * what moves it), Places (where it shows: notifications, control center, island, launcher) and
 * System (restart, updates, diagnostics, reset).
 *
 * Every change is saved and pushed to SystemUI / the launcher right away, also while a slider
 * is being dragged (a few times a second), so the effect can be watched live.
 * Settings that do nothing in the current state (glass options on Efficient, gyro options with
 * the gyro off) are dimmed instead of hidden, so nothing jumps around.
 *
 * Colours come from the system's own palette (the wallpaper colours on Android 12+), so the
 * app matches the phone in both light and dark mode.
 */
public final class SettingsActivity extends Activity {
    private static final String[] TABS = {"Look", "Glass", "Places", "System"};
    private static final String STATE_TAB = "tab";

    private SharedPreferences prefs;
    private boolean moduleActive;
    private boolean dark;
    private float dp;
    private int tab;

    // Palette (filled in palette())
    private int cBg, cCard, cInset, cText, cMuted, cAccent, cOnAccent, cChip, cOnChip, cWarnBg, cWarnText, cTrack;

    private LinearLayout shell, header, pagesBox;
    private ScrollView scroll;
    private final LinearLayout[] pages = new LinearLayout[TABS.length];
    private final TextView[] tabViews = new TextView[TABS.length];
    private LinearLayout page;                       // the page rows are being added to
    private LumenPreview preview;
    private SeekBar angleBar;
    private TextView diag, diagSummary, diagToggle;
    private ScrollView diagScroll;
    private boolean diagOpen;

    /** Rows that only make sense in some state: dimmed and switched off otherwise. */
    private final ArrayList<View> depViews = new ArrayList<>();
    private final ArrayList<BooleanSupplier> depTests = new ArrayList<>();
    /** Notices shown only in some state. */
    private final ArrayList<View> showViews = new ArrayList<>();
    private final ArrayList<BooleanSupplier> showTests = new ArrayList<>();

    private final Handler main = new Handler(Looper.getMainLooper());
    /** Slider values waiting to be written (while dragging we write a few times a second). */
    private final LinkedHashMap<String, Integer> pending = new LinkedHashMap<>();
    private boolean flushPosted;
    private final Runnable flush = this::flushPending;

    private final Runnable connection = () -> runOnUiThread(this::rebuild);
    // Kept in a field: SharedPreferences only holds listeners weakly.
    private final Runnable showDiag = this::showDiagnostics;
    private final SharedPreferences.OnSharedPreferenceChangeListener statusChanged = (p, k) -> {
        main.removeCallbacks(showDiag);
        main.postDelayed(showDiag, 300);
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        dp = getResources().getDisplayMetrics().density;
        dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        if (b != null) tab = Math.max(0, Math.min(TABS.length - 1, b.getInt(STATE_TAB, 0)));
        palette();
        App.onConnectionChange(connection);
        getSharedPreferences(StatusReceiver.FILE, MODE_PRIVATE).registerOnSharedPreferenceChangeListener(statusChanged);
        rebuild();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt(STATE_TAB, tab);
    }

    @Override
    protected void onDestroy() {
        App.removeListener(connection);
        getSharedPreferences(StatusReceiver.FILE, MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(statusChanged);
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override
    protected void onPause() {
        flushPending();
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        showDiagnostics();
    }

    /** (Re)draw the screen; the controls only reach System UI once LSPosed's service is connected. */
    private void rebuild() {
        flushPending();
        SharedPreferences remote = App.prefs();
        moduleActive = remote != null;
        // Until LSPosed connects, show the defaults from a local file (nothing reaches System UI).
        prefs = remote != null ? remote : getSharedPreferences("offline", MODE_PRIVATE);
        int keepScroll = scroll != null ? scroll.getScrollY() : 0;
        build();
        if (keepScroll > 0) scroll.post(() -> scroll.scrollTo(0, keepScroll));
    }

    // ------------------------------------------------------------------------------- colours

    private void palette() {
        if (dark) {
            cBg = sys(android.R.color.system_neutral1_900);
            cCard = sys(android.R.color.system_neutral1_800);
            cInset = sys(android.R.color.system_neutral2_700);
            cText = sys(android.R.color.system_neutral1_50);
            cMuted = sys(android.R.color.system_neutral2_300);
            cAccent = sys(android.R.color.system_accent1_200);
            cOnAccent = sys(android.R.color.system_accent1_800);
            cChip = sys(android.R.color.system_accent1_700);
            cOnChip = sys(android.R.color.system_accent1_100);
            cTrack = sys(android.R.color.system_neutral2_600);
            cWarnBg = 0xFF4A1F1B;
            cWarnText = 0xFFFFB4AB;
        } else {
            cBg = sys(android.R.color.system_neutral1_50);
            cCard = sys(android.R.color.system_neutral1_0);
            cInset = sys(android.R.color.system_neutral2_100);
            cText = sys(android.R.color.system_neutral1_900);
            cMuted = sys(android.R.color.system_neutral2_600);
            cAccent = sys(android.R.color.system_accent1_600);
            cOnAccent = sys(android.R.color.system_accent1_0);
            cChip = sys(android.R.color.system_accent1_100);
            cOnChip = sys(android.R.color.system_accent1_900);
            cTrack = sys(android.R.color.system_neutral2_200);
            cWarnBg = 0xFFFCE4E1;
            cWarnText = 0xFF93261D;
        }
    }

    private int sys(int id) {
        return getColor(id);
    }

    // ------------------------------------------------------------------------------- state

    private boolean b(String key, boolean def) {
        return prefs.getBoolean(key, def);
    }

    private int i(String key, int def) {
        Integer p = pending.get(key);
        return p != null ? p : prefs.getInt(key, def);
    }

    private boolean on() {
        return b(Prefs.MASTER, true);
    }

    private boolean glassOn() {
        return on() && i(Prefs.TIER, Prefs.TIER_DEF) >= 1 && b(Prefs.GLASS_ON, true);
    }

    private boolean gyroOn() {
        return glassOn() && b(Prefs.GLASS_TILT, false);
    }

    private boolean liveOn() {
        return glassOn() && b(Prefs.GLASS_LIVE, false);
    }

    private void putBool(String key, boolean v) {
        prefs.edit().putBoolean(key, v).apply();
        refresh();
    }

    private void putIntNow(String key, int v) {
        pending.remove(key);
        prefs.edit().putInt(key, v).apply();
        refresh();
    }

    /** While a slider moves: remember the value and write it at most every 120 ms. */
    private void putIntSoon(String key, int v) {
        pending.put(key, v);
        if (!flushPosted) {
            flushPosted = true;
            main.postDelayed(flush, 120);
        }
        syncPreview();
    }

    private void flushPending() {
        flushPosted = false;
        main.removeCallbacks(flush);
        if (pending.isEmpty() || prefs == null) return;
        SharedPreferences.Editor e = prefs.edit();
        for (Map.Entry<String, Integer> p : pending.entrySet()) e.putInt(p.getKey(), p.getValue());
        pending.clear();
        e.apply();
    }

    /** Something changed: dim / show what depends on it, redraw the preview. */
    private void refresh() {
        for (int n = 0; n < depViews.size(); n++) setEnabledDeep(depViews.get(n), depTests.get(n).getAsBoolean());
        for (int n = 0; n < showViews.size(); n++) {
            showViews.get(n).setVisibility(showTests.get(n).getAsBoolean() ? View.VISIBLE : View.GONE);
        }
        syncPreview();
    }

    private void syncPreview() {
        if (preview == null) return;
        int tier = i(Prefs.TIER, Prefs.TIER_DEF);
        preview.set(i(Prefs.STROKE_ANGLE, Prefs.STROKE_ANGLE_DEF),
                i(Prefs.STROKE_WIDTH, Prefs.STROKE_WIDTH_DEF) / 100f,
                i(Prefs.GLASS_CLARITY, Prefs.GLASS_CLARITY_DEF) / 100f,
                i(Prefs.GLASS_3D, Prefs.GLASS_3D_DEF) / 100f,
                i(Prefs.CC_STRENGTH, Prefs.CC_STRENGTH_DEF) / 100f,
                glassOn(), tier >= 1, on());
    }

    private static void setEnabledDeep(View v, boolean enabled) {
        v.setAlpha(enabled ? 1f : 0.38f);
        setEnabledTree(v, enabled);
    }

    private static void setEnabledTree(View v, boolean enabled) {
        v.setEnabled(enabled);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int n = 0; n < g.getChildCount(); n++) setEnabledTree(g.getChildAt(n), enabled);
        }
    }

    private View when(View v, BooleanSupplier test) {
        depViews.add(v);
        depTests.add(test);
        return v;
    }

    private View shownWhen(View v, BooleanSupplier test) {
        showViews.add(v);
        showTests.add(test);
        return v;
    }

    // ------------------------------------------------------------------------------- layout

    private void build() {
        depViews.clear();
        depTests.clear();
        showViews.clear();
        showTests.clear();
        preview = null;
        angleBar = null;

        shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.VERTICAL);
        shell.setBackgroundColor(cBg);

        // ---- header: name, connection, tabs. Stays put while the page scrolls.
        header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text("HyperLumen", 28, true);
        title.setLetterSpacing(-0.01f);
        top.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        top.addView(statusChip());
        header.addView(top);
        header.addView(tabBar(), topMargin(14));
        shell.addView(header, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        pagesBox = new LinearLayout(this);
        pagesBox.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(pagesBox, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        shell.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        if (!moduleActive) {
            pagesBox.addView(notice("Not connected to LSPosed",
                    "Enable HyperLumen in LSPosed with System UI, System UI plugin and System launcher ticked, "
                            + "then open this app again. Until then nothing you change here is applied.", true), topMargin(4));
        }
        for (int n = 0; n < TABS.length; n++) {
            pages[n] = new LinearLayout(this);
            pages[n].setOrientation(LinearLayout.VERTICAL);
            pagesBox.addView(pages[n]);
        }
        page = pages[0];
        lookPage();
        page = pages[1];
        glassPage();
        page = pages[2];
        placesPage();
        page = pages[3];
        systemPage();

        setContentView(shell);
        edgeToEdge();
        selectTab(tab, false);
        refresh();
    }

    /** Draw behind the status and navigation bars, and keep the content clear of them. */
    private void edgeToEdge() {
        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        getWindow().getDecorView().setBackgroundColor(cBg);
        WindowInsetsController wic = getWindow().getInsetsController();
        if (wic != null) {
            int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            wic.setSystemBarsAppearance(dark ? 0 : light, light);
        }
        shell.setOnApplyWindowInsetsListener((v, in) -> {
            Insets bars = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            Insets ime = in.getInsets(WindowInsets.Type.ime());
            boolean typing = ime.bottom > bars.bottom;
            header.setPadding(px(20) + bars.left, bars.top + px(14), px(20) + bars.right, px(10));
            pagesBox.setPadding(px(16) + bars.left, px(2), px(16) + bars.right, (typing ? 0 : bars.bottom) + px(28));
            // Keyboard open: shrink the scrolling area so the field being typed in stays visible.
            shell.setPadding(0, 0, 0, typing ? ime.bottom : 0);
            return WindowInsets.CONSUMED;
        });
        shell.requestApplyInsets();
    }

    private View statusChip() {
        LinearLayout chip = new LinearLayout(this);
        chip.setOrientation(LinearLayout.HORIZONTAL);
        chip.setGravity(Gravity.CENTER_VERTICAL);
        chip.setPadding(px(10), px(6), px(12), px(6));
        chip.setBackground(round(moduleActive ? cChip : cWarnBg, 100));
        View dot = new View(this);
        dot.setBackground(round(moduleActive ? cOnChip : cWarnText, 100));
        chip.addView(dot, new LinearLayout.LayoutParams(px(8), px(8)));
        TextView t = text(moduleActive ? "Live" : "Not connected", 13, true);
        t.setTextColor(moduleActive ? cOnChip : cWarnText);
        t.setPadding(px(7), 0, 0, 0);
        chip.addView(t);
        chip.setContentDescription(moduleActive ? "Connected to " + App.framework() + ", changes apply live"
                : "Not connected to LSPosed");
        return chip;
    }

    private View tabBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setPadding(px(4), px(4), px(4), px(4));
        bar.setBackground(round(cCard, 18));
        for (int n = 0; n < TABS.length; n++) {
            final int index = n;
            TextView t = text(TABS[n], 14, true);
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, px(10), 0, px(10));
            t.setOnClickListener(v -> selectTab(index, true));
            tabViews[n] = t;
            bar.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        return bar;
    }

    private void selectTab(int index, boolean byUser) {
        tab = index;
        for (int n = 0; n < TABS.length; n++) {
            boolean sel = n == index;
            pages[n].setVisibility(sel ? View.VISIBLE : View.GONE);
            tabViews[n].setBackground(sel ? round(cChip, 14) : ripple(Color.TRANSPARENT, 14));
            tabViews[n].setTextColor(sel ? cOnChip : cMuted);
            tabViews[n].setSelected(sel);
        }
        if (byUser) {
            scroll.scrollTo(0, 0);
            // The one bit of motion: the new page settles in, so the switch reads as a change of place.
            pages[index].setAlpha(0f);
            pages[index].setTranslationY(px(8));
            pages[index].animate().alpha(1f).translationY(0f).setDuration(160).start();
        }
        if (index == 3) showDiagnostics();
    }

    // ------------------------------------------------------------------------------- pages

    private void lookPage() {
        preview = new LumenPreview(this);
        preview.setColors(sys(android.R.color.system_accent1_700), sys(android.R.color.system_neutral1_900),
                sys(android.R.color.system_accent1_300), sys(android.R.color.system_accent3_300));
        preview.setOnLight((angle, done) -> {
            if (angleBar != null) angleBar.setProgress(angle);
            if (done) putIntNow(Prefs.STROKE_ANGLE, angle);
            else putIntSoon(Prefs.STROKE_ANGLE, angle);
        });
        page.addView(preview, topMargin(6));

        LinearLayout c = card(null);
        c.addView(toggle("HyperLumen", "Everything off returns System UI and the launcher to stock, without a restart.",
                Prefs.MASTER, true));

        c = card("Quality");
        c.addView(when(tierPicker(), this::on));

        c = card("One-tap look");
        c.addView(note("Sets every look setting to match iOS 27's default Liquid Glass: clear buttons, frosted cards, lens edges and the frosted panel background. Gyro, live glass and updates are left as they are, and you can still adjust any slider afterwards."));
        LinearLayout pr = buttonRow();
        pr.addView(button("Apply the iOS look", true, v -> new AlertDialog.Builder(this)
                .setTitle("Apply the iOS look?")
                .setMessage("Quality, edge, glass and places settings are replaced by the preset. Your gyro, live glass and update settings are kept.")
                .setPositiveButton("Apply", (d, w) -> applyIosPreset())
                .setNegativeButton("Cancel", null)
                .show()), weight());
        c.addView(pr);

        c = card("Lit edge");
        c.addView(when(slider("Edge width", null, Prefs.STROKE_WIDTH, Prefs.STROKE_WIDTH_DEF, 40, 250, "%"), this::on));
        View angle = slider("Light direction", "Where the light comes from. 135° is the top-left corner. You can also drag on the preview.",
                Prefs.STROKE_ANGLE, Prefs.STROKE_ANGLE_DEF, 0, 359, "°");
        angleBar = (SeekBar) angle.getTag();
        c.addView(when(angle, this::on));
    }

    private void glassPage() {
        page.addView(shownWhen(notice("Liquid glass is off on Efficient",
                "Pick Balanced or Premium under Look, Quality to use the settings on this page.", false),
                () -> on() && i(Prefs.TIER, Prefs.TIER_DEF) < 1), topMargin(6));

        LinearLayout c = card(null);
        c.addView(when(toggle("Liquid glass", "See-through glass with lens edges. One small picture of what's behind is taken as a panel opens; nothing runs while it's closed.",
                Prefs.GLASS_ON, true), () -> on() && i(Prefs.TIER, Prefs.TIER_DEF) >= 1));

        c = card("Material");
        c.addView(when(slider("Clarity", "For buttons, the dock and folders. 0 is frosted like HyperOS, 100 is almost clear. Also fades HyperOS's own tile backgrounds so the glass shows through.",
                Prefs.GLASS_CLARITY, Prefs.GLASS_CLARITY_DEF, 0, 100, ""), this::glassOn));
        c.addView(when(toggle("Frost the whole background", "Behind the open shade and control center the screen becomes frosted glass instead of HyperOS's dark dim, like iOS. Reuses the picture the glass already takes.",
                Prefs.PANEL_FROST, true), this::glassOn));
        c.addView(when(slider("Frost behind text", "How blurred the glass is where words sit on it: notifications and the control center's cards. Buttons, the dock and folders stay as clear as Clarity says.",
                Prefs.GLASS_FROST, Prefs.GLASS_FROST_DEF, 0, 100, ""), this::glassOn));
        c.addView(when(slider("Lens edges", "How strongly the edges bend what's behind them. 0 is flat glass, 100 a thick lens.",
                Prefs.GLASS_LENS, Prefs.GLASS_LENS_DEF, 0, 100, ""), this::glassOn));
        c.addView(when(slider("3D bevel", "Bright on the lit side, shaded on the other, so the glass looks thick. Works without the gyro.",
                Prefs.GLASS_3D, Prefs.GLASS_3D_DEF, 0, 100, ""), this::glassOn));
        c.addView(when(slider("Picture size", "Size of the picture behind the glass, as a share of the screen. Lower is cheaper; higher is sharper at high clarity.",
                Prefs.GLASS_RES, Prefs.GLASS_RES_DEF, 10, 50, "%"), this::glassOn));

        c = card("Movement");
        c.addView(when(toggle("Gyro 3D glass", "The light and bevel turn as you move the phone and a reflection glides across. The sensor runs only while glass is on screen. On the launcher this needs Premium.",
                Prefs.GLASS_TILT, false), this::glassOn));
        c.addView(when(slider("Gyro sensitivity", "How little tilt gives the full effect. 100 reacts to tiny movements with no lag.",
                Prefs.GYRO_SENS, Prefs.GYRO_SENS_DEF, 0, 100, ""), this::gyroOn));
        c.addView(when(toggle("Follow gravity", "Light always comes from the real sky and never settles back. Off: it reacts to movement and settles when you hold still.",
                Prefs.GYRO_GRAVITY, false), this::gyroOn));
        c.addView(when(toggle("Parallax", "What's behind shifts under the glass as you tilt, so the glass seems to float above it.",
                Prefs.PARALLAX_ON, true), this::gyroOn));
        BooleanSupplier parallax = () -> gyroOn() && b(Prefs.PARALLAX_ON, true);
        c.addView(when(slider("Parallax amount", null, Prefs.GLASS_PARALLAX, Prefs.GLASS_PARALLAX_DEF, 0, 100, ""), parallax));
        c.addView(when(slider("Parallax smoothness", "0 follows your hand instantly, 100 floats behind it slowly.",
                Prefs.PARALLAX_SMOOTH, Prefs.PARALLAX_SMOOTH_DEF, 0, 100, ""), parallax));
        c.addView(when(toggle("Flip parallax direction", "Off: the scene moves against the tilt, like looking through glass. On: it moves with the tilt.",
                Prefs.PARALLAX_FLIP, false), parallax));

        c = card("Live glass");
        c.addView(when(toggle("Keep the background moving", "Videos and apps keep moving behind control center and the shade. Uses more battery while a panel is open. Protected video (Netflix and similar) shows black.",
                Prefs.GLASS_LIVE, false), this::glassOn));
        c.addView(when(toggle("Match the display's refresh rate", "Follows the screen's current rate, also when HyperOS changes it. Overrides the slider below.",
                Prefs.GLASS_LIVE_MATCH, false), this::liveOn));
        int maxHz = displayMaxHz();
        c.addView(when(slider("Pictures per second", "Up to your display's " + maxHz + " Hz. The phone may not reach high values; with Detailed diagnostics on (System tab), Diagnostics shows the rate it gets.",
                Prefs.GLASS_LIVE_FPS, Prefs.GLASS_LIVE_FPS_DEF, 1, maxHz, "/s"), () -> liveOn() && !b(Prefs.GLASS_LIVE_MATCH, false)));
    }

    private void placesPage() {
        LinearLayout c = card("Notifications");
        c.addView(when(toggle("Notification cards", "Shade, heads-up and lock screen.", Prefs.NOTIF_ON, true), this::on));
        BooleanSupplier notif = () -> on() && b(Prefs.NOTIF_ON, true);
        c.addView(when(slider("Strength", null, Prefs.NOTIF_STRENGTH, Prefs.NOTIF_STRENGTH_DEF, 0, 100, ""), notif));
        c.addView(when(note("Several notifications from one app"), notif));
        c.addView(when(choice(Prefs.NOTIF_GROUP, Prefs.NOTIF_GROUP_DEF, new String[]{"Separate cards", "One card"}, new String[]{
                "Like iOS: closed, the group is a stack with two card edges peeking out under it; opened, each notification is its own glass card. Needs liquid glass; without it groups stay one card.",
                "The group is one glass card with its notifications inside it."}), notif));
        c.addView(when(toggle("Line between them", "A soft line between the notifications inside the one card.",
                Prefs.NOTIF_SEPARATOR, true), () -> on() && b(Prefs.NOTIF_ON, true) && i(Prefs.NOTIF_GROUP, Prefs.NOTIF_GROUP_DEF) == 1));
        c.addView(when(toggle("Glass clear button", "The round clear-all button under the notifications becomes glass. Uses the strength above.",
                Prefs.NOTIF_CLEAR, true), this::on));

        c = card("Lock screen");
        c.addView(when(note("Where notifications sit"), this::on));
        c.addView(when(choice(Prefs.LOCK_LAYOUT, Prefs.LOCK_LAYOUT_DEF, new String[]{"HyperOS", "List", "Stack"}, new String[]{
                "Under the clock, as HyperOS places them.",
                "Like iOS's list: the same notifications, resting on the bottom of the screen within reach of your thumb.",
                "Like iOS's stack: only the newest card shows, with the edges of the others under it. Tap it to open the list; tap beside the list, or lock the phone, to close it. Needs liquid glass and separate cards; without them it is a list."}),
                this::on));
        c.addView(when(slider("Room at the bottom", "How much of the screen stays free under the notifications, for the torch, camera and fingerprint.",
                Prefs.LOCK_BOTTOM, Prefs.LOCK_BOTTOM_DEF, 8, 35, "%"), () -> on() && i(Prefs.LOCK_LAYOUT, Prefs.LOCK_LAYOUT_DEF) != 0));
        c.addView(when(toggle("Glass corner buttons", "Round glass behind the torch and camera buttons, like iOS.",
                Prefs.LOCK_BUTTONS, true), this::on));

        c = card("Power menu");
        c.addView(when(toggle("Glass sliders", "The power menu's sliders become liquid glass. Uses the control center's strength.",
                Prefs.POWER_ON, true), this::on));

        c = card("Control center");
        c.addView(when(toggle("Tiles, cards and sliders", "Every glass piece gets the lit edge, not just some.", Prefs.CC_ON, true), this::on));
        c.addView(when(slider("Strength", "Also used for the island and the preview.", Prefs.CC_STRENGTH, Prefs.CC_STRENGTH_DEF, 0, 100, ""),
                () -> on() && (b(Prefs.CC_ON, true) || b(Prefs.ISLAND_ON, true))));

        c = card("Island");
        c.addView(when(toggle("Lit edge on the island", "A thin light edge and a soft sheen around the island and the cards it opens into. Nothing covers its content.",
                Prefs.ISLAND_ON, true), this::on));

        c = card("Launcher");
        c.addView(when(toggle("Folders", "Glass on folder icons and on a folder's panel when it is opened.", Prefs.FOLDER_ON, true), this::on));
        c.addView(when(toggle("Glass dock", "A floating glass bar behind the dock's icons, like iOS. HyperOS draws none of its own.",
                Prefs.DOCK_ON, true), this::on));
        c.addView(when(toggle("Recents clear button", "The round button under the recent apps becomes glass.",
                Prefs.RECENTS_ON, true), this::on));
        c.addView(when(slider("Strength", null, Prefs.HOME_STRENGTH, Prefs.HOME_STRENGTH_DEF, 0, 100, ""),
                () -> on() && (b(Prefs.FOLDER_ON, true) || b(Prefs.DOCK_ON, true) || b(Prefs.RECENTS_ON, true))));

        c = card("Not in iOS");
        c.addView(when(note("HyperOS shows these, iOS doesn't. Each switch only hides its piece; switch it off and the piece is back. The one-tap iOS look leaves them alone."), this::on));
        c.addView(when(toggle("Hide the clear button in recents", "iOS's app switcher has none: apps are swiped away one by one.",
                Prefs.HIDE_RECENTS_CLEAR, false), this::on));
        c.addView(when(toggle("Hide the expand arrows on notifications", "The round arrow on every card. Tapping where it was, or swiping down on the card, still expands it.",
                Prefs.HIDE_EXPAND, false), this::on));
        c.addView(when(toggle("Hide the carrier name in the shade", "The carrier beside the date when you pull the shade down. It stays in the status bar and on the lock screen.",
                Prefs.HIDE_CARRIER, false), this::on));

        c = card("App open and close");
        c.addView(when(toggle("Tune the motion", "Retunes HyperOS's own animation, so it costs nothing extra to draw.", Prefs.MOTION_ON, true), this::on));
        BooleanSupplier motion = () -> on() && b(Prefs.MOTION_ON, true);
        c.addView(when(slider("Speed", "100 is HyperOS's own speed.", Prefs.MOTION_SPEED, Prefs.MOTION_SPEED_DEF, 60, 180, "%"), motion));
        c.addView(when(slider("Bounce", "0 keeps HyperOS's own landing.", Prefs.MOTION_BOUNCE, Prefs.MOTION_BOUNCE_DEF, 0, 60, ""), motion));
    }

    private void systemPage() {
        // HyperLumen's code is loaded into each app when that app starts, so after an update a
        // part keeps running the old code until it is restarted. One button restarts every
        // ticked one together, so none is forgotten (a forgotten launcher means folder glass
        // and dock changes only appear "after a reboot").
        LinearLayout c = card("Restart");
        c.addView(note("Sliders apply live, but a new build only loads when the app it hooks restarts. Restart all ticked apps after an update, or when something looks stuck. Needs root."));
        final SharedPreferences ui = getSharedPreferences("ui", MODE_PRIVATE);
        c.addView(toggleRaw("System UI", "Notifications, control center, lock screen, island.",
                ui.getBoolean("restart_sysui", true), on -> ui.edit().putBoolean("restart_sysui", on).apply()));
        c.addView(toggleRaw("Launcher", "Folders, dock, app open and close.",
                ui.getBoolean("restart_home", true), on -> ui.edit().putBoolean("restart_home", on).apply()));
        LinearLayout row = buttonRow();
        row.addView(button("Restart ticked apps", true, v -> {
            boolean sys = ui.getBoolean("restart_sysui", true);
            boolean home = ui.getBoolean("restart_home", true);
            if (!sys && !home) {
                toast("Nothing ticked");
                return;
            }
            StringBuilder cmd = new StringBuilder();
            if (sys) cmd.append("killall com.android.systemui || pkill -f com.android.systemui");
            if (home) {
                if (cmd.length() > 0) cmd.append("; ");
                cmd.append("am force-stop com.miui.home");
            }
            root(cmd.toString());
        }), weight());
        c.addView(row);

        updatesCard();

        c = card("Diagnostics");
        c.addView(note("What System UI and the launcher found on this ROM. If a feature does nothing, save this and send it along."));
        c.addView(toggle("Detailed diagnostics", "Extra measurements and a saved copy of the picture behind the glass, for troubleshooting. Uses battery: turn it off when you're done.",
                Prefs.DEBUG, false));
        c.addView(toggle("Test mode: clear windows", "Glass becomes a plain window onto what's behind (no blur, lens or colour), to check that it lines up.",
                Prefs.GLASS_TEST, false));
        // The report itself: one summary line that opens and closes it. Opened, it is a box
        // of its own that scrolls inside the page, so a long report doesn't turn the page into
        // an endless scroll with the buttons somewhere far below.
        diagOpen = ui.getBoolean("diag_open", false);
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(px(14), px(12), px(14), px(12));
        head.setBackground(ripple(cInset, 14));
        diagSummary = text("", 13, false);
        diagSummary.setTextColor(cMuted);
        head.addView(diagSummary, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        diagToggle = text("", 13, true);
        diagToggle.setTextColor(cAccent);
        diagToggle.setPadding(px(12), 0, 0, 0);
        head.addView(diagToggle);
        head.setOnClickListener(v -> {
            diagOpen = !diagOpen;
            ui.edit().putBoolean("diag_open", diagOpen).apply();
            showDiagnostics();
        });
        c.addView(head, topMargin(8));

        diag = text("", 12, false);
        diag.setTypeface(Typeface.MONOSPACE);
        diag.setTextIsSelectable(true);
        diag.setLineSpacing(px(2), 1f);
        diag.setPadding(px(12), px(12), px(12), px(12));
        diagScroll = new CappedScrollView(this, px(340));
        diagScroll.setNestedScrollingEnabled(true);       // scrolls itself first, then the page
        diagScroll.setScrollbarFadingEnabled(false);      // the bar shows there is more
        diagScroll.setBackground(round(cInset, 14));
        diagScroll.setClipToOutline(true);
        diagScroll.addView(diag, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        c.addView(diagScroll, topMargin(8));
        row = buttonRow();
        row.addView(button("Copy", false, v -> {
            ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE))
                    .setPrimaryClip(ClipData.newPlainText("HyperLumen diagnostics", diagnostics()));
            toast("Copied");
        }), weight());
        row.addView(gap());
        row.addView(button("Save to Download", true, v -> saveDiagnostics()), weight());
        c.addView(row);

        c = card("Reset");
        c.addView(note("Puts every setting back to how HyperLumen ships. To reset a single slider, press and hold it."));
        row = buttonRow();
        row.addView(button("Reset all settings", false, v -> new AlertDialog.Builder(this)
                .setTitle("Reset all settings?")
                .setMessage("Every HyperLumen setting goes back to its default. The update token and channel are kept.")
                .setPositiveButton("Reset", (d, w) -> {
                    pending.clear();
                    prefs.edit().clear().apply();
                    rebuild();
                    toast("Settings reset");
                })
                .setNegativeButton("Cancel", null)
                .show()), weight());
        c.addView(row);

        TextView foot = text("HyperLumen " + Updater.installedName(this) + " (build " + Updater.installedCode(this) + ")\n"
                + (moduleActive ? App.framework() : "LSPosed not connected"), 12, false);
        foot.setTextColor(cMuted);
        foot.setGravity(Gravity.CENTER_HORIZONTAL);
        foot.setPadding(0, px(22), 0, 0);
        page.addView(foot);
    }

    /**
     * The iOS 27 default look, as one tap. Only look settings: what the gyro, live glass and the
     * updater are set to stays untouched, because those are cost/behaviour choices, not looks.
     */
    private void applyIosPreset() {
        pending.clear();
        prefs.edit()
                .putBoolean(Prefs.MASTER, true)
                .putInt(Prefs.TIER, 2)                       // Premium: this phone can afford it
                .putInt(Prefs.STROKE_WIDTH, 100)
                .putInt(Prefs.STROKE_ANGLE, 90)              // light from the top, like iOS
                .putBoolean(Prefs.GLASS_ON, true)
                .putInt(Prefs.GLASS_CLARITY, 75)             // clear buttons
                .putInt(Prefs.GLASS_FROST, 80)               // strongly frosted cards
                .putInt(Prefs.GLASS_LENS, 55)
                .putInt(Prefs.GLASS_3D, 45)
                .putBoolean(Prefs.PANEL_FROST, true)
                .putBoolean(Prefs.NOTIF_ON, true)
                .putInt(Prefs.NOTIF_GROUP, 0)                // stacks and separate cards
                .putInt(Prefs.NOTIF_STRENGTH, 70)
                .putBoolean(Prefs.CC_ON, true)
                .putInt(Prefs.CC_STRENGTH, 75)
                .putBoolean(Prefs.ISLAND_ON, true)
                .putBoolean(Prefs.FOLDER_ON, true)
                .putBoolean(Prefs.DOCK_ON, true)
                .putInt(Prefs.HOME_STRENGTH, 75)
                .putInt(Prefs.LOCK_LAYOUT, 2)                // the lock screen's stack at the bottom
                .putInt(Prefs.LOCK_BOTTOM, Prefs.LOCK_BOTTOM_DEF)
                .putBoolean(Prefs.LOCK_BUTTONS, true)
                .putBoolean(Prefs.POWER_ON, true)
                .putBoolean(Prefs.RECENTS_ON, true)
                .putBoolean(Prefs.NOTIF_CLEAR, true)
                .apply();
        rebuild();
        toast("iOS look applied");
    }

    // ------------------------------------------------------------------------------- controls

    /** Three-way quality choice with the chosen tier's description underneath. */
    private View tierPicker() {
        return choice(Prefs.TIER, Prefs.TIER_DEF, new String[]{"Efficient", "Balanced", "Premium"}, new String[]{
                "Only HyperOS's own edge, or a simple line where it has none. Lowest power. No liquid glass.",
                "Adds liquid glass, a GPU-shaded rim light and a soft sheen. Recommended.",
                "Stronger colour split in the glass, a brighter glow under your finger, and tilt light on the launcher."});
    }

    /** Pick one of a few named options (stored as its index), with the chosen one's description underneath. */
    private View choice(final String key, final int def, final String[] names, final String[] about) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setPadding(px(4), px(4), px(4), px(4));
        bar.setBackground(round(cInset, 16));
        final TextView desc = text("", 13, false);
        desc.setTextColor(cMuted);
        desc.setPadding(px(2), px(10), px(2), px(4));
        final TextView[] opts = new TextView[names.length];
        final Runnable show = () -> {
            int cur = Math.max(0, Math.min(names.length - 1, i(key, def)));
            for (int n = 0; n < opts.length; n++) {
                boolean sel = n == cur;
                opts[n].setBackground(sel ? round(cAccent, 12) : ripple(Color.TRANSPARENT, 12));
                opts[n].setTextColor(sel ? cOnAccent : cText);
                opts[n].setSelected(sel);
            }
            desc.setText(about[cur]);
        };
        for (int n = 0; n < names.length; n++) {
            final int index = n;
            TextView t = text(names[n], 14, true);
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, px(11), 0, px(11));
            t.setOnClickListener(v -> {
                putIntNow(key, index);
                show.run();
            });
            opts[n] = t;
            bar.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        show.run();
        box.addView(bar);
        box.addView(desc);
        box.setPadding(0, px(6), 0, px(2));
        return box;
    }

    /** A row with a title, an optional explanation and an on/off switch. The whole row is the target. */
    private View toggle(String title, String desc, final String key, boolean def) {
        return toggleRaw(title, desc, b(key, def), on -> putBool(key, on));
    }

    /** The same row, with the state kept wherever the caller wants (e.g. this app's own file). */
    private View toggleRaw(String title, String desc, boolean initial, final java.util.function.Consumer<Boolean> onChange) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(px(52));
        row.setPadding(0, px(10), 0, px(10));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(text(title, 16, false));
        if (desc != null) {
            TextView d = text(desc, 13, false);
            d.setTextColor(cMuted);
            d.setPadding(0, px(3), 0, 0);
            texts.addView(d);
        }
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tl.rightMargin = px(14);
        row.addView(texts, tl);
        final ToggleView sw = new ToggleView(this, cAccent, cOnAccent, cTrack, dark ? 0xFFE6E6E6 : 0xFFFFFFFF);
        sw.set(initial, false);
        row.addView(sw, new LinearLayout.LayoutParams(px(50), px(30)));
        row.setFocusable(true);
        row.setStateDescription(sw.checked ? "On" : "Off");
        row.setOnClickListener(v -> {
            sw.set(!sw.checked, true);
            row.setStateDescription(sw.checked ? "On" : "Off");
            onChange.accept(sw.checked);
        });
        return row;
    }

    /**
     * A slider with its value on the right. Saved while it moves; press and hold to put it back
     * to its default. The SeekBar is kept as the row's tag.
     */
    private View slider(final String title, String desc, final String key, final int def, int min, int max, final String unit) {
        final LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, px(10), 0, px(8));
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(text(title, 16, false), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final TextView value = text("", 15, true);
        value.setTextColor(cAccent);
        value.setFontFeatureSettings("tnum");          // digits of equal width: the number doesn't wobble
        head.addView(value);
        box.addView(head);

        final SeekBar sb = new SeekBar(this);
        sb.setMax(max);
        sb.setMin(min);
        sb.setProgressTintList(ColorStateList.valueOf(cAccent));
        sb.setThumbTintList(ColorStateList.valueOf(cAccent));
        sb.setProgressBackgroundTintList(ColorStateList.valueOf(cTrack));
        int v = Math.max(min, Math.min(max, prefs.getInt(key, def)));
        sb.setProgress(v);
        value.setText(v + unit);
        sb.setContentDescription(title);
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int p, boolean user) {
                value.setText(p + unit);
                if (user) putIntSoon(key, p);
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
                putIntNow(key, s.getProgress());
            }
        });
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sl.topMargin = px(6);
        // The SeekBar pads its own ends for the thumb; pull it out so the track lines up with the text.
        sl.leftMargin = -px(8);
        sl.rightMargin = -px(8);
        box.addView(sb, sl);
        if (desc != null) {
            TextView d = text(desc, 13, false);
            d.setTextColor(cMuted);
            d.setPadding(0, px(4), 0, 0);
            box.addView(d);
        }
        box.setOnLongClickListener(x -> {
            sb.setProgress(def);
            putIntNow(key, def);
            toast(title + " back to " + def + unit);
            return true;
        });
        box.setTag(sb);
        return box;
    }

    /** A group of rows on one rounded surface, with an optional heading above it. */
    private LinearLayout card(String title) {
        if (title != null) {
            TextView h = text(title, 14, true);
            h.setTextColor(cAccent);
            h.setPadding(px(6), px(22), px(6), px(8));
            page.addView(h);
        }
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(px(18), px(8), px(18), px(10));
        c.setBackground(round(cCard, 24));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (title == null) lp.topMargin = px(14);
        page.addView(c, lp);
        return c;
    }

    /** A coloured message at the top of a page: what is wrong and what to do about it. */
    private View notice(String title, String body, boolean warn) {
        LinearLayout n = new LinearLayout(this);
        n.setOrientation(LinearLayout.VERTICAL);
        n.setPadding(px(18), px(14), px(18), px(14));
        n.setBackground(round(warn ? cWarnBg : cChip, 20));
        TextView t = text(title, 15, true);
        t.setTextColor(warn ? cWarnText : cOnChip);
        n.addView(t);
        TextView d = text(body, 13, false);
        d.setTextColor(warn ? cWarnText : cOnChip);
        d.setPadding(0, px(4), 0, 0);
        n.addView(d);
        return n;
    }

    private TextView note(String s) {
        TextView t = text(s, 13, false);
        t.setTextColor(cMuted);
        t.setPadding(0, px(8), 0, px(4));
        return t;
    }

    private TextView text(String s, int sp, boolean medium) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(cText);
        if (medium) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    /** filled = the main action of its row (accent colour); otherwise a quiet tonal button. */
    private TextView button(String s, boolean filled, View.OnClickListener l) {
        TextView bt = text(s, 14, true);
        bt.setGravity(Gravity.CENTER);
        bt.setMinHeight(px(46));
        bt.setPadding(px(14), px(10), px(14), px(10));
        bt.setTextColor(filled ? cOnAccent : cText);
        bt.setBackground(ripple(filled ? cAccent : cInset, 16));
        bt.setOnClickListener(l);
        bt.setFocusable(true);
        return bt;
    }

    private LinearLayout buttonRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, px(10), 0, px(4));
        return row;
    }

    private View gap() {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(px(10), 1));
        return v;
    }

    private LinearLayout.LayoutParams weight() {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    }

    private LinearLayout.LayoutParams topMargin(int dpTop) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = px(dpTop);
        return lp;
    }

    private GradientDrawable round(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(px(radiusDp));
        return g;
    }

    /** A rounded background that shows a ripple when pressed. */
    private Drawable ripple(int color, int radiusDp) {
        GradientDrawable mask = round(0xFFFFFFFF, radiusDp);
        int press = (cText & 0x00FFFFFF) | 0x24000000;
        return new RippleDrawable(ColorStateList.valueOf(press), round(color, radiusDp), mask);
    }

    private int px(float v) {
        return Math.round(v * dp);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    /** This display's highest refresh rate, for the live rate slider. */
    private int displayMaxHz() {
        float m = 60f;
        try {
            android.view.Display d = getDisplay();
            if (d != null) for (android.view.Display.Mode mode : d.getSupportedModes()) m = Math.max(m, mode.getRefreshRate());
        } catch (Throwable ignored) {
        }
        return Math.round(m);
    }

    /** Our own switch: the same look on every ROM (HyperOS restyles the system one). */
    private static final class ToggleView extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int onColor, onThumb, offColor, offThumb;
        boolean checked;
        private float pos;          // 0 = off, 1 = on (animated)
        private android.animation.ValueAnimator anim;

        ToggleView(android.content.Context c, int onColor, int onThumb, int offColor, int offThumb) {
            super(c);
            this.onColor = onColor;
            this.onThumb = onThumb;
            this.offColor = offColor;
            this.offThumb = offThumb;
        }

        void set(boolean on, boolean animate) {
            checked = on;
            if (anim != null) anim.cancel();
            if (!animate) {
                pos = on ? 1f : 0f;
                invalidate();
                return;
            }
            anim = android.animation.ValueAnimator.ofFloat(pos, on ? 1f : 0f);
            anim.setDuration(140);
            anim.addUpdateListener(va -> {
                pos = (Float) va.getAnimatedValue();
                invalidate();
            });
            anim.start();
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), r = h / 2f;
            p.setColor(blend(offColor, onColor, pos));
            c.drawRoundRect(0, 0, w, h, r, r, p);
            float tr = r - h * 0.14f;
            float cx = r + (w - 2 * r) * pos;
            p.setColor(blend(offThumb, onThumb, pos));
            c.drawCircle(cx, r, tr, p);
        }

        private static int blend(int a, int b, float t) {
            int ar = (a >> 16) & 255, ag = (a >> 8) & 255, ab = a & 255;
            int br = (b >> 16) & 255, bg = (b >> 8) & 255, bb = b & 255;
            return 0xFF000000 | (Math.round(ar + (br - ar) * t) << 16) | (Math.round(ag + (bg - ag) * t) << 8)
                    | Math.round(ab + (bb - ab) * t);
        }
    }

    // ------------------------------------------------------------------------------- updates

    private Updater.Build found;
    private TextView updStatus;
    private TextView updInstall;

    private void updatesCard() {
        LinearLayout up = card("Updates");
        up.addView(note("Gets the newest build from GitHub and installs it with root, then restarts System UI and the launcher. "
                + "The repo is private: paste a fine-grained token with read-only Contents access to " + Updater.REPO + "."));
        final EditText tok = new EditText(this);
        tok.setHint("GitHub token (github_pat_...)");
        tok.setSingleLine(true);
        tok.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        tok.setText(Updater.token(this));
        tok.setTextSize(14);
        tok.setTextColor(cText);
        tok.setHintTextColor(cMuted);
        tok.setPadding(px(14), px(12), px(14), px(12));
        tok.setBackground(round(cInset, 14));
        up.addView(tok, topMargin(8));

        // Channel: Canary (every push to main), Pre-release, Release
        final String[] about = {"Every push to main. Newest, may be broken.", "Test builds before a release.", "Stable releases."};
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setPadding(px(4), px(4), px(4), px(4));
        bar.setBackground(round(cInset, 16));
        final TextView chDesc = text("", 13, false);
        chDesc.setTextColor(cMuted);
        chDesc.setPadding(px(2), px(8), px(2), 0);
        final TextView[] opts = new TextView[Updater.CHANNELS.length];
        final Runnable show = () -> {
            String cur = Updater.channel(this);
            for (int n = 0; n < opts.length; n++) {
                boolean sel = Updater.CHANNELS[n].equals(cur);
                opts[n].setBackground(sel ? round(cChip, 12) : ripple(Color.TRANSPARENT, 12));
                opts[n].setTextColor(sel ? cOnChip : cText);
                opts[n].setSelected(sel);
                if (sel) chDesc.setText(about[Math.min(n, about.length - 1)]);
            }
        };
        for (int n = 0; n < opts.length; n++) {
            final int index = n;
            TextView t = text(Updater.CHANNEL_LABELS[n], 14, true);
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, px(10), 0, px(10));
            t.setOnClickListener(v -> {
                Updater.setChannel(this, Updater.CHANNELS[index]);
                found = null;
                setInstall("Install", false);
                updStatus.setText("");
                show.run();
            });
            opts[n] = t;
            bar.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        up.addView(bar, topMargin(12));
        up.addView(chDesc);

        updStatus = text("", 13, false);
        updStatus.setTextColor(cMuted);
        updStatus.setPadding(px(2), px(8), px(2), 0);
        up.addView(updStatus);
        LinearLayout row = buttonRow();
        row.addView(button("Check for update", false, v -> {
            Updater.setToken(this, tok.getText().toString());
            checkUpdate();
        }), weight());
        row.addView(gap());
        updInstall = button("Install", true, v -> installUpdate());
        row.addView(updInstall, weight());
        up.addView(row);
        show.run();
        setInstall("Install", false);
    }

    private void setInstall(String label, boolean enabled) {
        if (updInstall == null) return;
        updInstall.setText(label);
        updInstall.setEnabled(enabled);
        updInstall.setAlpha(enabled ? 1f : 0.38f);
    }

    private void checkUpdate() {
        updStatus.setText("Checking…");
        setInstall("Install", false);
        new Thread(() -> {
            String msg;
            Updater.Build b = null;
            boolean newer = false;
            try {
                b = Updater.latest(this);
                long have = Updater.installedCode(this);
                int at = java.util.Arrays.asList(Updater.CHANNELS).indexOf(Updater.channel(this));
                String where = Updater.CHANNEL_LABELS[Math.max(0, at)];
                if (b == null) msg = "No " + where + " build with an APK yet.";
                else {
                    newer = b.code > have;
                    String what = b.version + " (" + Math.round(b.size / 1024f / 1024f * 10) / 10f + " MB)";
                    msg = newer ? "New " + where + ": " + what
                            : b.code == have ? "Up to date: " + what + ". You can reinstall it."
                            : "Installed build is newer than " + where + ": " + what + ". Installing goes back to it.";
                }
            } catch (Exception e) {
                msg = "Couldn't check: " + e.getMessage();
            }
            final boolean nw = newer;
            final String m = msg;
            final Updater.Build fb = b;
            runOnUiThread(() -> {
                found = fb;
                updStatus.setText(m);
                setInstall(fb == null || nw ? "Install" : "Install anyway", fb != null);
            });
        }).start();
    }

    private void installUpdate() {
        final Updater.Build b = found;
        if (b == null) return;
        setInstall("Install", false);
        updStatus.setText("Downloading " + b.version + "…");
        new Thread(() -> {
            String msg;
            try {
                java.io.File apk = Updater.download(this, b);
                runOnUiThread(() -> updStatus.setText("Installing with root… the app closes and System UI restarts."));
                int code = Updater.install(apk);
                msg = code == 0 ? "Installing… (if nothing happens, grant root to HyperLumen)" : "Root was refused (grant it in KernelSU/Magisk)";
            } catch (Exception e) {
                msg = "Update failed: " + e.getMessage();
            }
            final String m = msg;
            runOnUiThread(() -> {
                updStatus.setText(m);
                setInstall("Install", found != null);
            });
        }).start();
    }

    // ------------------------------------------------------------------------------- actions

    private void root(String cmd) {
        new Thread(() -> {
            int code;
            try {
                code = Runtime.getRuntime().exec(new String[]{"su", "-c", cmd}).waitFor();
            } catch (Exception e) {
                code = -1;
            }
            final int c = code;
            runOnUiThread(() -> toast(c == 0 ? "Restarted" : "Needs root (grant it in KernelSU/Magisk)"));
        }).start();
    }

    /**
     * Closed, the report is its summary line plus any errors (those are what a report is usually
     * about); opened, all of it, in a box that scrolls inside the page.
     */
    private void showDiagnostics() {
        if (diag == null) return;
        String all = diagnostics();
        String[] lines = all.split("\n");
        int errors = 0;
        StringBuilder errs = new StringBuilder();
        for (String l : lines) {
            if (!l.contains(".err.")) continue;
            errors++;
            errs.append(l).append('\n');
        }
        long upd = getSharedPreferences(StatusReceiver.FILE, MODE_PRIVATE).getLong("_updated", 0);
        diagSummary.setText(lines.length + " lines, " + (errors == 0 ? "no errors" : errors == 1 ? "1 error" : errors + " errors")
                + (upd == 0 ? "" : ", last report " + DateFormat.getTimeInstance(DateFormat.SHORT).format(new Date(upd))));
        diagToggle.setText(diagOpen ? "Collapse" : "Expand");
        String body = diagOpen ? all : errs.toString().trim();
        // Only when it changed: setting the text again would jump a half-read report to its top.
        if (!body.contentEquals(diag.getText())) diag.setText(body);
        diagScroll.setVisibility(body.isEmpty() ? View.GONE : View.VISIBLE);
    }

    /** A scroll box as tall as its content up to a limit; beyond that it scrolls inside the page. */
    private static final class CappedScrollView extends ScrollView {
        private final int max;

        CappedScrollView(android.content.Context c, int max) {
            super(c);
            this.max = max;
        }

        @Override
        protected void onMeasure(int widthSpec, int heightSpec) {
            super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(max, MeasureSpec.AT_MOST));
        }
    }

    /** Writes the diagnostics to a text file in Download, so it can be attached instead of pasted. */
    private void saveDiagnostics() {
        final String body = diagnostics();
        final String name = "HyperLumen-diagnostics-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date()) + ".txt";
        new Thread(() -> {
            String msg;
            try {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                cv.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
                cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) throw new java.io.IOException("no file");
                try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                    if (out == null) throw new java.io.IOException("no file");
                    out.write(body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
                msg = "Saved to Download/" + name;
            } catch (Exception e) {
                msg = "Couldn't save: " + e.getMessage();
            }
            final String m = msg;
            runOnUiThread(() -> Toast.makeText(this, m, Toast.LENGTH_LONG).show());
        }).start();
    }

    private String diagnostics() {
        StringBuilder sb = new StringBuilder();
        sb.append("hyperlumen: ").append(Updater.installedName(this)).append(" (build ").append(Updater.installedCode(this)).append(")\n");
        sb.append("device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" (").append(Build.DEVICE).append(")\n");
        sb.append("android: ").append(Build.VERSION.RELEASE).append(" / sdk ").append(Build.VERSION.SDK_INT).append('\n');
        sb.append("rom: ").append(prop("ro.mi.os.version.incremental", Build.VERSION.INCREMENTAL)).append('\n');
        sb.append("advanced_visual_release: ").append(prop("persist.sys.advanced_visual_release", "?")).append('\n');
        sb.append("lsposed: ").append(App.framework()).append('\n');
        SharedPreferences st = getSharedPreferences(StatusReceiver.FILE, MODE_PRIVATE);
        long upd = st.getLong("_updated", 0);
        sb.append("last report: ").append(upd == 0 ? "none yet (restart System UI / launcher)"
                : DateFormat.getDateTimeInstance().format(new Date(upd))).append('\n');
        sb.append("settings: ").append(settingsLine()).append('\n');
        Map<String, ?> all = new TreeMap<>(st.getAll());
        // Errors first; then what each process found; then each process's timeline, one event
        // a line (it arrives cut into pieces: logN).
        StringBuilder errs = new StringBuilder(), rest = new StringBuilder();
        Map<String, StringBuilder> logs = new TreeMap<>();
        for (Map.Entry<String, ?> e : all.entrySet()) {
            String k = e.getKey(), v = String.valueOf(e.getValue());
            if (k.startsWith("_") || v.isEmpty()) continue;
            int dot = k.indexOf('.');
            if (dot > 0 && k.substring(dot + 1).matches("log\\d")) {
                StringBuilder log = logs.get(k.substring(0, dot));
                if (log == null) logs.put(k.substring(0, dot), log = new StringBuilder());
                log.append(v);
                continue;
            }
            (k.contains(".err.") ? errs : rest).append(k).append(" = ").append(v).append('\n');
        }
        sb.append(errs).append(rest);
        for (Map.Entry<String, StringBuilder> l : logs.entrySet()) {
            sb.append(l.getKey()).append(" timeline (newest last):\n");
            for (String line : l.getValue().toString().split(" \\| ")) {
                line = line.trim();
                if (!line.isEmpty()) sb.append("  ").append(line).append('\n');
            }
        }
        return sb.toString().trim();
    }

    /** The settings that differ from a fresh install, by their keys (never the update token). */
    private String settingsLine() {
        if (prefs == null) return "not connected";
        StringBuilder b = new StringBuilder();
        try {
            Map<String, ?> set = prefs.getAll();
            java.util.TreeSet<String> keys = new java.util.TreeSet<>();
            for (java.lang.reflect.Field f : Prefs.class.getFields()) {
                if (f.getType() != String.class || !java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                String n = f.getName();
                if (n.equals("PKG") || n.equals("FILE") || n.equals("ACTION_STATUS")) continue;
                keys.add((String) f.get(null));
            }
            for (String k : keys) {
                Object v = set.get(k);
                if (v != null) b.append(k).append('=').append(v).append(' ');
            }
        } catch (Throwable t) {
            b.append(t);
        }
        return b.length() > 0 ? b.toString().trim() : "all defaults";
    }

    private static String prop(String key, String def) {
        try {
            Object v = Class.forName("android.os.SystemProperties")
                    .getMethod("get", String.class, String.class).invoke(null, key, def);
            String s = (String) v;
            return s == null || s.isEmpty() ? def : s;
        } catch (Throwable t) {
            return def;
        }
    }
}
