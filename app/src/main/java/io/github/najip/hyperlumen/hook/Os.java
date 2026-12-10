package io.github.najip.hyperlumen.hook;

import android.os.Build;

/**
 * Which HyperOS this is, and on what kind of device.
 *
 * HyperLumen was made on one phone (Xiaomi 14T Pro, HyperOS 3, Android 16), but nothing in it
 * is tied to that: every class, method and field it uses is looked up when the app starts, and
 * a feature whose target isn't there stays off and says so in Diagnostics. This class is for
 * the few places where knowing the version beats guessing: which of two known names to try
 * first, and where HyperOS has grown a feature of its own that ours should make way for
 * (HyperOS 4 draws its own glass, see NativeGlass).
 *
 * MIUI is not looked at: it has none of the pieces this module builds on.
 */
final class Os {
    /** HyperOS's own number: 1, 2, 3, 4... 0 when the ROM doesn't say (not HyperOS, or a custom one). */
    static final float HYPER = number(prop("ro.mi.os.version.code"));
    /** As the ROM spells it, e.g. "OS3.0" and "OS3.0.301.0.WNNTWXM". */
    static final String NAME = prop("ro.mi.os.version.name"), BUILD = prop("ro.mi.os.version.incremental");
    static final int SDK = Build.VERSION.SDK_INT;
    static final boolean TABLET = tablet();

    static boolean atLeast(float hyper) {
        return HYPER >= hyper;
    }

    /** The third number of the build, e.g. 301 in OS3.0.301.0: HyperOS moves things in those too. */
    static int minor() {
        try {
            String[] parts = BUILD.split("\\.");
            return parts.length >= 3 ? Integer.parseInt(parts[2]) : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** For Diagnostics: one line saying what we are running on. */
    static String describe() {
        return (HYPER > 0 ? "HyperOS " + (HYPER == Math.round(HYPER) ? String.valueOf(Math.round(HYPER)) : String.valueOf(HYPER))
                : "not HyperOS, or it doesn't say")
                + (BUILD.isEmpty() ? "" : " (" + BUILD + ")")
                + ", Android " + Build.VERSION.RELEASE + " (SDK " + SDK + "), "
                + (TABLET ? "tablet" : "phone") + " " + Build.DEVICE;
    }

    static String prop(String key) {
        try {
            Object v = Class.forName("android.os.SystemProperties")
                    .getMethod("get", String.class, String.class).invoke(null, key, "");
            return v != null ? ((String) v).trim() : "";
        } catch (Throwable t) {
            return "";
        }
    }

    private static float number(String s) {
        try {
            return s.isEmpty() ? 0f : Float.parseFloat(s);
        } catch (Throwable t) {
            return 0f;
        }
    }

    private static boolean tablet() {
        try {
            return Class.forName("miui.os.Build").getField("IS_TABLET").getBoolean(null);
        } catch (Throwable ignored) {
            // Not there on every build: the generic Android answer instead.
        }
        return prop("ro.build.characteristics").contains("tablet");
    }

    private Os() {
    }
}
