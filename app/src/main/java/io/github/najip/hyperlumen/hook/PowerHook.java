package io.github.najip.hyperlumen.hook;

import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.Locale;

/**
 * Power menu: liquid glass on its sliders.
 *
 * The menu is built by HyperOS's plugin, and ROMs change it (HyperElite's has three sliders
 * where stock has one). So it is recognised as a window, not by its code: every window SystemUI
 * opens is looked at just before it appears, and the one titled or built like the power menu
 * (MiuiGlobalActionsDialog) is it. Its SliderView tracks become glass pieces like any other
 * (Highlight.POWER): the glass goes under the track and crossfades with the track's own fill
 * as the menu opens and closes. A menu with no SliderView gets its tracks picked by shape
 * (tall, narrow) once it has been laid out.
 *
 * What was found, and how long the glass took to appear, is written to Diagnostics (power.*).
 */
final class PowerHook {
    private static boolean treeReported;
    private static final ArrayDeque<String> WINDOWS = new ArrayDeque<>();
    /** The menu being opened right now, and when: for the timing lines in Diagnostics. */
    private static WeakReference<View> menuRef;
    private static long addedAt, glassAt;
    private static int byClass;

    static void install() {
        try {
            Class<?> wm = Class.forName("android.view.WindowManagerImpl");
            Method add = wm.getDeclaredMethod("addView", View.class, ViewGroup.LayoutParams.class);
            boolean ok = X.hook(add, new X.Hook() {
                @Override
                public boolean skip(Object self) {
                    return !Conf.master || !Conf.power || X.offMain();
                }

                // Before the window is on screen: its content is already built (a dialog fills
                // itself before it shows). Asking for the picture and marking the tracks here,
                // instead of after its first frames, is what lets the glass open with the menu.
                @Override
                public void before(X.Call c) {
                    menuRef = null;
                    if (!(c.args[0] instanceof View)) return;
                    View root = (View) c.args[0];
                    String title = title(c.args[1]);
                    if (title != null && everyday(title)) return;
                    if (!marker(title != null ? title.toLowerCase(Locale.ROOT) : "") && !hasPowerView(root, 0, new int[]{0})) return;
                    menuRef = new WeakReference<>(root);
                    addedAt = android.os.SystemClock.uptimeMillis();
                    glassAt = 0;
                    Backdrop.prepare(root, title);
                    int[] found = {0};
                    sliders(root, 0, found);
                    byClass = found[0];
                    Report.event("power: menu opening (" + byClass + " slider(s) by name)");
                }

                @Override
                public void after(X.Call c) {
                    if (c.thrown != null || !(c.args[0] instanceof View)) return;
                    View root = (View) c.args[0];
                    String title = title(c.args[1]);
                    if (title != null && everyday(title)) return;
                    boolean menu = menuRef != null && menuRef.get() == root;
                    // No slider by name (another ROM's menu, or not the menu at all): by shape,
                    // once the window has been laid out.
                    if (!menu || byClass == 0) look(root, title, 0);
                    if (menu) {
                        Report.put("power.menu", (title != null ? title : "?") + ": " + byClass + " slider(s) found by name");
                        if (!treeReported) describeLater(root);
                    }
                }
            });
            Report.put("power.watch", ok ? "ok" : "failed");
        } catch (Throwable t) {
            Report.error("power menu watch", t);
        }
    }

    /** From Highlight: a slider's glass was drawn. The first time after the menu opened is timed. */
    static void glassDrawn() {
        if (addedAt == 0 || glassAt != 0) return;
        glassAt = android.os.SystemClock.uptimeMillis();
        Report.put("power.glass_after", (glassAt - addedAt) + " ms after the menu was added");
        Report.event("power: glass first drawn, +" + (glassAt - addedAt) + " ms");
    }

    private static String title(Object params) {
        if (!(params instanceof WindowManager.LayoutParams)) return null;
        CharSequence t = ((WindowManager.LayoutParams) params).getTitle();
        return t != null ? t.toString() : null;
    }

    /** HyperOS's slider class, whatever package this ROM keeps it in. */
    private static void sliders(View v, int depth, int[] found) {
        if (depth > 12) return;
        if (v.getClass().getSimpleName().equals("SliderView")) {
            Highlight.attachOnce(v, Highlight.POWER);
            found[0]++;
            return;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) sliders(g.getChildAt(i), depth + 1, found);
        }
    }

    /** The menu's view tree, once, after its opening animation (sizes are final then). */
    private static void describeLater(final View root) {
        treeReported = true;
        root.postDelayed(X.guard("power menu tree", () -> {
            if (root.isAttachedToWindow() && root.getWidth() > 0) Probe.tree(root, "power.tree", 6);
            else treeReported = false;
        }), 900);
    }

    /** Windows that are there all day and are certainly not the power menu. */
    private static boolean everyday(String title) {
        return title.startsWith("NotificationShade") || title.startsWith("StatusBar") || title.startsWith("NavigationBar")
                || title.startsWith("ScreenDecor") || title.startsWith("Volume") || title.startsWith("Toast")
                || title.contains("Island") || title.contains("HomeHandle") || title.contains("EdgeBack");
    }

    private static void look(final View root, final String title, final int attempt) {
        // After the window's first layout: sizes are what tell a slider's track from the rest.
        root.postDelayed(() -> {
            try {
                scan(root, title, attempt);
            } catch (Throwable t) {
                Report.error("power menu scan", t);
            }
        }, attempt == 0 ? 80 : 400);
    }

    private static void scan(View root, String title, int attempt) {
        if (!root.isAttachedToWindow()) return;
        String t = title != null ? title.toLowerCase(Locale.ROOT) : "";
        boolean power = marker(t) || hasPowerView(root, 0, new int[]{0});
        if (!power) {
            // Not recognised: remember what opened, so a menu built from other parts can be found.
            if (attempt == 0) {
                String line = (title != null ? title : "?") + "=" + firstChild(root);
                if (!WINDOWS.contains(line)) {
                    WINDOWS.addLast(line);
                    if (WINDOWS.size() > 6) WINDOWS.removeFirst();
                    Report.put("power.other_windows", WINDOWS.toString());
                }
            }
            return;
        }
        float dp = root.getResources().getDisplayMetrics().density;
        int[] found = {0};
        StringBuilder sizes = new StringBuilder();
        tracks(root, dp, 0, found, sizes);
        Report.put("power.menu", (title != null ? title : "?") + ": " + found[0] + " track(s) found by shape "
                + sizes.toString().trim());
        if (!treeReported) describeLater(root);
        if (found[0] == 0 && attempt < 2) look(root, title, attempt + 1);
    }

    private static boolean marker(String lower) {
        return lower.contains("globalaction") || lower.contains("powermenu") || lower.contains("shutdown")
                || lower.contains("power_menu") || lower.contains("actionsdialog");
    }

    private static boolean hasPowerView(View v, int depth, int[] seen) {
        if (++seen[0] > 300 || depth > 10) return false;
        if (marker(v.getClass().getName().toLowerCase(Locale.ROOT))) return true;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) if (hasPowerView(g.getChildAt(i), depth + 1, seen)) return true;
        }
        return false;
    }

    /**
     * A slider's track: tall, narrow, big enough to be dragged along. Where such views sit
     * inside each other (a column holding a label, the track and another label), only the
     * innermost one is the track. Returns whether v or anything in it was one.
     */
    private static boolean tracks(View v, float dp, int depth, int[] found, StringBuilder sizes) {
        if (depth > 12 || v.getVisibility() != View.VISIBLE) return false;
        boolean inside = false;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) inside |= tracks(g.getChildAt(i), dp, depth + 1, found, sizes);
        }
        if (inside) return true;
        int w = v.getWidth(), h = v.getHeight();
        if (depth == 0 || w < 44 * dp || w > 160 * dp || h < 150 * dp || h < 2f * w) return false;
        Highlight.attachOnce(v, Highlight.POWER);
        found[0]++;
        if (sizes.length() < 160) {
            sizes.append(v.getClass().getSimpleName()).append(' ').append(Math.round(w / dp)).append('x')
                    .append(Math.round(h / dp)).append(v.getBackground() != null ? " bg " : " nobg ");
        }
        return true;
    }

    private static String firstChild(View root) {
        View v = root;
        for (int i = 0; i < 4 && v instanceof ViewGroup && ((ViewGroup) v).getChildCount() > 0; i++) {
            v = ((ViewGroup) v).getChildAt(0);
            String n = v.getClass().getName();
            if (!n.startsWith("android.") && !n.startsWith("com.android.internal.")) return v.getClass().getSimpleName();
        }
        return v.getClass().getSimpleName();
    }

    private PowerHook() {
    }
}
