package io.github.najip.hyperlumen.hook;

import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;

import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.Locale;

/**
 * Power menu: liquid glass on its sliders.
 *
 * The menu is built by HyperOS's plugin, and ROMs change it (HyperElite's has three sliders
 * where stock has one), so nothing here names its classes. Instead every window SystemUI opens
 * is looked at once: the one that carries power menu views is the menu, and the tall, narrow
 * views in it are the slider tracks. They become glass pieces like any other (Highlight.POWER):
 * the glass goes under the track, and the track's own fill is thinned by the Clarity setting.
 *
 * What was found is written to Diagnostics (power.*, with the menu's view tree), so a build
 * for a ROM whose menu is made differently can name the right views.
 */
final class PowerHook {
    private static boolean treeReported;
    private static final ArrayDeque<String> WINDOWS = new ArrayDeque<>();

    static void install() {
        try {
            Class<?> wm = Class.forName("android.view.WindowManagerImpl");
            Method add = wm.getDeclaredMethod("addView", View.class, ViewGroup.LayoutParams.class);
            boolean ok = X.hook(add, new X.Hook() {
                @Override
                public boolean skip(Object self) {
                    return !Conf.master || !Conf.power || X.offMain();
                }

                @Override
                public void after(X.Call c) {
                    if (c.thrown != null || !(c.args[0] instanceof View)) return;
                    String title = null;
                    if (c.args[1] instanceof WindowManager.LayoutParams) {
                        CharSequence t = ((WindowManager.LayoutParams) c.args[1]).getTitle();
                        if (t != null) title = t.toString();
                    }
                    if (title != null && everyday(title)) return;
                    look((View) c.args[0], title, 0);
                }
            });
            Report.put("power.watch", ok ? "ok" : "failed");
        } catch (Throwable t) {
            Report.error("power menu watch", t);
        }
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
        Report.put("power.menu", (title != null ? title : "?") + ": " + found[0] + " glass track(s) " + sizes.toString().trim());
        if (!treeReported && root.getWidth() > 0) {
            treeReported = true;
            Probe.tree(root, "power.tree", 6);
        }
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
