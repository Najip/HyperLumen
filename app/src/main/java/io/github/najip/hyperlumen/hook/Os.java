package io.github.najip.hyperlumen.hook;

import android.os.Build;

/**
 * Which HyperOS this is and on what kind of device, in words, for Diagnostics.
 *
 * Nothing is decided by it. Whether HyperLumen runs on a ROM at all is one question about what
 * the ROM can do (see Ability), and each feature then looks its own targets up by name: one
 * that isn't there stays off and says so. A version number would only be a guess at either.
 */
final class Os {
    /** HyperOS's own number: 1, 2, 3, 4... 0 when the ROM doesn't say (not HyperOS, or a custom one). */
    private static final float HYPER = number(prop("ro.mi.os.version.code"));
    /** As the ROM spells it, e.g. "OS3.0.301.0.WNNTWXM". */
    private static final String BUILD = prop("ro.mi.os.version.incremental");
    private static final boolean TABLET = tablet();

    /** For Diagnostics: one line saying what we are running on. */
    static String describe() {
        return (HYPER > 0 ? "HyperOS " + (HYPER == Math.round(HYPER) ? String.valueOf(Math.round(HYPER)) : String.valueOf(HYPER))
                : "not HyperOS, or it doesn't say")
                + (BUILD.isEmpty() ? "" : " (" + BUILD + ")")
                + ", Android " + Build.VERSION.RELEASE + " (SDK " + Build.VERSION.SDK_INT + "), "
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
