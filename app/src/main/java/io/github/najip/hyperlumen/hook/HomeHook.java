package io.github.najip.hyperlumen.hook;

import android.content.pm.ApplicationInfo;
import android.view.View;
import android.view.ViewGroup;

import org.luckypray.dexkit.query.matchers.ClassMatcher;
import org.luckypray.dexkit.query.matchers.MethodMatcher;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Launcher (com.miui.home): glass on folder icons, on an opened folder's panel, and a floating
 * glass bar behind the dock (HyperOS 3 draws none of its own).
 *
 * What is behind all of these is the wallpaper, so the glass uses the wallpaper picture
 * (Backdrop.wallpaperMode): nothing is captured.
 */
final class HomeHook {
    private static final String LAUNCHER = "com.miui.home.launcher.Launcher";

    static void install(ClassLoader cl, ApplicationInfo ai) {
        String apk = ai != null ? ai.sourceDir : null;
        folders(cl, apk);
        dock(cl);
        launcher(cl);
    }

    private static void folders(ClassLoader cl, String apk) {
        // The folder icon class has had two homes; the first also has a search by content behind it.
        Class<?>[] candidates = {
                Find.cls(cl, apk, "com.miui.home.folder.FolderIcon", "home.folder",
                        () -> ClassMatcher.create().addMethod(MethodMatcher.create().name("isFolderBlurSupported"))),
                X.cls("com.miui.home.launcher.FolderIcon", cl),
        };
        String why = "FolderIcon not found";
        for (final Class<?> folderIcon : candidates) {
            if (folderIcon == null) continue;
            final Method iconView = X.method(folderIcon, "getIconImageView");
            Method attached = X.method(folderIcon, "onAttachedToWindow");
            if (iconView == null || attached == null || attached.getDeclaringClass() == View.class) {
                why = "methods not found on " + folderIcon.getName();
                continue;
            }
            boolean ok = X.hook(attached, new X.Hook() {
                @Override
                public boolean skip(Object self) {
                    return !folderIcon.isInstance(self);   // the method may be shared with other icons
                }

                @Override
                public void after(X.Call c) throws Throwable {
                    Object iv = iconView.invoke(c.self);
                    if (iv instanceof View) Highlight.attach((View) iv, Highlight.FOLDER);
                }
            });
            if (ok) {
                Report.put("home.folder", "hooked " + folderIcon.getName());
                return;
            }
            why = "hook failed on " + folderIcon.getName();
        }
        Report.put("home.folder", why);
    }

    /** The dock class name has moved between launcher versions; try the known ones. */
    private static void dock(ClassLoader cl) {
        String[] names = {
                "com.miui.home.launcher.hotseats.HotSeats",
                "com.miui.home.launcher.Hotseat",
                "com.miui.home.launcher.hotseats.HotSeatsListContent",
        };
        for (String n : names) {
            Class<?> c = X.cls(n, cl);
            if (c == null) continue;
            try {
                Method m = c.getDeclaredMethod("onAttachedToWindow");
                boolean ok = X.hook(m, new X.Hook() {
                    @Override
                    public void after(X.Call call) {
                        attachDock((View) call.self);
                    }
                });
                if (ok) {
                    Report.put("home.dock_class", "hooked " + n);
                    return;
                }
            } catch (Throwable ignored) {
                // onAttachedToWindow not declared there; try the next name.
            }
        }
        Report.put("home.dock_class", "not found");
    }

    private static void attachDock(View dock) {
        if (dock == null || Highlight.tracked(dock)) return;
        Highlight.attach(dock, Highlight.DOCK);
        Report.put("home.dock", "glass bar on " + dock.getClass().getName());
    }

    /**
     * The launcher activity itself: it holds the dock (field mHotSeats, set up in setupViews) and
     * opens folders (openFolder; the opened folder lives in what getFolderCling returns).
     */
    private static void launcher(ClassLoader cl) {
        Class<?> launcher = X.cls(LAUNCHER, cl);
        if (launcher == null) {
            Report.put("home.launcher", "not found");
            return;
        }
        final Field hotSeats = X.field(launcher, "mHotSeats");
        int d = 0;
        if (hotSeats != null) {
            d = X.hookAllUp(launcher, "setupViews", new X.Hook() {
                @Override
                public void after(X.Call c) throws Throwable {
                    Object dock = hotSeats.get(c.self);
                    if (dock instanceof View) attachDock((View) dock);
                }
            });
        }
        final Method cling = X.method(launcher, "getFolderCling");
        int f = 0;
        if (cling != null) {
            f = X.hookAllUp(launcher, "openFolder", new X.Hook() {
                @Override
                public void after(X.Call c) throws Throwable {
                    Object root = cling.invoke(c.self);
                    if (root instanceof View) folderOpened((View) root);
                }
            });
        }
        Report.put("home.launcher", "dock hook " + d + (hotSeats != null ? "" : " (no mHotSeats)")
                + ", open-folder hook " + f + (cling != null ? "" : " (no getFolderCling)"));
    }

    private static boolean treeReported;

    /**
     * A folder was opened. Its panel is found by shape, not by class name (those differ between
     * launcher versions): the outermost views inside the folder layer that have a background or
     * a rounded clip and are big, but don't fill the whole layer. Looked at twice, since the
     * layer is laid out and animated in after openFolder returns.
     */
    private static void folderOpened(final View root) {
        final Runnable scan = () -> {
            try {
                if (!Highlight.enabled(Highlight.FOLDER)) return;
                int[] found = {0};
                walk(root, root, found);
                if (!treeReported && root.getWidth() > 0) {
                    treeReported = true;
                    StringBuilder b = new StringBuilder();
                    describe(root, 0, b);
                    Report.put("home.folder_tree", b.toString());
                    Report.put("home.folder_open", found[0] + " glass piece(s)");
                }
            } catch (Throwable t) {
                Report.error("folder scan", t);
            }
        };
        root.post(scan);
        root.postDelayed(scan, 300);
    }

    private static void walk(View root, View v, int[] found) {
        if (v.getVisibility() != View.VISIBLE) return;
        float dp = v.getResources().getDisplayMetrics().density;
        int w = v.getWidth(), h = v.getHeight();
        boolean wholeLayer = w >= root.getWidth() * 0.98f && h >= root.getHeight() * 0.9f;
        boolean shaped = v.getBackground() != null || v.getClipToOutline();
        if (v != root && !wholeLayer && shaped && Math.min(w, h) >= 120 * dp) {
            Highlight.attach(v, Highlight.FOLDER);
            found[0]++;
            return;                 // outermost piece only: no glass inside glass
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) walk(root, g.getChildAt(i), found);
        }
    }

    /** For Diagnostics: what an opened folder is made of (class, size in dp, background, tracked). */
    private static void describe(View v, int depth, StringBuilder b) {
        if (depth > 4 || b.length() > 380) return;
        float dp = v.getResources().getDisplayMetrics().density;
        b.append(depth).append(':').append(v.getClass().getSimpleName()).append(' ')
                .append(Math.round(v.getWidth() / dp)).append('x').append(Math.round(v.getHeight() / dp));
        if (v.getBackground() != null) b.append(" bg=").append(v.getBackground().getClass().getSimpleName());
        if (v.getClipToOutline()) b.append(" clip");
        if (Highlight.tracked(v)) b.append(" T");
        b.append("; ");
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount() && i < 6; i++) describe(g.getChildAt(i), depth + 1, b);
        }
    }

    private HomeHook() {
    }
}
