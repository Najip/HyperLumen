package io.github.najip.hyperlumen.hook;

import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import io.github.najip.hyperlumen.Prefs;

/**
 * Live settings inside SystemUI and the launcher.
 *
 * They come from LSPosed's remote preferences: the settings app writes them through the
 * LSPosed service, and LSPosed pushes every change to the hooked processes, which get an
 * OnSharedPreferenceChangeListener call. No files, no broadcasts, no restart needed.
 *
 * Values are plain volatile fields so draw code can read them every frame for free.
 */
final class Conf {
    static volatile boolean master = true;
    static volatile int tier = Prefs.TIER_DEF;
    static volatile float strokeWidth = 1f;          // multiplier of 1 dp
    static volatile float angle = Prefs.STROKE_ANGLE_DEF;

    static volatile boolean notif = true, cc = true, folder = true, dock = true, motion = true;
    static volatile float notifK = .7f, ccK = .8f, homeK = .7f;
    static volatile float speed = 1.1f, bounce = .15f;
    static volatile boolean glass = true, tilt = false, island = true, glassTest = false, glassLive = false, liveMatch = false, notifSeparator = true;
    static volatile float frost = .7f;
    static volatile boolean panelFrost = true;
    static volatile float clarity = .85f, lens = .5f, resolution = .3f, parallax = .4f, depth3d = .5f, gyroSens = .5f, parallaxSmooth = .3f;
    static volatile boolean gyroGravity = false, parallaxOn = true, parallaxFlip = false;
    static volatile int liveFps = 5;
    static volatile int notifGroup = Prefs.NOTIF_GROUP_DEF;
    static volatile int lockLayout = Prefs.LOCK_LAYOUT_DEF;
    static volatile float lockBottom = Prefs.LOCK_BOTTOM_DEF / 100f;
    static volatile boolean lockButtons = true, power = true, recents = true;
    static volatile boolean notifClear = true, hideRecentsClear = false, hideExpand = false, hideCarrier = false;
    /** Detailed diagnostics: per-frame probes, periodic reports, the saved backdrop picture. */
    static volatile boolean debug = false;
    /** Goes up every time the settings are read, so draw code can tell "nothing changed" cheaply. */
    static volatile int gen;

    private static SharedPreferences sp;
    private static final List<Runnable> LISTENERS = new CopyOnWriteArrayList<>();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    // Kept in a field: SharedPreferences only holds listeners weakly.
    private static final SharedPreferences.OnSharedPreferenceChangeListener CHANGED = (p, key) -> {
        read();
        for (final Runnable r : LISTENERS) {
            MAIN.post(() -> {
                try {
                    r.run();
                } catch (Throwable t) {
                    Report.error("reload", t);
                }
            });
        }
    };

    static synchronized void init() {
        if (sp != null) return;
        try {
            sp = X.x.getRemotePreferences(Prefs.FILE);
            sp.registerOnSharedPreferenceChangeListener(CHANGED);
            read();
            Report.put("prefs", "remote, " + sp.getAll().size() + " keys");
        } catch (Throwable t) {
            Report.error("remote preferences", t);
        }
    }

    private static void read() {
        SharedPreferences p = sp;
        if (p == null) return;
        try {
            master = p.getBoolean(Prefs.MASTER, true);
            tier = clamp(p.getInt(Prefs.TIER, Prefs.TIER_DEF), 0, 2);
            strokeWidth = clamp(p.getInt(Prefs.STROKE_WIDTH, Prefs.STROKE_WIDTH_DEF), 40, 250) / 100f;
            angle = clamp(p.getInt(Prefs.STROKE_ANGLE, Prefs.STROKE_ANGLE_DEF), 0, 359);
            notif = p.getBoolean(Prefs.NOTIF_ON, true);
            notifK = clamp(p.getInt(Prefs.NOTIF_STRENGTH, Prefs.NOTIF_STRENGTH_DEF), 0, 100) / 100f;
            cc = p.getBoolean(Prefs.CC_ON, true);
            ccK = clamp(p.getInt(Prefs.CC_STRENGTH, Prefs.CC_STRENGTH_DEF), 0, 100) / 100f;
            folder = p.getBoolean(Prefs.FOLDER_ON, true);
            dock = p.getBoolean(Prefs.DOCK_ON, true);
            homeK = clamp(p.getInt(Prefs.HOME_STRENGTH, Prefs.HOME_STRENGTH_DEF), 0, 100) / 100f;
            motion = p.getBoolean(Prefs.MOTION_ON, true);
            speed = clamp(p.getInt(Prefs.MOTION_SPEED, Prefs.MOTION_SPEED_DEF), 60, 180) / 100f;
            bounce = clamp(p.getInt(Prefs.MOTION_BOUNCE, Prefs.MOTION_BOUNCE_DEF), 0, 60) / 100f;
            glass = p.getBoolean(Prefs.GLASS_ON, true);
            clarity = clamp(p.getInt(Prefs.GLASS_CLARITY, Prefs.GLASS_CLARITY_DEF), 0, 100) / 100f;
            lens = clamp(p.getInt(Prefs.GLASS_LENS, Prefs.GLASS_LENS_DEF), 0, 100) / 100f;
            frost = clamp(p.getInt(Prefs.GLASS_FROST, Prefs.GLASS_FROST_DEF), 0, 100) / 100f;
            panelFrost = p.getBoolean(Prefs.PANEL_FROST, true);
            tilt = p.getBoolean(Prefs.GLASS_TILT, false);
            island = p.getBoolean(Prefs.ISLAND_ON, true);
            notifSeparator = p.getBoolean(Prefs.NOTIF_SEPARATOR, true);
            notifGroup = clamp(p.getInt(Prefs.NOTIF_GROUP, Prefs.NOTIF_GROUP_DEF), 0, 1);
            lockLayout = clamp(p.getInt(Prefs.LOCK_LAYOUT, Prefs.LOCK_LAYOUT_DEF), 0, 2);
            lockBottom = clamp(p.getInt(Prefs.LOCK_BOTTOM, Prefs.LOCK_BOTTOM_DEF), 8, 35) / 100f;
            lockButtons = p.getBoolean(Prefs.LOCK_BUTTONS, true);
            power = p.getBoolean(Prefs.POWER_ON, true);
            recents = p.getBoolean(Prefs.RECENTS_ON, true);
            notifClear = p.getBoolean(Prefs.NOTIF_CLEAR, true);
            hideRecentsClear = p.getBoolean(Prefs.HIDE_RECENTS_CLEAR, false);
            hideExpand = p.getBoolean(Prefs.HIDE_EXPAND, false);
            hideCarrier = p.getBoolean(Prefs.HIDE_CARRIER, false);
            glassTest = p.getBoolean(Prefs.GLASS_TEST, false);
            glassLive = p.getBoolean(Prefs.GLASS_LIVE, false);
            liveFps = clamp(p.getInt(Prefs.GLASS_LIVE_FPS, Prefs.GLASS_LIVE_FPS_DEF), 1, 240);
            liveMatch = p.getBoolean(Prefs.GLASS_LIVE_MATCH, false);
            resolution = clamp(p.getInt(Prefs.GLASS_RES, Prefs.GLASS_RES_DEF), 10, 50) / 100f;
            parallax = clamp(p.getInt(Prefs.GLASS_PARALLAX, Prefs.GLASS_PARALLAX_DEF), 0, 100) / 100f;
            depth3d = clamp(p.getInt(Prefs.GLASS_3D, Prefs.GLASS_3D_DEF), 0, 100) / 100f;
            gyroSens = clamp(p.getInt(Prefs.GYRO_SENS, Prefs.GYRO_SENS_DEF), 0, 100) / 100f;
            gyroGravity = p.getBoolean(Prefs.GYRO_GRAVITY, false);
            parallaxOn = p.getBoolean(Prefs.PARALLAX_ON, true);
            parallaxFlip = p.getBoolean(Prefs.PARALLAX_FLIP, false);
            parallaxSmooth = clamp(p.getInt(Prefs.PARALLAX_SMOOTH, Prefs.PARALLAX_SMOOTH_DEF), 0, 100) / 100f;
            debug = p.getBoolean(Prefs.DEBUG, false);
        } catch (Throwable t) {
            Report.error("settings", t);
        }
        gen++;
    }

    /** Liquid glass is drawn at all (tier, master switch and its own switch). */
    static boolean glassOn() {
        return master && glass && tier >= 1;
    }

    /** Run r (on the main thread) every time settings change. */
    static void onChange(Runnable r) {
        LISTENERS.add(r);
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private Conf() {
    }
}
