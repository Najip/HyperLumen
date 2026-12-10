package io.github.najip.hyperlumen.hook;

import android.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import io.github.libxposed.api.XposedInterface;

/**
 * Small layer over the modern Xposed API (libxposed, LSPosed API 101+).
 *
 * libxposed hooks are "interceptors": we get the call (chain), decide whether the original runs
 * (chain.proceed) and return its result. Most of our hooks just want "after the method ran",
 * so Hook offers before/after on top of that, plus a cheap skip() checked before anything is
 * allocated, for hooks on methods that run very often (e.g. View.dispatchTouchEvent).
 *
 * A failing before/after is logged and ignored: the original method always behaves as stock.
 * A hook that fails over and over is switched off altogether (see Breaker), and everything we
 * hand to the system to run later goes through guard(): whatever goes wrong in our code, the
 * app we live in (System UI, the launcher) must never crash or slow down because of it.
 */
final class X {
    static XposedInterface x;

    /**
     * One hook's record of failures. A hook on a method that runs every frame, failing every
     * time, would throw and catch thousands of exceptions a second (each costs far more than
     * the hook itself) and leave its feature half-applied. So after 30 failures within 10
     * seconds the hook is switched off for the rest of the process: the method runs as stock
     * again, at full speed. A rare failure now and then never adds up to that.
     */
    private static final class Breaker {
        private long since;
        private int count;
        volatile boolean off;

        void failed(Executable m) {
            long now = android.os.SystemClock.uptimeMillis();
            if (now - since > 10_000) {
                since = now;
                count = 0;
            }
            if (++count < 30 || off) return;
            off = true;
            Report.error("hook switched off after repeated errors: " + m.getDeclaringClass().getSimpleName()
                    + "." + m.getName(), new IllegalStateException("30 failures within 10 s"));
        }
    }

    /**
     * r, wrapped so that nothing it throws reaches the app we run in. For everything that is
     * not called from inside a hook: posted work, listeners, frame and sensor callbacks. An
     * exception there would otherwise end the whole process. Logged once per place.
     */
    static Runnable guard(final String where, final Runnable r) {
        return () -> {
            try {
                r.run();
            } catch (Throwable t) {
                Report.error(where, t);
            }
        };
    }

    /** One intercepted call. */
    static final class Call {
        final Object self;
        final Object[] args;
        Object result;
        Throwable thrown;
        boolean returnEarly;

        Call(Object self, Object[] args) {
            this.self = self;
            this.args = args;
        }

        /** In before(): skip the original and return r. In after(): replace the result. */
        void setResult(Object r) {
            result = r;
            thrown = null;
            returnEarly = true;
        }
    }

    interface Hook {
        /** Fast filter: true = run the original untouched (no allocation). */
        default boolean skip(Object self) {
            return false;
        }

        default void before(Call c) throws Throwable {
        }

        default void after(Call c) throws Throwable {
        }
    }

    static boolean hook(Executable m, final Hook h) {
        // An interface's or abstract class's method has no code to hook (a search by name finds
        // those too): not an error, just not it.
        if (m == null || java.lang.reflect.Modifier.isAbstract(m.getModifiers())) return false;
        final Breaker breaker = new Breaker();
        try {
            x.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
                    .intercept(chain -> {
                        if (breaker.off) return chain.proceed();
                        try {
                            if (h.skip(chain.getThisObject())) return chain.proceed();
                        } catch (Throwable ignored) {
                            // A broken filter must not break the app: fall through to the full path.
                        }
                        Call c = new Call(chain.getThisObject(), chain.getArgs().toArray());
                        try {
                            h.before(c);
                        } catch (Throwable t) {
                            Report.error("before " + m.getName(), t);
                            breaker.failed(m);
                            c.returnEarly = false;
                            c.result = null;
                            c.thrown = null;
                        }
                        if (!c.returnEarly) {
                            try {
                                c.result = chain.proceed(c.args);
                            } catch (Throwable t) {
                                c.thrown = t;
                            }
                        }
                        Object keep = c.result;
                        Throwable keepT = c.thrown;
                        try {
                            h.after(c);
                        } catch (Throwable t) {
                            Report.error("after " + m.getName(), t);
                            breaker.failed(m);
                            c.result = keep;
                            c.thrown = keepT;
                        }
                        if (c.thrown != null) throw c.thrown;
                        return c.result;
                    });
            return true;
        } catch (Throwable t) {
            Report.error("hook " + m.getDeclaringClass().getSimpleName() + "." + m.getName(), t);
            return false;
        }
    }

    /** Hooks every method called name declared on c (any parameters). Returns how many. */
    static int hookAll(Class<?> c, String name, Hook h) {
        int n = 0;
        Method[] all;
        try {
            all = c.getDeclaredMethods();
        } catch (Throwable t) {
            // Listing every method resolves every class they mention; one that this ROM doesn't
            // ship (the launcher's Launcher class has some) makes the whole list fail.
            Report.error("methods of " + c.getSimpleName(), t);
            return 0;
        }
        for (Method m : all) {
            if (m.getName().equals(name) && hook(m, h)) n++;
        }
        return n;
    }

    /**
     * Like hookAll, but also looks in the superclasses (app classes only, never the framework):
     * for methods a ROM may have moved into a base class.
     */
    static int hookAllUp(Class<?> c, String name, Hook h) {
        for (; c != null; c = c.getSuperclass()) {
            String n = c.getName();
            if (n.startsWith("android.") || n.startsWith("androidx.") || n.startsWith("java.")) break;
            int found = hookAll(c, name, h);
            if (found > 0) return found;
        }
        return 0;
    }

    static int hookCtors(Class<?> c, Hook h) {
        int n = 0;
        for (Constructor<?> k : c.getDeclaredConstructors()) if (hook(k, h)) n++;
        return n;
    }

    /** Method declared on c or a superclass, made accessible; null if none. */
    static Method method(Class<?> c, String name, Class<?>... args) {
        for (; c != null; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name, args);
                m.setAccessible(true);
                return m;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    static Field field(Class<?> c, String name) {
        for (; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    static Class<?> cls(String name, ClassLoader cl) {
        try {
            return Class.forName(name, false, cl);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * ART may inline a small method into its callers; a hook on it then never runs from there.
     * Deoptimizing the callers makes them call the real (hooked) method again.
     */
    static int deopt(List<? extends Executable> callers) {
        int n = 0;
        for (Executable e : callers) {
            try {
                if (x.deoptimize(e)) n++;
            } catch (Throwable ignored) {
            }
        }
        return n;
    }

    static int deoptAll(Class<?> c) {
        List<Executable> all = new ArrayList<>();
        for (Method m : c.getDeclaredMethods()) all.add(m);
        return deopt(all);
    }

    /**
     * Not on the main thread. Our view maps are plain (not thread-safe) and only ever touched on
     * the main thread; hooks on framework methods that another thread may call (a view inflated
     * in the background) check this first and step aside.
     */
    static boolean offMain() {
        return android.os.Looper.myLooper() != android.os.Looper.getMainLooper();
    }

    static void log(String msg) {
        if (x != null) x.log(Log.INFO, "HyperLumen", msg);
    }

    static void log(String msg, Throwable t) {
        if (x != null) x.log(Log.ERROR, "HyperLumen", msg, t);
    }

    private X() {
    }
}
