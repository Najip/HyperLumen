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
        launcher(cl, apk);
        DragGlass.install(cl);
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
     * An opened folder, like iOS: a glass panel wrapped around its icons. HyperOS 3 draws no
     * panel of its own there.
     *
     * The panel is drawn in the folder layer itself (FolderCling), behind everything in it, and
     * shaped around the icons inside FolderView (the layer is FolderCling > FitSystemWindowView
     * > FolderView, from this ROM's own folder tree in Diagnostics). The layer also holds the
     * copy of the folder's icon whose little previews fly out and back when a folder opens and
     * closes: the panel grows out of that icon and goes back into it, under the flying icons
     * (Highlight's panel section has the whole story).
     */
    private static void launcher(ClassLoader cl, String apk) {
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
            })) how.append(cling.getName()).append(' ');
            // The start of the closing animation, so the panel can leave with it. The name
            // differs between launcher versions; the first one that exists wins.
            for (String closer : new String[]{"closeFolder", "close", "startCloseFolderAnimation", "hideFolder", "onBackPressed"}) {
                int hooked = X.hookAllUp(cling, closer, new X.Hook() {
                    @Override
                    public void before(X.Call c) {
                        if (c.self instanceof View) Highlight.panelClosing((View) c.self);
                    }
                });
                if (hooked > 0) {
                    Report.put("home.folder_close", closer);
                    break;
                }
            }
        }
        Report.put("home.folder_panel", how.length() > 0 ? "watching " + how.toString().trim() : "folder layer not found");

        // The closing animation starts in Launcher.closeFolder (HyperCeiler hooks it there too).
        // Launcher's method list can't be read on this ROM (it names classes the ROM doesn't
        // ship), so each overload is looked up by its exact signature, walking the superclasses.
        // The folder layer itself comes from the inflate hook above (lastCling): this launcher
        // has no getFolderCling.
        Class<?> launcher = X.cls(LAUNCHER, cl);
        if (launcher == null) {
            Report.put("home.folder_close", "Launcher not found");
            return;
        }
        X.Hook closing = new X.Hook() {
            @Override
            public void before(X.Call c) {
                View layer = panelLayer();
                if (layer != null) Highlight.panelClosing(layer);
            }
        };
        int hooked = hookNamed(launcher, "closeFolder", closing, new Class<?>[][]{{boolean.class}, {},
                {boolean.class, boolean.class}, {boolean.class, boolean.class, boolean.class, boolean.class}});
        Report.put("home.folder_close", hooked > 0 ? "Launcher.closeFolder x" + hooked : "closeFolder not found");

        folderIconClass = X.cls("com.miui.home.folder.FolderIcon", cl) != null
                ? X.cls("com.miui.home.folder.FolderIcon", cl) : X.cls("com.miui.home.launcher.FolderIcon", cl);
        // And the opening, so the panel leaves the folder's icon with the icons' flight, not
        // after it (started at the grid's first draw, it arrived ~300 ms behind them).
        X.Hook opening = new X.Hook() {
            @Override
            public void before(X.Call c) {
                View layer = panelLayer();
                if (layer == null) return;
                // (openFolder names the folder's icon among its arguments on this launcher.)
                View icon = null;
                for (Object a : c.args) if (icon == null && folderIconClass != null && folderIconClass.isInstance(a)) icon = (View) a;
                Highlight.panelOpening(layer, icon);
            }
        };
        // The earliest signal of all: the tap on a folder icon reaches Launcher.onClick(View)
        // before any opening code runs. (Launcher.openFolder, HyperCeiler's hook, isn't on this
        // launcher version: DexKit found no such method on the class.)
        StringBuilder ways = new StringBuilder();
        final Class<?> folderIcon = folderIconClass;
        Method onClick = X.method(launcher, "onClick", View.class);
        if (folderIcon != null && onClick != null && X.hook(onClick, new X.Hook() {
            @Override
            public void before(X.Call c) {
                if (c.args.length == 1 && folderIcon.isInstance(c.args[0])) {
                    View layer = panelLayer();
                    if (layer != null) Highlight.panelOpening(layer, (View) c.args[0]);
                }
            }
        })) ways.append("onClick ");
        // And "openFolder" wherever it lives in this launcher (found once, cached by class and
        // parameter types), hooked too, and named in Diagnostics.
        for (Method m : Find.methods(cl, apk, null, "openFolder", "home.openFolder.any")) {
            if (!X.hook(m, opening)) continue;
            ways.append(m.getDeclaringClass().getSimpleName()).append(".openFolder(");
            for (Class<?> t : m.getParameterTypes()) ways.append(t.getSimpleName()).append(',');
            ways.append(") ");
        }
        Report.put("home.folder_open", ways.length() > 0 ? ways.toString().trim() : "no way in found");
    }

    private static Class<?> folderIconClass;
    private static boolean treeReported;
    private static boolean panelReported;
    /** The folder layer last seen (set when it is built): the close hook reads it. */
    private static java.lang.ref.WeakReference<View> lastCling;

    /** root = the layer an opened folder is shown in: the panel is drawn there, around FolderView's icons. */
    private static void folderLayer(final View root) {
        lastCling = new java.lang.ref.WeakReference<>(root);
        panelRef = null;
        root.post(() -> attachPanel(root));         // (it catches whatever it throws)
        // This listener hears every layout pass of the launcher's window, for as long as the
        // launcher lives: all it may cost is the few field reads at the top of attachPanel.
        // And before each of its frames: the panel is drawn in the layer, which isn't redrawn
        // when the folder inside it changes (Highlight.panelWatch looks, and says what it costs).
        root.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                try {
                    Highlight.panelWatch(root);
                } catch (Throwable t) {
                    Report.error("folder watch", t);
                }
                return true;
            }
        });
        root.getViewTreeObserver().addOnGlobalLayoutListener(new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
            @Override
            public void onGlobalLayout() {
                attachPanel(root);              // in case FolderView arrives after inflate
                if (treeReported) return;
                try {
                    if (root.getWidth() <= 0 || !root.isShown()) return;
                    treeReported = true;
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

    /** The FolderView the panel is shaped around, while it is still part of its layer. */
    private static java.lang.ref.WeakReference<View> panelRef;

    private static void attachPanel(View root) {
        try {
            View had = panelRef != null ? panelRef.get() : null;
            if (had != null && had.isAttachedToWindow() && had.getRootView() == root.getRootView()) return;
            View fv = byClassName(root, "FolderView", 0);
            if (fv == null || fv == root) return;
            panelRef = new java.lang.ref.WeakReference<>(fv);
            Highlight.attachPanel(root, fv);
            if (!panelReported) {
                panelReported = true;
                Report.put("home.folder_panel", "panel in " + root.getClass().getName() + ", around the icons of " + fv.getClass().getName());
            }
        } catch (Throwable t) {
            Report.error("folder panel", t);
        }
    }

    /** The folder layer last seen (the view the panel is drawn in), or null. */
    private static View panelLayer() {
        View root = lastCling != null ? lastCling.get() : null;
        return root != null && root.isAttachedToWindow() ? root : null;
    }

    /** Hook every given overload of name on c (or a superclass); exact lookups, no method listing. */
    private static int hookNamed(Class<?> c, String name, X.Hook h, Class<?>[][] signatures) {
        int hooked = 0;
        for (Class<?>[] args : signatures) {
            Method m = null;
            for (Class<?> k = c; k != null && m == null && !k.getName().startsWith("android."); k = k.getSuperclass()) {
                m = X.method(k, name, args);
            }
            if (m != null && X.hook(m, h)) hooked++;
        }
        return hooked;
    }

    /** The first view under v whose class (or a superclass) is named like simple, a few levels deep. */
    private static View byClassName(View v, String simple, int depth) {
        for (Class<?> c = v.getClass(); c != null && c != View.class; c = c.getSuperclass()) {
            // (Not getSimpleName: that is worked out afresh on every call, and this is asked of
            // every view of a layer. The name ends in ".FolderView" or "$FolderView".)
            String n = c.getName();
            int at = n.length() - simple.length();
            if (at >= 0 && n.endsWith(simple) && (at == 0 || n.charAt(at - 1) == '.' || n.charAt(at - 1) == '$')) return v;
        }
        if (v instanceof ViewGroup && depth < 3) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View f = byClassName(g.getChildAt(i), simple, depth + 1);
                if (f != null) return f;
            }
        }
        return null;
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
