package io.github.najip.hyperlumen.hook;

import android.content.pm.ApplicationInfo;
import android.graphics.RectF;

import org.luckypray.dexkit.query.matchers.ClassMatcher;
import org.luckypray.dexkit.query.matchers.MethodMatcher;

import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

/**
 * App open / close motion in the launcher.
 *
 * HyperOS animates the window with one spring per property (centerX, centerY, Width, Height,
 * radius, alpha...). We only retune those springs: "speed" shortens their period and "bounce"
 * lowers the damping of the position/size springs, for a lively, premium feel. The animation
 * itself is still HyperOS's, so this costs nothing extra to draw.
 *
 * The spring method is a tiny Kotlin companion method, the kind ART likes to inline into its
 * callers. DexKit finds those callers and we deoptimize them, so the hook can't be skipped.
 */
final class MotionHook {
    private static final String COMPANION = "com.miui.home.recents.util.SpringParamsProvider$Companion";
    private static final String METHOD = "generateSpringBundlesByAnimType";

    private static Constructor<?> make;
    private static Field key, damping, response, impulse;

    static void install(ClassLoader cl, ApplicationInfo ai) {
        String apk = ai != null ? ai.sourceDir : null;
        try {
            Class<?> companion = Find.cls(cl, apk, COMPANION, "home.springs",
                    () -> ClassMatcher.create().addMethod(MethodMatcher.create().name(METHOD)));
            if (companion == null) throw new ClassNotFoundException(COMPANION);
            Method gen = null;
            for (Method m : companion.getDeclaredMethods()) {
                if (m.getName().equals(METHOD) && m.getParameterCount() == 3
                        && m.getParameterTypes()[1] == RectF.class) gen = m;
            }
            if (gen == null) throw new NoSuchMethodException(METHOD);

            // The array element type: SpringParam(String key, float damping, float response, float impulse)
            final Class<?> param = gen.getReturnType().getComponentType();
            if (param == null) throw new NoSuchMethodException(METHOD + " doesn't return an array");
            make = param.getDeclaredConstructor(String.class, float.class, float.class, float.class);
            make.setAccessible(true);
            key = X.field(param, "key");
            damping = X.field(param, "damping");
            response = X.field(param, "response");
            impulse = X.field(param, "impulse");
            if (key == null || damping == null || response == null || impulse == null) {
                throw new NoSuchFieldException("SpringParam fields");
            }

            boolean ok = X.hook(gen, new X.Hook() {
                @Override
                public boolean skip(Object self) {
                    return !Conf.master || !Conf.motion;
                }

                @Override
                public void after(X.Call c) throws Throwable {
                    String t = ((Enum<?>) c.args[0]).name();
                    if (!"OPEN_FROM_HOME".equals(t) && !"CLOSE_TO_HOME".equals(t)) return;
                    Object out = adjust(param, (Object[]) c.result);
                    if (out != null) c.setResult(out);
                }
            });
            List<Executable> callers = Find.callers(cl, apk, gen, "home.springs.callers");
            int d = X.deopt(callers);
            Report.put("home.motion", ok ? "hooked, " + d + "/" + callers.size() + " callers deoptimized" : "hook failed");
        } catch (Throwable t) {
            Report.put("home.motion", "not found: " + t.getClass().getSimpleName());
            Report.error("motion install", t);
        } finally {
            Find.closeAll();
        }
    }

    private static Object adjust(Class<?> param, Object[] in) throws Exception {
        float s = Conf.speed, b = Conf.bounce;
        if (in == null || (s == 1f && b == 0f)) return null;
        Object out = Array.newInstance(param, in.length);
        for (int i = 0; i < in.length; i++) {
            Object sp = in[i];
            String k = (String) key.get(sp);
            float d = damping.getFloat(sp), r = response.getFloat(sp) / s;
            // Bounce only on position and size: a bouncing radius or alpha makes corners pulse.
            if (b > 0f && isGeometry(k)) d = Math.min(d, 1f - b);
            Array.set(out, i, make.newInstance(k, d, r, impulse.getFloat(sp)));
        }
        return out;
    }

    private static boolean isGeometry(String k) {
        return "centerX".equals(k) || "centerY".equals(k) || "Width".equals(k) || "Height".equals(k);
    }

    private MotionHook() {
    }
}
