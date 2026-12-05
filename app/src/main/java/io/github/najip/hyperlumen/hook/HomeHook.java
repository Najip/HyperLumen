package io.github.najip.hyperlumen.hook;

import android.content.pm.ApplicationInfo;
import android.view.View;
import android.view.ViewGroup;

import org.luckypray.dexkit.query.matchers.ClassMatcher;
import org.luckypray.dexkit.query.matchers.MethodMatcher;

import java.lang.reflect.Method;

/**
 * Launcher (com.miui.home): glass on folder icons, a glass panel behind an opened folder's icons
 * and a floating glass bar behind the dock (HyperOS 3 draws neither of its own).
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
     * An opened folder. HyperOS 3 draws no panel behind its icons, and a first try at drawing one
     * (wrapped around the icons) came out as a full-screen outline that popped in and out with
     * no transition, so it is off again. What is left is the groundwork for doing it properly:
     * the first time a folder is shown, Diagnostics gets what the folder layer is made of and
     * where its icons are, which is what the panel's shape and timing have to come from.
     */
    private static void launcher(ClassLoader cl) {
        StringBuilder how = new StringBuilder();
        for (String n : new String[]{"com.miui.home.folder.FolderCling", "com.miui.home.launcher.FolderCling"}) {
            final Class<?> cling = X.cls(n, cl);
            if (cling == null) continue;
            Method built = X.method(cling, "onFinishInflate");
            if (built != null && X.hook(built, new X.Hook() {
                @Override
                public boolean skip(Object self) {
                    return treeReported || !cling.isInstance(self);     // the method may be View's own
                }

                @Override
                public void after(X.Call c) {
                    folderLayer((View) c.self);
                }
            })) how.append(cling.getName()).append(' ');
        }
        Report.put("home.folder_panel", how.length() > 0 ? "off; watching " + how.toString().trim() : "off; folder layer not found");
    }

    private static boolean treeReported;

    /** root = the layer an opened folder is shown in: describe it once, when a folder is showing. */
    private static void folderLayer(final View root) {
        root.getViewTreeObserver().addOnGlobalLayoutListener(new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
            @Override
            public void onGlobalLayout() {
                if (treeReported || root.getWidth() <= 0 || !root.isShown()) return;
                treeReported = true;
                try {
                    StringBuilder b = new StringBuilder();
                    describe(root, 0, b);
                    // Diagnostics lines are short: send it in pieces.
                    for (int i = 0, part = 1; i < b.length() && part <= 4; i += 380, part++) {
                        Report.put("home.folder_tree" + part, b.substring(i, Math.min(b.length(), i + 380)));
                    }
                } catch (Throwable t) {
                    Report.error("folder tree", t);
                }
            }
        });
    }

    /** For Diagnostics: what an opened folder is made of (class, place and size in dp, alpha, scale). */
    private static void describe(View v, int depth, StringBuilder b) {
        if (depth > 6 || b.length() > 1500) return;
        float dp = v.getResources().getDisplayMetrics().density;
        b.append(depth).append(':').append(v.getClass().getSimpleName()).append(' ')
                .append(Math.round(v.getLeft() / dp)).append(',').append(Math.round(v.getTop() / dp)).append(' ')
                .append(Math.round(v.getWidth() / dp)).append('x').append(Math.round(v.getHeight() / dp));
        if (v.getVisibility() != View.VISIBLE) b.append(" hidden");
        if (v.getAlpha() != 1f) b.append(" a").append(Math.round(v.getAlpha() * 100));
        if (v.getScaleX() != 1f) b.append(" s").append(Math.round(v.getScaleX() * 100));
        if (v.getTranslationX() != 0f || v.getTranslationY() != 0f) {
            b.append(" t").append(Math.round(v.getTranslationX() / dp)).append(',').append(Math.round(v.getTranslationY() / dp));
        }
        if (v.getBackground() != null) b.append(" bg=").append(v.getBackground().getClass().getSimpleName());
        b.append("; ");
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            // The first few children say what a container holds; a grid's other icons are the same.
            int shown = Math.min(g.getChildCount(), 4);
            for (int i = 0; i < shown; i++) describe(g.getChildAt(i), depth + 1, b);
            if (g.getChildCount() > shown) b.append("(+").append(g.getChildCount() - shown).append(" more) ");
        }
    }

    private HomeHook() {
    }
}
