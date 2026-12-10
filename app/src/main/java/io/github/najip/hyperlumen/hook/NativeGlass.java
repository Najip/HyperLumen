package io.github.najip.hyperlumen.hook;

import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * HyperOS 4's own glass ("Soft Light Glass"), and making way for it.
 *
 * From HyperOS 4 on, the system draws real glass itself: the framework's View has
 * setMiViewMaterialType(int) and setMiGlass(float[]) (the renderer takes exactly 42 numbers),
 * and System UI uses them for control center's cards, heads-up notifications and more (as the
 * HyperCeiler project read it from a HyperOS 4.0 build; HyperLumen has not run on one yet). It
 * is drawn by the system's own renderer, with the picture behind taken by the compositor: no
 * screenshot, no shader of ours, and it follows every animation for free.
 *
 * So where HyperOS already gives a piece its glass, HyperLumen draws nothing on it: no second
 * glass on top, no rim, no faded background. Our own glass stays for everything HyperOS leaves
 * bare, and for all of HyperOS 1 to 3, which have none of this. That is decided per view, by
 * watching the two calls above: nothing here depends on class names, so a piece HyperOS adds
 * glass to in a later update is noticed by itself.
 *
 * We do not call those methods ourselves. Their values are an internal contract of one build
 * of the renderer, and a piece only renders as glass inside a container HyperOS has set up for
 * it; applied from outside to HyperOS's own views it would change how their parents draw.
 *
 * On a ROM without the calls (HyperOS 3 and older) none of this runs: the draw paths ask one
 * flag that is never set.
 */
final class NativeGlass {
    /** Views HyperOS gave a glass material. Value: 1 = a material type, 2 = glass values, 3 = both. */
    private static final Map<View, Integer> ON = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    /** The framework has the calls and says this device renders them. */
    private static volatile boolean supported;
    /** True once any view has the material: until then nobody looks anything up. */
    private static volatile boolean any;
    private static volatile boolean refreshPosted;
    private static int seen;
    private static final StringBuilder FIRST = new StringBuilder();

    static void install() {
        Method type = method("setMiViewMaterialType", int.class);
        Method glass = method("setMiGlass", float[].class);
        if (type == null && glass == null) {
            Report.put("native.glass", "not on this ROM (HyperOS 4 has it): HyperLumen draws all the glass");
            return;
        }
        Boolean can = capable();
        supported = Boolean.TRUE.equals(can);
        Report.put("native.glass", (supported ? "yes: pieces HyperOS draws as glass keep HyperOS's glass"
                : can == null ? "the calls are there, but whether this device renders them is unknown: HyperLumen draws all the glass"
                : "the calls are there, but this device doesn't render them: HyperLumen draws all the glass")
                + " (material type " + (type != null) + ", glass values " + (glass != null) + ")");
        // What else the framework offers, for the build that comes after this one.
        StringBuilder calls = new StringBuilder();
        for (String n : new String[]{"setMiGlassBlurRadius", "setMiBackgroundBlurEnhanceFlag", "setPassWindowBlurEnabled",
                "setMiBackgroundBlurMode", "setMiViewBlurMode"}) {
            for (Method m : View.class.getMethods()) {
                if (!m.getName().equals(n)) continue;
                calls.append(n).append('(').append(m.getParameterTypes().length).append(") ");
                break;
            }
        }
        Report.put("native.glass_calls", calls.toString().trim());
        if (!supported) return;

        if (type != null) {
            X.hook(type, new X.Hook() {
                @Override
                public void after(X.Call c) {
                    if (c.thrown == null && c.self instanceof View && c.args.length == 1 && c.args[0] instanceof Integer) {
                        mark((View) c.self, 1, (Integer) c.args[0] != 0);
                    }
                }
            });
        }
        if (glass != null) {
            X.hook(glass, new X.Hook() {
                @Override
                public void after(X.Call c) {
                    if (c.thrown == null && c.self instanceof View && c.args.length == 1) {
                        mark((View) c.self, 2, c.args[0] instanceof float[] && nonZero((float[]) c.args[0]));
                    }
                }
            });
        }
    }

    /** HyperOS switches a piece's glass off with a material type of 0 and values that are all 0. */
    private static boolean nonZero(float[] values) {
        for (float f : values) if (f != 0f) return true;
        return false;
    }

    /** Any thread (views are also built off the main thread). */
    private static void mark(View v, int bit, boolean on) {
        boolean changed;
        synchronized (ON) {
            Integer had = ON.get(v);
            int was = had != null ? had : 0, now = on ? was | bit : was & ~bit;
            changed = (was != 0) != (now != 0);
            if (now == 0) ON.remove(v);
            else if (now != was) ON.put(v, now);
            if (changed && now != 0 && ++seen <= 6) FIRST.append(v.getClass().getSimpleName()).append(' ');
        }
        if (!changed) return;
        if (on) any = true;
        if (seen == 1 || seen == 6 || seen == 40) {
            Report.put("native.glass_views", seen + " so far, first: " + FIRST.toString().trim());
        }
        // Whoever of ours sits on, in or around that piece draws differently now. Once per burst:
        // a panel being built marks dozens of pieces in a row.
        if (refreshPosted) return;
        refreshPosted = true;
        MAIN.post(X.guard("native glass", () -> {
            refreshPosted = false;
            Highlight.refreshAll();
            CcHook.syncAll();       // a tile's own blend layer we had switched off comes back
        }));
    }

    /** This HyperOS has glass of its own and this device renders it (known once install() has run). */
    static boolean supported() {
        return supported;
    }

    /** HyperOS's own glass is in use here, and the user wants it kept. */
    static boolean active() {
        return any && supported && Conf.nativeGlass;
    }

    /**
     * HyperOS draws its own glass on v, around it (a piece inside HyperOS's glass gets none of
     * ours: no glass in glass), or on a piece of v's own size right inside it. Main thread.
     */
    static boolean covers(View v) {
        if (!any || !supported || !Conf.nativeGlass || v == null) return false;
        if (ON.containsKey(v)) return true;
        Object p = v.getParent();
        for (int i = 0; i < 4 && p instanceof View; i++, p = ((View) p).getParent()) {
            if (ON.containsKey(p)) return true;
        }
        return inside(v, v.getWidth(), v.getHeight(), 0);
    }

    private static boolean inside(View v, int w, int h, int depth) {
        if (!(v instanceof ViewGroup) || depth > 1) return false;
        ViewGroup g = (ViewGroup) v;
        for (int i = 0, n = Math.min(g.getChildCount(), 12); i < n; i++) {
            View ch = g.getChildAt(i);
            if (Math.abs(ch.getWidth() - w) > 4 || Math.abs(ch.getHeight() - h) > 4) continue;
            if (ON.containsKey(ch) || inside(ch, w, h, depth + 1)) return true;
        }
        return false;
    }

    /**
     * Does this device render the material? The framework's own answer (it reads
     * persist.sys.bionic_material_supported once), else that property. Null = can't tell.
     */
    private static Boolean capable() {
        try {
            Method m = Class.forName("android.view.ViewRootImpl").getDeclaredMethod("getSupportedBionicMaterial");
            m.setAccessible(true);
            Object o = m.invoke(null);
            if (o instanceof Boolean) return (Boolean) o;
        } catch (Throwable ignored) {
            // Named differently on this build: the property below.
        }
        String p = Os.prop("persist.sys.bionic_material_supported");
        if (p.isEmpty()) return null;
        return p.equals("true") || p.equals("1");
    }

    private static Method method(String name, Class<?>... args) {
        try {
            return View.class.getMethod(name, args);
        } catch (Throwable t) {
            try {
                Method m = View.class.getDeclaredMethod(name, args);
                m.setAccessible(true);
                return m;
            } catch (Throwable none) {
                return null;
            }
        }
    }

    private NativeGlass() {
    }
}
