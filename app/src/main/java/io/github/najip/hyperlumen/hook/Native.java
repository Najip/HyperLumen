package io.github.najip.hyperlumen.hook;

import android.view.View;

import java.lang.reflect.Method;

/**
 * HyperOS's own rendering features, reached by reflection (they live on android.view.View in
 * Xiaomi's framework, not in the public SDK).
 *
 * The important one is setMiBloomStroke(float[]): the "highlight" edge HyperOS 3 draws on its
 * glass. It is rendered by the system compositor together with the view, so it follows scale,
 * alpha and animations and costs us nothing per frame. HyperOS only paints it when
 * persist.sys.advanced_visual_release is 4 or higher (it depends on the device tier); below
 * that the call is accepted but nothing shows, so we draw our own rim instead (see Rim).
 *
 * setMiViewMaterialType / setMiGlass are HyperOS 4's native liquid glass. We only report
 * whether they exist; on HyperOS 3 they normally don't.
 */
final class Native {
    static Method bloomStroke, viewMaterial, glass, bgBlurMode, bgBlurRadius;
    static int advancedVisual = -1;
    private static boolean resolved;

    /**
     * Xiaomi's default "glass stroke" values (BloomStrokeToken). Layout, as far as is known:
     * [0] width px, [1] light angle (deg), [2..4] base rgb, [5] base alpha, [6] curve width px,
     * [7..9] light 1 position, [10..12] light 1 rgb, [13] light 1 alpha,
     * [14..16] light 2 position, [17..19] light 2 rgb, [20] light 2 alpha.
     */
    private static final float[] STROKE = {0.8f, 180f, 1f, 1f, 1f, 0.06f, 2f,
            0.5f, 0.5f, -0.5f, 1f, 1f, 1f, 0.5f,
            0.5f, 0.8f, -0.5f, 1f, 1f, 1f, 0.25f};

    static synchronized void resolve() {
        if (resolved) return;
        resolved = true;
        bloomStroke = method("setMiBloomStroke", float[].class);
        viewMaterial = method("setMiViewMaterialType", int.class);
        glass = method("setMiGlass", float[].class);
        bgBlurMode = method("setMiBackgroundBlurMode", int.class);
        bgBlurRadius = method("setMiBackgroundBlurRadius", int.class);
        advancedVisual = sysInt("persist.sys.advanced_visual_release", -1);
        Report.put("native.bloom_stroke", String.valueOf(bloomStroke != null));
        Report.put("native.liquid_glass_hos4", String.valueOf(viewMaterial != null && glass != null));
        Report.put("native.mi_blur", String.valueOf(bgBlurMode != null));
        Report.put("native.advanced_visual_release", String.valueOf(advancedVisual));
        Report.log("native stroke " + (strokeWorks() ? "available" : "not available, using own rim")
                + " (advanced_visual_release=" + advancedVisual + ")");
    }

    /** HyperOS will actually paint the bloom stroke on this device. */
    static boolean strokeWorks() {
        return bloomStroke != null && advancedVisual >= 4;
    }

    /**
     * Native stroke parameters. k = strength 0..1 (scales the three alphas),
     * width = multiplier of the default width, angleDeg = our light angle (135 = top-left).
     */
    static float[] strokeParams(float dp, float k, float width, float angleDeg) {
        float[] p = STROKE.clone();
        p[0] = p[0] * dp * width + 0.5f;
        p[1] = (STROKE[1] + (angleDeg - 135f) + 360f) % 360f;
        p[6] = p[6] * dp + 0.5f;
        // Stronger than Xiaomi's default at high strength, so "100" is visibly premium.
        float boost = 0.4f + 1.6f * k;
        p[5] = Math.min(1f, p[5] * boost);
        p[13] = Math.min(1f, p[13] * boost);
        p[20] = Math.min(1f, p[20] * boost);
        return p;
    }

    static boolean setStroke(View v, float[] p) {
        if (bloomStroke == null) return false;
        try {
            bloomStroke.invoke(v, (Object) (p != null ? p : new float[STROKE.length]));  // zeros = off
            return true;
        } catch (Throwable t) {
            Report.error("setMiBloomStroke", t);
            bloomStroke = null;
            return false;
        }
    }

    private static Method method(String name, Class<?>... args) {
        try {
            return View.class.getMethod(name, args);
        } catch (Throwable t) {
            return null;
        }
    }

    static int sysInt(String key, int def) {
        try {
            Object v = Class.forName("android.os.SystemProperties")
                    .getMethod("getInt", String.class, int.class).invoke(null, key, def);
            return (Integer) v;
        } catch (Throwable t) {
            return def;
        }
    }

    private Native() {
    }
}
