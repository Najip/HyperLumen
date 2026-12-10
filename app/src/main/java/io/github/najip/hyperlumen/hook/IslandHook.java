package io.github.najip.hyperlumen.hook;

import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.WindowManager;

import java.util.Locale;

/**
 * HyperOS's island (the pill around the front camera, and the cards it expands into).
 *
 * It lives in its own SystemUI window ("DynamicIslandWindow"). Instead of depending on class
 * names that change between HyperOS builds, we catch that window when SystemUI adds it and give
 * a lit edge to its pieces: the outermost views with a background or a rounded clip that are
 * big enough to be a card, not an icon. Re-checked whenever the island changes its layout.
 *
 * Edge only, no glass fill: the island draws its own content (album art, title, the audio
 * visualizer) in its background layer, and a fill covered all of it.
 */
final class IslandHook {
    private static boolean reported;

    static void install() {
        try {
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
            int n = X.hookAll(wmg, "addView", new X.Hook() {
                @Override
                public void after(X.Call c) {
                    if (c.args.length < 2 || !(c.args[0] instanceof View) || !(c.args[1] instanceof WindowManager.LayoutParams)) return;
                    CharSequence title = ((WindowManager.LayoutParams) c.args[1]).getTitle();
                    if (title == null || !title.toString().toLowerCase(Locale.ROOT).contains("island")) return;
                    watch((View) c.args[0], title.toString());
                }
            });
            Report.put("island.hook", n > 0 ? "waiting for the island window" : "addView not found");
        } catch (Throwable t) {
            Report.error("island hook", t);
        }
    }

    private static void watch(final View root, String title) {
        Report.put("island.window", title);
        final Runnable scan = () -> {
            try {
                // Island edge switched off: nothing to find (looked at again when it's switched on).
                if (!Highlight.enabled(Highlight.ISLAND)) return;
                int[] found = {0};
                StringBuilder names = new StringBuilder();
                walk(root, root, found, names);
                if (!reported && found[0] > 0) {
                    reported = true;
                    Report.put("island.pieces", found[0] + ": " + names);
                }
            } catch (Throwable t) {
                Report.error("island scan", t);
            }
        };
        root.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
            @Override
            public void onGlobalLayout() {
                // The island animates through many layouts; one scan after it settles is enough.
                try {
                    root.removeCallbacks(scan);
                    root.postDelayed(scan, 120);
                } catch (Throwable t) {
                    Report.error("island layout", t);
                }
            }
        });
        root.post(scan);
        // Switched on later: a layout pass runs the scan above.
        final java.lang.ref.WeakReference<View> ref = new java.lang.ref.WeakReference<>(root);
        Conf.onChange(() -> {
            View r = ref.get();
            if (r != null && Highlight.enabled(Highlight.ISLAND)) r.requestLayout();
        });
    }

    private static void walk(View root, View v, int[] found, StringBuilder names) {
        if (v.getVisibility() != View.VISIBLE) return;
        float dp = v.getResources().getDisplayMetrics().density;
        int w = v.getWidth(), h = v.getHeight();
        boolean wholeWindow = w >= root.getWidth() * 0.98f && h >= root.getHeight() * 0.9f;
        boolean shaped = v.getBackground() != null || v.getClipToOutline();
        if (v != root && !wholeWindow && shaped && Math.min(w, h) >= 28 * dp) {
            if (!Highlight.tracked(v)) {
                Highlight.attach(v, Highlight.ISLAND);
                if (found[0] < 3) names.append(v.getClass().getSimpleName()).append(' ')
                        .append(Math.round(w / dp)).append('x').append(Math.round(h / dp)).append("dp ");
            }
            found[0]++;
            return;                 // outermost piece only: no glass inside glass
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) walk(root, g.getChildAt(i), found, names);
        }
    }

    private IslandHook() {
    }
}
