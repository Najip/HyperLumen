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
    /** HyperOS 4: leave the pieces HyperOS draws as glass to HyperOS (see NativeGlass). */
    static volatile boolean nativeGlass = true;
    /** Diagnostics logging (see Report): off = the hooks report errors and their build only. */
    static volatile boolean log = true;
    /**
     * Detailed diagnostics: per-frame probes, periodic reports, the saved backdrop picture.
     * Never on with logging off, and it switches itself off Prefs.DEBUG_MINUTES after it was
     * switched on (see expireDebug).
     */
    static volatile boolean debug = false;
    /** Goes up every time the settings are read, so draw code can tell "nothing changed" cheaply. */
    static volatile int gen;

    private static SharedPreferences sp;
    private static final List<Runnable> LISTENERS = new CopyOnWriteArrayList<>();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static final java.util.concurrent.atomic.AtomicBoolean TELLING = new java.util.concurrent.atomic.AtomicBoolean();

    // Kept in a field: SharedPreferences only holds listeners weakly.
    //
    // The values are read at once, but the listeners are told once per burst of changes: one
    // write from the settings app arrives here as one call per key (a reset is fifty of them),
    // and every listener redraws or re-applies something for every tracked view.
    private static final SharedPreferences.OnSharedPreferenceChangeListener CHANGED = (p, key) -> {
        read();
        if (!TELLING.compareAndSet(false, true)) return;
        MAIN.post(() -> {
            TELLING.set(false);
            for (Runnable r : LISTENERS) {
                try {
                    r.run();
                } catch (Throwable t) {
                    Report.error("reload", t);
                }
            }
        });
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
            master = bool(p, Prefs.MASTER, true);
            tier = clamp(num(p, Prefs.TIER, Prefs.TIER_DEF), 0, 2);
            strokeWidth = clamp(num(p, Prefs.STROKE_WIDTH, Prefs.STROKE_WIDTH_DEF), 40, 250) / 100f;
            angle = clamp(num(p, Prefs.STROKE_ANGLE, Prefs.STROKE_ANGLE_DEF), 0, 359);
            notif = bool(p, Prefs.NOTIF_ON, true);
            notifK = clamp(num(p, Prefs.NOTIF_STRENGTH, Prefs.NOTIF_STRENGTH_DEF), 0, 100) / 100f;
            cc = bool(p, Prefs.CC_ON, true);
            ccK = clamp(num(p, Prefs.CC_STRENGTH, Prefs.CC_STRENGTH_DEF), 0, 100) / 100f;
            folder = bool(p, Prefs.FOLDER_ON, true);
            dock = bool(p, Prefs.DOCK_ON, true);
            homeK = clamp(num(p, Prefs.HOME_STRENGTH, Prefs.HOME_STRENGTH_DEF), 0, 100) / 100f;
            motion = bool(p, Prefs.MOTION_ON, true);
            speed = clamp(num(p, Prefs.MOTION_SPEED, Prefs.MOTION_SPEED_DEF), 60, 180) / 100f;
            bounce = clamp(num(p, Prefs.MOTION_BOUNCE, Prefs.MOTION_BOUNCE_DEF), 0, 60) / 100f;
            glass = bool(p, Prefs.GLASS_ON, true);
            clarity = clamp(num(p, Prefs.GLASS_CLARITY, Prefs.GLASS_CLARITY_DEF), 0, 100) / 100f;
            lens = clamp(num(p, Prefs.GLASS_LENS, Prefs.GLASS_LENS_DEF), 0, 100) / 100f;
            frost = clamp(num(p, Prefs.GLASS_FROST, Prefs.GLASS_FROST_DEF), 0, 100) / 100f;
            panelFrost = bool(p, Prefs.PANEL_FROST, true);
            tilt = bool(p, Prefs.GLASS_TILT, false);
            island = bool(p, Prefs.ISLAND_ON, true);
            notifSeparator = bool(p, Prefs.NOTIF_SEPARATOR, true);
            notifGroup = clamp(num(p, Prefs.NOTIF_GROUP, Prefs.NOTIF_GROUP_DEF), 0, 1);
            lockLayout = clamp(num(p, Prefs.LOCK_LAYOUT, Prefs.LOCK_LAYOUT_DEF), 0, 2);
            lockBottom = clamp(num(p, Prefs.LOCK_BOTTOM, Prefs.LOCK_BOTTOM_DEF), 8, 35) / 100f;
            lockButtons = bool(p, Prefs.LOCK_BUTTONS, true);
            power = bool(p, Prefs.POWER_ON, true);
            recents = bool(p, Prefs.RECENTS_ON, true);
            notifClear = bool(p, Prefs.NOTIF_CLEAR, true);
            hideRecentsClear = bool(p, Prefs.HIDE_RECENTS_CLEAR, false);
            hideExpand = bool(p, Prefs.HIDE_EXPAND, false);
            hideCarrier = bool(p, Prefs.HIDE_CARRIER, false);
            nativeGlass = bool(p, Prefs.NATIVE_GLASS, true);
            glassTest = bool(p, Prefs.GLASS_TEST, false);
            glassLive = bool(p, Prefs.GLASS_LIVE, false);
            liveFps = clamp(num(p, Prefs.GLASS_LIVE_FPS, Prefs.GLASS_LIVE_FPS_DEF), 1, 240);
            liveMatch = bool(p, Prefs.GLASS_LIVE_MATCH, false);
            resolution = clamp(num(p, Prefs.GLASS_RES, Prefs.GLASS_RES_DEF), 10, 50) / 100f;
            parallax = clamp(num(p, Prefs.GLASS_PARALLAX, Prefs.GLASS_PARALLAX_DEF), 0, 100) / 100f;
            depth3d = clamp(num(p, Prefs.GLASS_3D, Prefs.GLASS_3D_DEF), 0, 100) / 100f;
            gyroSens = clamp(num(p, Prefs.GYRO_SENS, Prefs.GYRO_SENS_DEF), 0, 100) / 100f;
            gyroGravity = bool(p, Prefs.GYRO_GRAVITY, false);
            parallaxOn = bool(p, Prefs.PARALLAX_ON, true);
            parallaxFlip = bool(p, Prefs.PARALLAX_FLIP, false);
            parallaxSmooth = clamp(num(p, Prefs.PARALLAX_SMOOTH, Prefs.PARALLAX_SMOOTH_DEF), 0, 100) / 100f;
            log = bool(p, Prefs.LOG_ON, true);
            readDebug(p);
        } catch (Throwable t) {
            Report.error("settings", t);
        }
        gen++;
    }

    // One value of the wrong type (a restored backup, a hand-edited file) must not stop the rest
    // of the settings from being read: it reads as its default.
    private static boolean bool(SharedPreferences p, String key, boolean def) {
        try {
            return p.getBoolean(key, def);
        } catch (Throwable t) {
            return def;
        }
    }

    private static int num(SharedPreferences p, String key, int def) {
        try {
            return p.getInt(key, def);
        } catch (Throwable t) {
            return def;
        }
    }

    // ------------------------------------------------------------------ detailed diagnostics
    //
    // It measures on every frame and saves pictures, and it is the kind of switch that is turned
    // on for one report and then forgotten. So it runs for Prefs.DEBUG_MINUTES and then stops:
    // the settings app writes the time it ends (DEBUG_UNTIL) next to the switch, and puts the
    // switch back to off the next time it is opened. A switch left on by an app from before that
    // rule has no end time: it counts from when this process first saw it.
    private static long debugSeen;
    private static final Runnable EXPIRE = () -> debug = false;

    private static void readDebug(SharedPreferences p) {
        boolean want = log && bool(p, Prefs.DEBUG, false);
        MAIN.removeCallbacks(EXPIRE);
        if (!want) {
            debugSeen = 0;
            debug = false;
            return;
        }
        long now = System.currentTimeMillis(), until = 0;
        try {
            until = p.getLong(Prefs.DEBUG_UNTIL, 0);
        } catch (Throwable ignored) {
        }
        if (until <= 0) {
            if (debugSeen == 0) debugSeen = now;
            until = debugSeen + Prefs.DEBUG_MINUTES * 60_000L;
        }
        // (An end far in the future is a clock that was changed: no more than the usual time.)
        long left = Math.min(until - now, Prefs.DEBUG_MINUTES * 60_000L);
        debug = left > 0;
        if (debug) MAIN.postDelayed(EXPIRE, left);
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
