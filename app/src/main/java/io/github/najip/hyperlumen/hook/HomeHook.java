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
     * An opened folder. HyperOS 3 draws no panel behind its icons; ours is a glass panel that
     * wraps them (Highlight.PANEL works out its shape from the icons each time it draws, so all
     * that's needed here is to find the view the opened folder lives in).
     *
     * Two ways in, whichever this launcher has: the folder layer itself as it is built
     * (FolderCling, under either of its two package names), and the launcher opening a folder
     * (openFolder; the layer is what getFolderCling returns). Methods are looked up one by one by
     * their exact signature: listing all of Launcher's methods fails on this ROM, because some
     * mention classes it doesn't ship.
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
                    return !cling.isInstance(self);     // the method may be View's own
                }

                @Override
                public void after(X.Call c) {
                    folderLayer((View) c.self);
                }
            })) how.append("layer ").append(cling.getSimpleName()).append("; ");
        }
        Class<?> launcher = X.cls(LAUNCHER, cl);
        Class<?> info = X.cls("com.miui.home.launcher.FolderInfo", cl);
        if (launcher != null && info != null) {
            Method open = X.method(launcher, "openFolder", info, View.class);
            final Method cling = X.method(launcher, "getFolderCling");
            if (open != null && cling != null && X.hook(open, new X.Hook() {
                @Override
                public void after(X.Call c) throws Throwable {
                    Object root = cling.invoke(c.self);
                    if (root instanceof View) folderLayer((View) root);
                }
            })) how.append("openFolder; ");
        }
        Report.put("home.folder_panel", how.length() > 0 ? how.toString().trim() : "no way in found");
    }

    private static boolean treeReported;

    /** root = the layer an opened folder is shown in. Its panel goes on the folder view inside it. */
    private static void folderLayer(final View root) {
        final Runnable attach = () -> {
            try {
                View host = folderView(root, 0);
                Highlight.attach(host != null ? host : root, Highlight.PANEL);
                if (!treeReported && root.getWidth() > 0 && root.isShown()) {
                    treeReported = true;
                    StringBuilder b = new StringBuilder();
                    describe(root, 0, b);
                    Report.put("home.folder_tree", b.toString());
                }
            } catch (Throwable t) {
                Report.error("folder panel", t);
            }
        };
        root.post(attach);
        root.postDelayed(attach, 400);       // again once it is laid out and showing (for the report)
    }

    /** The launcher's Folder view inside the layer (class ...Folder, or a subclass of it). */
    private static View folderView(View v, int depth) {
        for (Class<?> c = v.getClass(); c != null && c != View.class; c = c.getSuperclass()) {
            if (c.getName().endsWith(".Folder")) return v;
        }
        if (v instanceof ViewGroup && depth < 3) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View f = folderView(g.getChildAt(i), depth + 1);
                if (f != null) return f;
            }
        }
        return null;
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
