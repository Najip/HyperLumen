package io.github.najip.hyperlumen.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.text.DateFormat;
import java.util.Date;
import java.util.Map;
import java.util.TreeMap;

import io.github.najip.hyperlumen.Prefs;

/**
 * The settings screen. Built in code (no layouts), so the whole UI is in this one file.
 * Every change is saved and pushed to SystemUI / the launcher right away.
 */
public final class SettingsActivity extends Activity {
    private SharedPreferences prefs;
    private boolean moduleActive;
    private boolean dark;
    private float dp;
    private LinearLayout root;
    private TextView diag;

    private final Runnable connection = () -> runOnUiThread(this::rebuild);

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        dp = getResources().getDisplayMetrics().density;
        dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        App.onConnectionChange(connection);
        rebuild();
    }

    @Override
    protected void onDestroy() {
        App.removeListener(connection);
        super.onDestroy();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (diag != null) diag.setText(diagnostics());
    }

    /** (Re)draw the screen; the controls only work once LSPosed's service is connected. */
    private void rebuild() {
        SharedPreferences remote = App.prefs();
        moduleActive = remote != null;
        // Until LSPosed connects, show the defaults from a local file (nothing reaches System UI).
        prefs = remote != null ? remote : getSharedPreferences("offline", MODE_PRIVATE);
        build();
    }

    // ------------------------------------------------------------------------------- layout

    private void build() {
        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = px(16);
        root.setPadding(pad, px(28), pad, px(32));
        sv.addView(root);
        setContentView(sv);
        getWindow().getDecorView().setBackgroundColor(dark ? 0xFF0B0F17 : 0xFFF3F5F9);

        TextView title = text("HyperLumen", 30, true);
        root.addView(title);
        TextView sub = text(moduleActive
                ? "Connected to " + App.framework() + " · changes apply live"
                : "Waiting for LSPosed: enable HyperLumen in LSPosed (scopes: System UI, System UI plugin, System launcher). Changes here won't apply until it connects.",
                14, false);
        sub.setTextColor(moduleActive ? muted() : 0xFFE5484D);
        sub.setPadding(0, px(4), 0, px(12));
        root.addView(sub);

        LinearLayout master = card("General");
        master.addView(toggle("Enable HyperLumen", null, Prefs.MASTER, true));
        master.addView(label("Quality", "How much extra GPU work is allowed. Liquid glass needs Balanced or Premium."));
        master.addView(tierPicker());

        LinearLayout glass = card("Liquid glass");
        glass.addView(toggle("Liquid glass", "See-through glass with lens edges, like Apple's. One small picture of what's behind is taken as a panel opens; nothing runs while it's closed. What's behind stays frozen while the panel is open (HyperOS can't leave its own panel out of a live picture).", Prefs.GLASS_ON, true));
        glass.addView(slider("Clarity", Prefs.GLASS_CLARITY, Prefs.GLASS_CLARITY_DEF, 0, 100, ""));
        glass.addView(label(null, "0 = frosted like HyperOS, 100 = almost clear. Also makes HyperOS's own tile backgrounds fainter so the glass shows through."));
        glass.addView(slider("Lens edges", Prefs.GLASS_LENS, Prefs.GLASS_LENS_DEF, 0, 100, ""));
        glass.addView(label(null, "How strongly the edges bend what's behind them. 0 = flat glass, 50 = subtle, 100 = thick lens like the KernelSU manager's liquid glass."));
        glass.addView(slider("3D bevel", Prefs.GLASS_3D, Prefs.GLASS_3D_DEF, 0, 100, ""));
        glass.addView(label(null, "Embossed edge: bright on the lit side, shaded on the other, so the glass looks thick. Works without the gyro. 0 = flat."));
        glass.addView(toggle("Gyro 3D glass", "The glass reacts to moving the phone: the light and bevel turn, a reflection glides and the scene shifts in depth. Settles back a few seconds after you hold still. The sensor runs only while glass is on screen (launcher: Premium only).", Prefs.GLASS_TILT, false));
        glass.addView(slider("Gyro sensitivity", Prefs.GYRO_SENS, Prefs.GYRO_SENS_DEF, 0, 100, ""));
        glass.addView(label(null, "How little tilt gives the full effect, and how directly it follows your hand. 100 = tiny movements, no lag."));
        glass.addView(toggle("Follow gravity", "Light always comes from the real sky and depth follows how you actually hold the phone, live, never settling back. Off: reacts to movement and settles when you hold still.", Prefs.GYRO_GRAVITY, false));
        glass.addView(toggle("Parallax", "What's behind shifts under the glass as you tilt, so the glass seems to float above it.", Prefs.PARALLAX_ON, true));
        glass.addView(slider("Parallax amount", Prefs.GLASS_PARALLAX, Prefs.GLASS_PARALLAX_DEF, 0, 100, ""));
        glass.addView(slider("Parallax smoothness", Prefs.PARALLAX_SMOOTH, Prefs.PARALLAX_SMOOTH_DEF, 0, 100, ""));
        glass.addView(label(null, "0 = follows your hand instantly, 100 = floats behind it slowly."));
        glass.addView(toggle("Flip parallax direction", "Off: the scene moves against the tilt (looking through glass). On: it moves with the tilt.", Prefs.PARALLAX_FLIP, false));


        glass.addView(toggle("Live glass", "Videos and apps keep moving behind control center and the shade: what's behind is re-captured while a panel is open (rate below). Uses more battery while open. Protected video (Netflix etc.) shows black.", Prefs.GLASS_LIVE, false));
        glass.addView(toggle("Match display refresh rate", "Live refresh follows the screen's current rate, also when HyperOS changes it (e.g. 60 to 120 Hz). Overrides the slider below.", Prefs.GLASS_LIVE_MATCH, false));
        int maxHz = displayMaxHz();
        glass.addView(slider("Live refresh rate", Prefs.GLASS_LIVE_FPS, Prefs.GLASS_LIVE_FPS_DEF, 1, maxHz, "/s"));
        glass.addView(label(null, "Pictures per second while a panel is open, up to your display's " + maxHz + " Hz. The phone may not reach high values: Diagnostics shows the rate it gets. Higher = smoother, more battery while open."));
        glass.addView(slider("Glass resolution", Prefs.GLASS_RES, Prefs.GLASS_RES_DEF, 10, 50, "%"));
        glass.addView(label(null, "Size of the picture behind the glass. Lower = cheaper (it's blurred anyway); higher = sharper at high Clarity."));
        glass.addView(toggle("Test mode: clear windows", "Troubleshooting only. Glass becomes a plain window onto what's behind (no blur, lens or colour), so you can check it lines up. Set Clarity to 100 for a sharper picture.", Prefs.GLASS_TEST, false));

        LinearLayout look = card("Highlight look");
        look.addView(slider("Edge width", Prefs.STROKE_WIDTH, Prefs.STROKE_WIDTH_DEF, 40, 250, "%"));
        look.addView(slider("Light direction", Prefs.STROKE_ANGLE, Prefs.STROKE_ANGLE_DEF, 0, 359, "°"));

        LinearLayout notif = card("Notifications & lock screen");
        notif.addView(toggle("Highlight on notification cards", "Shade, heads-up and lock screen", Prefs.NOTIF_ON, true));
        notif.addView(slider("Strength", Prefs.NOTIF_STRENGTH, Prefs.NOTIF_STRENGTH_DEF, 0, 100, ""));
        notif.addView(toggle("Separator in grouped notifications", "A soft line between notifications of the same app. Off = the group is one clean glass card", Prefs.NOTIF_SEPARATOR, true));

        LinearLayout cc = card("Control center");
        cc.addView(toggle("Highlight on all glass tiles", "Completes the HyperOS edge on tiles that don't have one", Prefs.CC_ON, true));
        cc.addView(slider("Strength", Prefs.CC_STRENGTH, Prefs.CC_STRENGTH_DEF, 0, 100, ""));

        LinearLayout island = card("Island");
        island.addView(toggle("Lit edge on island", "A thin light edge around the island and its expanded cards, nothing covers its content. HyperOS's own island glass is kept. Uses the control center strength.", Prefs.ISLAND_ON, false));

        LinearLayout home = card("Launcher");
        home.addView(toggle("Folder icons", null, Prefs.FOLDER_ON, true));
        home.addView(toggle("Dock background", "Only if the dock background is turned on in launcher settings (experimental)", Prefs.DOCK_ON, false));
        home.addView(slider("Strength", Prefs.HOME_STRENGTH, Prefs.HOME_STRENGTH_DEF, 0, 100, ""));
        home.addView(toggle("Tune app open/close motion", "Uses HyperOS's own animation, so it costs nothing extra", Prefs.MOTION_ON, true));
        home.addView(slider("Speed", Prefs.MOTION_SPEED, Prefs.MOTION_SPEED_DEF, 60, 180, "%"));
        home.addView(slider("Bounce", Prefs.MOTION_BOUNCE, Prefs.MOTION_BOUNCE_DEF, 0, 60, ""));

        LinearLayout act = card("Apply");
        act.addView(label(null, "Most changes apply live. After first enabling the module, or if something looks stuck, restart the part below (needs root)."));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(button("Restart System UI", v -> root("killall com.android.systemui || pkill -f com.android.systemui")), weight());
        row.addView(space(), new LinearLayout.LayoutParams(px(10), 1));
        row.addView(button("Restart launcher", v -> root("am force-stop com.miui.home")), weight());
        act.addView(row);

        updatesCard();

        LinearLayout dg = card("Diagnostics");
        dg.addView(label(null, "What System UI and the launcher found on this ROM. If a feature does nothing, copy this and send it to me."));
        diag = text(diagnostics(), 12, false);
        diag.setTypeface(Typeface.MONOSPACE);
        diag.setTextIsSelectable(true);
        diag.setPadding(0, px(8), 0, px(8));
        dg.addView(diag);
        LinearLayout row2 = new LinearLayout(this);
        row2.addView(button("Refresh", v -> diag.setText(diagnostics())), weight());
        row2.addView(space(), new LinearLayout.LayoutParams(px(10), 1));
        row2.addView(button("Copy", v -> {
            ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE))
                    .setPrimaryClip(ClipData.newPlainText("HyperLumen diagnostics", diagnostics()));
            Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show();
        }), weight());
        dg.addView(row2);
    }

    private View tierPicker() {
        RadioGroup g = new RadioGroup(this);
        String[][] items = {
                {"Efficient", "Only HyperOS's own edge (or a simple line where it has none). Lowest power."},
                {"Balanced", "Adds liquid glass, a GPU-shaded rim light and a soft sheen. Recommended."},
                {"Premium", "Sharper glass, stronger colour split, a glow that follows your finger, tilt light on the launcher."}};
        int cur = prefs.getInt(Prefs.TIER, Prefs.TIER_DEF);
        for (int i = 0; i < items.length; i++) {
            RadioButton rb = new RadioButton(this);
            rb.setId(View.generateViewId());
            rb.setText(items[i][0] + "\n" + items[i][1]);
            rb.setTextColor(fg());
            rb.setTextSize(14);
            rb.setPadding(px(6), px(8), 0, px(8));
            rb.setChecked(i == cur);
            final int tier = i;
            rb.setOnCheckedChangeListener((btn, on) -> {
                if (on) save(e -> e.putInt(Prefs.TIER, tier));
            });
            g.addView(rb);
        }
        return g;
    }

    private View toggle(String title, String desc, String key, boolean def) {
        Switch s = new Switch(this);
        s.setText(desc == null ? title : title + "\n" + desc);
        s.setTextColor(fg());
        s.setTextSize(15);
        s.setPadding(0, px(10), 0, px(10));
        s.setChecked(prefs.getBoolean(key, def));
        s.setOnCheckedChangeListener((b, on) -> save(e -> e.putBoolean(key, on)));
        return s;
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

    private View slider(String title, String key, int def, int min, int max, String unit) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, px(6), 0, px(6));
        final TextView t = text("", 15, false);
        SeekBar sb = new SeekBar(this);
        sb.setMin(min);
        sb.setMax(max);
        int v = prefs.getInt(key, def);
        sb.setProgress(v);
        t.setText(title + "  ·  " + v + unit);
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int p, boolean user) {
                t.setText(title + "  ·  " + p + unit);
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
                final int p = s.getProgress();
                save(e -> e.putInt(key, p));
            }
        });
        box.addView(t);
        box.addView(sb);
        return box;
    }

    private LinearLayout card(String title) {
        TextView h = text(title.toUpperCase(), 12, true);
        h.setTextColor(0xFF4C8DFF);
        h.setLetterSpacing(0.08f);
        h.setPadding(px(4), px(18), 0, px(8));
        root.addView(h);
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(px(16), px(8), px(16), px(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(px(22));
        bg.setColor(dark ? 0xFF161C28 : 0xFFFFFFFF);
        bg.setStroke(Math.max(1, px(1) / 2), dark ? 0x33FFFFFF : 0x14000000);
        c.setBackground(bg);
        root.addView(c, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return c;
    }

    private TextView label(String title, String desc) {
        TextView t = text(title == null ? desc : title + "\n" + desc, title == null ? 13 : 15, false);
        if (title == null) t.setTextColor(muted());
        t.setPadding(0, px(8), 0, px(4));
        return t;
    }

    private TextView text(String s, int sp, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(fg());
        if (bold) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        return t;
    }

    private Button button(String s, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        return b;
    }

    private View space() {
        return new View(this);
    }

    private LinearLayout.LayoutParams weight() {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    }

    private int fg() {
        return dark ? 0xFFE8ECF4 : 0xFF141821;
    }

    private int muted() {
        return dark ? 0xFF8C95A8 : 0xFF667085;
    }

    private int px(float v) {
        return Math.round(v * dp);
    }

    // ------------------------------------------------------------------------------- actions

    private interface Edit {
        void apply(SharedPreferences.Editor e);
    }

    /** Save. With LSPosed connected, it pushes the change to System UI and the launcher itself. */
    private void save(Edit edit) {
        SharedPreferences.Editor e = prefs.edit();
        edit.apply(e);
        e.apply();
    }

    // ------------------------------------------------------------------------------- updates

    private Updater.Build found;
    private TextView updStatus;
    private Button updInstall;

    private void updatesCard() {
        LinearLayout up = card("Updates");
        up.addView(label(null, "Installed: " + Updater.installedName(this) + " (build " + Updater.installedCode(this) + ")"));
        up.addView(label(null, "Gets the newest build from GitHub and installs it with root, then restarts System UI and the launcher. The repo is private: paste a fine-grained token with read-only Actions and Contents access to " + Updater.REPO + "."));
        android.widget.EditText tok = new android.widget.EditText(this);
        tok.setHint("GitHub token (github_pat_...)");
        tok.setSingleLine(true);
        tok.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        tok.setText(Updater.token(this));
        tok.setTextColor(fg());
        tok.setHintTextColor(muted());
        up.addView(tok);
        // Channel: CI (every push), Pre-release, Release
        android.widget.RadioGroup chg = new android.widget.RadioGroup(this);
        chg.setOrientation(LinearLayout.HORIZONTAL);
        String cur = Updater.channel(this);
        for (int i = 0; i < Updater.CHANNELS.length; i++) {
            android.widget.RadioButton rb = new android.widget.RadioButton(this);
            rb.setId(1000 + i);
            rb.setText(Updater.CHANNEL_LABELS[i]);
            rb.setTextColor(fg());
            chg.addView(rb);
            if (Updater.CHANNELS[i].equals(cur)) rb.setChecked(true);
        }
        chg.setOnCheckedChangeListener((g, id) -> {
            Updater.setChannel(this, Updater.CHANNELS[id - 1000]);
            found = null;
            updInstall.setEnabled(false);
            updInstall.setText("Install");
            updStatus.setText("");
        });
        up.addView(label(null, "Channel: CI = every push (newest, may be broken). Pre-release = test builds. Release = stable."));
        up.addView(chg);
        updStatus = text("", 13, false);
        updStatus.setTextColor(muted());
        updStatus.setPadding(0, px(6), 0, px(6));
        up.addView(updStatus);
        LinearLayout row = new LinearLayout(this);
        row.addView(button("Check for update", v -> {
            Updater.setToken(this, tok.getText().toString());
            checkUpdate();
        }), weight());
        row.addView(space(), new LinearLayout.LayoutParams(px(10), 1));
        updInstall = button("Install", v -> installUpdate());
        updInstall.setEnabled(false);
        row.addView(updInstall, weight());
        up.addView(row);
    }

    private void checkUpdate() {
        updStatus.setText("Checking…");
        updInstall.setEnabled(false);
        new Thread(() -> {
            String msg;
            Updater.Build b = null;
            boolean newer = false;
            try {
                b = Updater.latest(this);
                long have = Updater.installedCode(this);
                String where = Updater.CHANNEL_LABELS[java.util.Arrays.asList(Updater.CHANNELS).indexOf(Updater.channel(this))];
                if (b == null) msg = "No " + where + " build with an APK yet.";
                else {
                    newer = b.runNumber > have;
                    String what = b.name + " (build " + b.runNumber + ", " + Math.round(b.size / 1024f / 1024f * 10) / 10f + " MB)";
                    msg = newer ? "New " + where + ": " + what
                            : b.runNumber == have ? "Up to date: " + what + ". You can reinstall it."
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
                updInstall.setText(fb == null || nw ? "Install" : "Install anyway");
                updInstall.setEnabled(fb != null);
            });
        }).start();
    }

    private void installUpdate() {
        final Updater.Build b = found;
        if (b == null) return;
        updInstall.setEnabled(false);
        updStatus.setText("Downloading " + b.name + "…");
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
                updInstall.setEnabled(found != null);
            });
        }).start();
    }

    private void root(String cmd) {
        new Thread(() -> {
            int code;
            try {
                code = Runtime.getRuntime().exec(new String[]{"su", "-c", cmd}).waitFor();
            } catch (Exception e) {
                code = -1;
            }
            final int c = code;
            runOnUiThread(() -> Toast.makeText(this, c == 0 ? "Done" : "Needs root (grant it in KernelSU/Magisk)", Toast.LENGTH_SHORT).show());
        }).start();
    }

    private String diagnostics() {
        StringBuilder sb = new StringBuilder();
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
        Map<String, ?> all = new TreeMap<>(st.getAll());
        for (Map.Entry<String, ?> e : all.entrySet()) {
            if (e.getKey().startsWith("_")) continue;
            sb.append(e.getKey()).append(" = ").append(e.getValue()).append('\n');
        }
        return sb.toString().trim();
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
