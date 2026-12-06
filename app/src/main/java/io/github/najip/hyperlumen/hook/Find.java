package io.github.najip.hyperlumen.hook;

import android.content.pm.ApplicationInfo;

import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindClass;
import org.luckypray.dexkit.query.FindMethod;
import org.luckypray.dexkit.query.matchers.ClassMatcher;
import org.luckypray.dexkit.query.matchers.MethodMatcher;
import org.luckypray.dexkit.result.ClassData;
import org.luckypray.dexkit.result.ClassDataList;
import org.luckypray.dexkit.result.MethodData;
import org.luckypray.dexkit.result.MethodDataList;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * Finds HyperOS classes and methods that moved or got renamed, with DexKit.
 *
 * Normal path: the class is where we expect it, found by name, DexKit never starts.
 * Fallback: DexKit (native, multi-threaded) searches the APK by what the class contains
 * (method / field names), which survives package moves between ROM updates.
 * Results are cached in the hooked app's own cache dir, keyed by the APK's timestamp, so a
 * search only happens once per ROM/app update.
 *
 * Also used to find the callers of a hooked method so they can be deoptimized (see X.deopt).
 */
final class Find {
    /** Bump when a query changes, to drop old cache entries. */
    private static final int VERSION = 1;

    private static File cacheFile;
    private static final Properties CACHE = new Properties();
    private static final Map<String, DexKitBridge> BRIDGES = new HashMap<>();
    private static Boolean nativeOk;

    interface ClassQuery {
        ClassMatcher matcher();
    }

    static synchronized void init(ApplicationInfo ai) {
        if (cacheFile != null || ai == null || ai.dataDir == null) return;
        try {
            cacheFile = new File(ai.dataDir, "cache/hyperlumen-find.properties");
            if (cacheFile.exists()) {
                try (FileInputStream in = new FileInputStream(cacheFile)) {
                    CACHE.load(in);
                }
            }
        } catch (Throwable t) {
            Report.error("find cache", t);
        }
    }

    /**
     * The class called name, or, if it's gone, the class matching q in apk.
     * key is a short stable id for the cache (e.g. "notif.bg").
     */
    static synchronized Class<?> cls(ClassLoader cl, String apk, String name, String key, ClassQuery q) {
        Class<?> c = X.cls(name, cl);
        if (c != null || apk == null || q == null) return c;
        String ck = "c." + key + "@" + stamp(apk);
        String hit = CACHE.getProperty(ck);
        if (hit != null) {
            // Searched before and not there: don't start DexKit again on every start.
            if (hit.isEmpty()) return null;
            c = X.cls(hit, cl);
            if (c != null) {
                Report.put("find." + key, hit + " (cached)");
                return c;
            }
        }
        DexKitBridge b = bridge(apk);
        if (b == null) return null;
        try {
            long t0 = System.currentTimeMillis();
            ClassDataList r = b.findClass(FindClass.create().matcher(q.matcher()));
            if (r.size() == 1) {
                ClassData d = r.get(0);
                c = d.getInstance(cl);
                CACHE.setProperty(ck, d.getName());
                save();
                Report.put("find." + key, d.getName() + " (DexKit, " + (System.currentTimeMillis() - t0) + " ms)");
                return c;
            }
            Report.put("find." + key, "DexKit found " + r.size() + " matches, skipped");
            CACHE.setProperty(ck, "");
            save();
        } catch (Throwable t) {
            Report.error("find " + key, t);
        }
        return null;
    }

    /** Methods in apk that call target (so they can be deoptimized). Cached. */
    static synchronized List<Executable> callers(ClassLoader cl, String apk, Method target, String key) {
        List<Executable> out = new ArrayList<>();
        if (apk == null || target == null) return out;
        String ck = "m." + key + "@" + stamp(apk);
        String hit = CACHE.getProperty(ck);
        try {
            if (hit != null) {
                for (String desc : hit.split("\n")) {
                    if (desc.isEmpty()) continue;
                    Executable e = byDescriptor(cl, desc);
                    if (e != null) out.add(e);
                }
                return out;
            }
            DexKitBridge b = bridge(apk);
            if (b == null) return out;
            MethodDataList r = b.findMethod(FindMethod.create()
                    .matcher(MethodMatcher.create().addInvoke(MethodMatcher.create(target))));
            StringBuilder sb = new StringBuilder();
            for (MethodData d : r) {
                if (out.size() >= 64) break;           // a hot helper: deoptimizing hundreds would cost more
                try {
                    Executable e = d.isConstructor() ? d.getConstructorInstance(cl) : d.getMethodInstance(cl);
                    out.add(e);
                    sb.append(d.getDescriptor()).append('\n');
                } catch (Throwable one) {
                    // One caller that can't be loaded must not lose the rest (or the cache).
                }
            }
            CACHE.setProperty(ck, sb.toString());
            save();
        } catch (Throwable t) {
            Report.error("callers " + key, t);
        }
        return out;
    }

    /**
     * The methods named name, found by DexKit: declared on owner, or anywhere in the apk when
     * owner is null. For classes whose method list can't be read with reflection (listing it
     * resolves classes the ROM doesn't ship), and for finding out which class a method lives in.
     * Cached as "class|parameter types", so later starts resolve them with exact lookups.
     */
    static synchronized List<Method> methods(ClassLoader cl, String apk, Class<?> owner, String name, String key) {
        List<Method> out = new ArrayList<>();
        if (apk == null) return out;
        String ck = "n." + key + "@" + stamp(apk);
        String hit = CACHE.getProperty(ck);
        try {
            if (hit != null) {
                for (String line : hit.split("\n")) {
                    if (line.isEmpty() || line.equals("-")) continue;
                    int bar = line.indexOf('|');
                    Class<?> c = X.cls(line.substring(0, bar), cl);
                    Method m = c != null ? bySignature(cl, c, name, line.substring(bar + 1)) : null;
                    if (m != null) out.add(m);
                }
                return out;
            }
            DexKitBridge b = bridge(apk);
            if (b == null) return out;
            MethodMatcher matcher = MethodMatcher.create().name(name);
            if (owner != null) matcher.declaredClass(owner.getName());
            MethodDataList r = b.findMethod(FindMethod.create().matcher(matcher));
            StringBuilder sb = new StringBuilder();
            for (MethodData d : r) {
                if (out.size() >= 16) break;
                try {
                    out.add(d.getMethodInstance(cl));
                    StringBuilder line = new StringBuilder(d.getClassName()).append('|');
                    boolean first = true;
                    for (String t : d.getParamTypeNames()) {
                        if (!first) line.append(',');
                        first = false;
                        line.append(t);
                    }
                    sb.append(line).append('\n');
                } catch (Throwable one) {
                    // One overload that can't be loaded must not lose the rest (or the cache).
                }
            }
            CACHE.setProperty(ck, sb.length() > 0 ? sb.toString() : "-\n");
            save();
        } catch (Throwable t) {
            Report.error("methods " + key, t);
        }
        return out;
    }

    /** owner.name(types), types given as a comma list of class names. */
    private static Method bySignature(ClassLoader cl, Class<?> owner, String name, String csv) {
        try {
            String[] names = csv.isEmpty() ? new String[0] : csv.split(",");
            Class<?>[] types = new Class<?>[names.length];
            for (int i = 0; i < names.length; i++) {
                types[i] = typeOf(names[i].trim(), cl);
                if (types[i] == null) return null;
            }
            for (Class<?> k = owner; k != null; k = k.getSuperclass()) {
                try {
                    return k.getDeclaredMethod(name, types);
                } catch (NoSuchMethodException ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Class<?> typeOf(String n, ClassLoader cl) {
        switch (n) {
            case "boolean": return boolean.class;
            case "int": return int.class;
            case "long": return long.class;
            case "float": return float.class;
            case "double": return double.class;
            case "byte": return byte.class;
            case "short": return short.class;
            case "char": return char.class;
            default:
                if (n.endsWith("[]")) {
                    Class<?> base = typeOf(n.substring(0, n.length() - 2), cl);
                    return base == null ? null : java.lang.reflect.Array.newInstance(base, 0).getClass();
                }
                return X.cls(n, cl);
        }
    }

    /** Close DexKit once a process is done installing hooks (it holds the parsed dex in memory). */
    static synchronized void closeAll() {
        for (DexKitBridge b : BRIDGES.values()) {
            try {
                b.close();
            } catch (Throwable ignored) {
            }
        }
        BRIDGES.clear();
    }

    private static DexKitBridge bridge(String apk) {
        DexKitBridge b = BRIDGES.get(apk);
        if (b != null) return b;
        if (nativeOk == null) {
            try {
                System.loadLibrary("dexkit");
                nativeOk = true;
            } catch (Throwable t) {
                nativeOk = false;
                Report.error("dexkit native", t);
            }
        }
        if (!nativeOk) return null;
        try {
            b = DexKitBridge.create(apk);
            BRIDGES.put(apk, b);
            return b;
        } catch (Throwable t) {
            Report.error("dexkit open", t);
            return null;
        }
    }

    private static Executable byDescriptor(ClassLoader cl, String desc) {
        try {
            // Rebuild from the cached descriptor without starting DexKit:
            // "Lcom/x/Y;->name(Args)Ret"
            int arrow = desc.indexOf("->"), paren = desc.indexOf('(');
            String owner = desc.substring(1, arrow - 1).replace('/', '.');
            String name = desc.substring(arrow + 2, paren);
            Class<?> c = X.cls(owner, cl);
            if (c == null) return null;
            String sig = desc.substring(paren);
            if (name.equals("<init>")) {
                for (java.lang.reflect.Constructor<?> k : c.getDeclaredConstructors()) {
                    if (sig.startsWith(params(k.getParameterTypes()))) return k;
                }
            } else {
                for (Method m : c.getDeclaredMethods()) {
                    if (m.getName().equals(name) && sig.startsWith(params(m.getParameterTypes()))) return m;
                }
            }
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String params(Class<?>[] types) {
        StringBuilder sb = new StringBuilder("(");
        for (Class<?> t : types) sb.append(sig(t));
        return sb.append(')').toString();
    }

    private static String sig(Class<?> t) {
        if (t.isArray()) return t.getName().replace('.', '/');
        if (t == int.class) return "I";
        if (t == boolean.class) return "Z";
        if (t == float.class) return "F";
        if (t == long.class) return "J";
        if (t == double.class) return "D";
        if (t == byte.class) return "B";
        if (t == char.class) return "C";
        if (t == short.class) return "S";
        if (t == void.class) return "V";
        return "L" + t.getName().replace('.', '/') + ";";
    }

    private static String stamp(String apk) {
        return VERSION + ":" + new File(apk).lastModified();
    }

    private static void save() {
        if (cacheFile == null) return;
        try {
            File dir = cacheFile.getParentFile();
            if (dir != null && !dir.exists()) dir.mkdirs();
            try (FileOutputStream out = new FileOutputStream(cacheFile)) {
                CACHE.store(out, "HyperLumen DexKit results");
            }
        } catch (Throwable t) {
            Report.error("find cache save", t);
        }
    }

    private Find() {
    }
}
