package io.github.najip.hyperlumen.hook;

import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Locale;

/**
 * Notification shade: the round "clear all" button under the notifications becomes glass.
 *
 * Finding it is this class's whole job (making a solid round button glass is DiscButton's).
 * No class of it is named: when the shade has been pulled open, the shade's window is looked
 * at, first for the ids HyperOS has used for this button, then for what it looks like - a small
 * square, tappable view in the middle of the lower half of the screen. What was seen is written
 * to Diagnostics (shade.clear*), so a ROM that builds it differently can be added by name.
 */
final class ClearHook {
    private static final String[] IDS = {"dismiss_view", "clear_all_button", "clear_all", "dismiss_button",
            "btn_clear_all", "notification_clear_all"};
    private static final android.os.Handler MAIN = new android.os.Handler(android.os.Looper.getMainLooper());
    private static WeakReference<View> found;
    private static int tries;
    private static boolean pending;

    /** From NotifHook (main thread): the notification shade has just been pulled open. */
    static void shadeOpened() {
        if (!Conf.master || !Conf.notifClear || pending || tries >= 12) return;
        View v = found != null ? found.get() : null;
        if (v != null && v.isAttachedToWindow()) return;
        pending = true;
        // Once it has settled: the button fades in after the notifications.
        MAIN.postDelayed(() -> {
            pending = false;
            try {
                look();
            } catch (Throwable t) {
                Report.error("shade clear button", t);
            }
        }, 500);
    }

    private static void look() {
        View root = Backdrop.panelRoot();
        if (root == null || !root.isAttachedToWindow() || root.getWidth() <= 0) return;    // no glass drawn there yet
        if (Backdrop.onKeyguard(root)) return;      // the lock screen has no clear button
        tries++;
        float dp = root.getResources().getDisplayMetrics().density;
        String pkg = root.getContext().getPackageName();
        for (String id : IDS) {
            int res = root.getResources().getIdentifier(id, "id", pkg);
            View v = res != 0 ? root.findViewById(res) : null;
            View b = v != null ? button(v, dp, 0) : null;
            if (b != null) {
                take(b, "id " + id);
                return;
            }
        }
        ArrayList<View> seen = new ArrayList<>();
        scan(root, root, dp, 0, new int[]{0}, seen);
        View pick = null;
        StringBuilder what = new StringBuilder();
        for (View v : seen) {
            boolean named = named(v);
            if (named && pick == null) pick = v;
            if (what.length() < 340) what.append(describe(v, dp)).append(named ? " *" : "").append("; ");
        }
        if (pick == null && seen.size() == 1) pick = seen.get(0);
        Report.put("shade.clear_seen", seen.isEmpty() ? "nothing that looks like it (try " + tries + ")" : what.toString().trim());
        if (pick != null) take(pick, "its look");
    }

    private static void take(View v, String how) {
        found = new WeakReference<>(v);
        float dp = v.getResources().getDisplayMetrics().density;
        Report.put("shade.clear", describe(v, dp) + ", found by " + how);
        Report.event("shade: clear button found by " + how);
        DiscButton.attach(v, Highlight.CLEAR, "shade.clear_button");
    }

    /** v itself when it is button-sized, else the one button-sized view inside it. */
    private static View button(View v, float dp, int depth) {
        int w = v.getWidth(), h = v.getHeight();
        if (w >= 36 * dp && w <= 96 * dp && Math.abs(w - h) <= 10 * dp) return v;
        if (v instanceof ViewGroup && depth < 2) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View b = button(g.getChildAt(i), dp, depth + 1);
                if (b != null) return b;
            }
        }
        return null;
    }

    private static final int[] AT = new int[2];

    private static void scan(View root, View v, float dp, int depth, int[] count, ArrayList<View> out) {
        if (depth > 18 || ++count[0] > 4000 || v.getVisibility() != View.VISIBLE || v.getAlpha() < 0.4f) return;
        if (Highlight.tracked(v)) return;           // a glass piece already (control center): not it
        int w = v.getWidth(), h = v.getHeight();
        if (depth > 0 && w >= 40 * dp && w <= 90 * dp && Math.abs(w - h) <= 8 * dp
                && (v.isClickable() || v instanceof ImageView)) {
            v.getLocationInWindow(AT);
            float cx = (AT[0] + w / 2f) / root.getWidth(), cy = (AT[1] + h / 2f) / root.getHeight();
            if (cx > 0.42f && cx < 0.58f && cy > 0.5f && cy < 0.98f && out.size() < 6) {
                out.add(v);
                return;
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) scan(root, g.getChildAt(i), dp, depth + 1, count, out);
        }
    }

    private static boolean named(View v) {
        String n = (v.getClass().getName() + " " + Probe.idName(v)).toLowerCase(Locale.ROOT);
        return n.contains("dismiss") || n.contains("clear");
    }

    private static String describe(View v, float dp) {
        String id = Probe.idName(v);
        return v.getClass().getSimpleName() + (id != null ? "#" + id : "") + " " + Math.round(v.getWidth() / dp) + "x"
                + Math.round(v.getHeight() / dp) + "dp in "
                + (v.getParent() != null ? v.getParent().getClass().getSimpleName() : "?");
    }

    private ClearHook() {
    }
}
