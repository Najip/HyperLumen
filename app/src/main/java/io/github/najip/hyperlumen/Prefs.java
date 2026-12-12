package io.github.najip.hyperlumen;

/**
 * Setting keys and defaults, shared by the settings app and the hooks.
 *
 * They are LSPosed remote preferences: the app writes them through the LSPosed service and
 * the hooked processes get every change live. Sliders are stored as ints (0-100 or percent).
 */
public final class Prefs {
    public static final String PKG = "io.github.najip.hyperlumen";
    public static final String FILE = "settings";

    /**
     * Hooked processes -> app: diagnostics lines. Extras "keys" and "values" (String arrays of
     * the same length: many lines in one broadcast), or "key" and "value" (one line, the way
     * older builds send them: an app that hasn't restarted since an update still runs one).
     */
    public static final String ACTION_STATUS = PKG + ".STATUS";

    // Quality tier: how much GPU work we allow on top of what HyperOS already does.
    //  0 = Efficient: only HyperOS's own native stroke/blur (almost free).
    //  1 = Balanced:  + our AGSL rim light where HyperOS has none, + specular sheen.
    //  2 = Premium:   + touch glow and stronger sheen, and a dragged folder's glass shows the
    //                   icons under it (Layered.behind).
    // Liquid glass (lens edges, see hook/GlassLayer) runs on Balanced and Premium.
    public static final String TIER = "tier";
    public static final int TIER_DEF = 1;

    public static final String MASTER = "master";

    // Highlight stroke look (applies everywhere)
    public static final String STROKE_WIDTH = "stroke_width";      // percent of 1 dp, 40-250
    public static final int STROKE_WIDTH_DEF = 100;
    public static final String STROKE_ANGLE = "stroke_angle";      // light direction, degrees 0-359
    public static final int STROKE_ANGLE_DEF = 135;                // from top-left

    // Liquid glass (Balanced / Premium)
    public static final String GLASS_ON = "glass_on";
    public static final String GLASS_CLARITY = "glass_clarity";    // 0 = frosted, 100 = clear
    public static final int GLASS_CLARITY_DEF = 85;
    public static final String GLASS_FROST = "glass_frost";        // blur where text sits on glass, 0-100
    public static final String PANEL_FROST = "panel_frost";        // frosted background behind the open shade / CC
    public static final int GLASS_FROST_DEF = 70;
    public static final String GLASS_LENS = "glass_lens";          // edge refraction 0-100
    public static final int GLASS_LENS_DEF = 50;
    public static final String GLASS_LIVE = "glass_live";          // keep refreshing while a panel is open
    public static final String GLASS_LIVE_FPS = "glass_live_fps";  // pictures a second, up to the display's max Hz
    public static final int GLASS_LIVE_FPS_DEF = 5;
    public static final String GLASS_LIVE_MATCH = "glass_live_match";  // follow the display's current Hz
    public static final String GLASS_RES = "glass_res";            // picture size, % of the screen
    public static final int GLASS_RES_DEF = 30;
    public static final String GLASS_PARALLAX = "glass_parallax";  // gyro: scene shifts under the glass
    public static final int GLASS_PARALLAX_DEF = 40;
    public static final String PARALLAX_ON = "parallax_on";
    public static final String PARALLAX_FLIP = "parallax_flip";    // move with the tilt, not against
    public static final String PARALLAX_SMOOTH = "parallax_smooth"; // 0 = instant, 100 = floaty
    public static final int PARALLAX_SMOOTH_DEF = 30;
    public static final String GLASS_3D = "glass_3d";              // gyro: thickness, reflection, shade
    public static final int GLASS_3D_DEF = 50;
    public static final String GYRO_SENS = "gyro_sens";            // 0 = calm, 100 = very sensitive
    public static final int GYRO_SENS_DEF = 50;
    public static final String GYRO_GRAVITY = "gyro_gravity";      // light from real "up", no settling
    public static final String GLASS_TILT = "glass_tilt";          // edge light follows the gyro (default off)

    // HyperOS 4 draws glass of its own on some pieces. On (default): those keep HyperOS's glass
    // and HyperLumen only adds its own where there is none. Off: HyperLumen's glass everywhere.
    // Without effect on HyperOS 3 and older, which have no glass of their own.
    public static final String NATIVE_GLASS = "native_glass";

    // Notifications (shade, heads-up, lock screen)
    public static final String NOTIF_ON = "notif_on";
    public static final String NOTIF_STRENGTH = "notif_strength";  // 0-100
    public static final int NOTIF_STRENGTH_DEF = 70;

    // Control center
    public static final String CC_ON = "cc_on";
    public static final String CC_STRENGTH = "cc_strength";
    public static final int CC_STRENGTH_DEF = 80;

    // Troubleshooting: glass drawn as a plain window onto the backdrop (no blur, lens or tint)
    public static final String GLASS_TEST = "glass_test";

    // Grouped notifications (several from one app).
    //  0 = separate cards, like iOS: opened, every notification is its own glass card with a gap;
    //      the group has no card behind them.
    //  1 = one card: the group is one glass card with the notifications inside it.
    public static final String NOTIF_GROUP = "notif_group";
    public static final int NOTIF_GROUP_DEF = 0;
    // One card only: soft line between the notifications (on by default)
    public static final String NOTIF_SEPARATOR = "notif_separator";

    // Lock screen: where the notifications sit.
    //  0 = HyperOS: under the clock.
    //  1 = iOS list: the same list, resting on the bottom of the screen.
    //  2 = iOS stack: only the newest card shows, the others tucked under it; a tap opens the list.
    public static final String LOCK_LAYOUT = "lock_layout";
    public static final int LOCK_LAYOUT_DEF = 2;
    // Share of the screen kept free under them (torch, camera, fingerprint), percent 8-35.
    public static final String LOCK_BOTTOM = "lock_bottom";
    public static final int LOCK_BOTTOM_DEF = 15;
    // Round glass behind the lock screen's two corner buttons (torch, camera)
    public static final String LOCK_BUTTONS = "lock_buttons";

    // Power menu: glass sliders
    public static final String POWER_ON = "power_on";

    // Recents: glass "clear all" button
    public static final String RECENTS_ON = "recents_on";

    // Notification shade: glass "clear all" button
    public static final String NOTIF_CLEAR = "notif_clear";

    // Things HyperOS shows that iOS doesn't. Each hides one; all off by default.
    public static final String HIDE_RECENTS_CLEAR = "hide_recents_clear";  // recents: the clear-all button
    public static final String HIDE_EXPAND = "hide_expand";                // notifications: the expand arrows
    public static final String HIDE_CARRIER = "hide_carrier";              // shade header: the carrier name

    // Diagnostics logging: what the hooks report to the Diagnostics page and write to the LSPosed
    // log. On by default. Off = they stay quiet: only errors and the build each app loaded (the
    // "restart needed" check lives on that) are still sent.
    public static final String LOG_ON = "log_on";

    // Detailed diagnostics: extra probes and a saved backdrop picture. Off = nothing extra runs.
    public static final String DEBUG = "debug";
    // When detailed diagnostics switches itself off again (wall-clock ms): it costs battery and
    // is easily forgotten, so it only ever runs for DEBUG_MINUTES after being switched on.
    public static final String DEBUG_UNTIL = "debug_until";
    public static final int DEBUG_MINUTES = 30;

    // Island (HyperOS's pill around the camera)
    public static final String ISLAND_ON = "island_on";

    // Launcher
    public static final String FOLDER_ON = "folder_on";
    public static final String DOCK_ON = "dock_on";
    public static final String HOME_STRENGTH = "home_strength";
    public static final int HOME_STRENGTH_DEF = 70;

    // Launcher motion (app open/close springs)
    public static final String MOTION_ON = "motion_on";
    public static final String MOTION_SPEED = "motion_speed";      // percent, 60-180 (higher = faster)
    public static final int MOTION_SPEED_DEF = 110;
    public static final String MOTION_BOUNCE = "motion_bounce";    // 0-60, 0 = HyperOS default
    public static final int MOTION_BOUNCE_DEF = 15;

    private Prefs() {
    }
}
