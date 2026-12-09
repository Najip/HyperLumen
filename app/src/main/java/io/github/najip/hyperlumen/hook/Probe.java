package io.github.najip.hyperlumen.hook;

import android.view.View;
import android.view.ViewGroup;

/**
 * Diagnostics helpers: what a piece of screen is made of, in a few short lines.
 *
 * HyperLumen is written without the ROM's apps at hand, so when a new place gets glass, the
 * first build also writes down what it found there. The next build can then name things exactly.
 */
final class Probe {
    /** Writes root's view tree to Diagnostics as key1..keyN (class, id, place and size in dp). */
    static void tree(View root, String key, int parts) {
        try {
            StringBuilder b = new StringBuilder();
            describe(root, 0, b, parts * 380);
            for (int i = 0, part = 1; i < b.length() && part <= parts; i += 380, part++) {
                Report.put(key + part, b.substring(i, Math.min(b.length(), i + 380)));
            }
        } catch (Throwable t) {
            Report.error(key, t);
        }
    }

    private static void describe(View v, int depth, StringBuilder b, int limit) {
        if (depth > 8 || b.length() > limit) return;
        float dp = v.getResources().getDisplayMetrics().density;
        b.append(depth).append(':').append(v.getClass().getSimpleName());
        String id = idName(v);
        if (id != null) b.append('#').append(id);
        b.append(' ').append(Math.round(v.getLeft() / dp)).append(',').append(Math.round(v.getTop() / dp)).append(' ')
                .append(Math.round(v.getWidth() / dp)).append('x').append(Math.round(v.getHeight() / dp));
        if (v.getVisibility() != View.VISIBLE) b.append(" hidden");
        if (v.getAlpha() != 1f) b.append(" a").append(Math.round(v.getAlpha() * 100));
        if (v.getBackground() != null) b.append(" bg=").append(v.getBackground().getClass().getSimpleName());
        b.append("; ");
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            int shown = Math.min(g.getChildCount(), 6);
            for (int i = 0; i < shown; i++) describe(g.getChildAt(i), depth + 1, b, limit);
            if (g.getChildCount() > shown) b.append("(+").append(g.getChildCount() - shown).append(" more) ");
        }
    }

    static String idName(View v) {
        int id = v.getId();
        if (id == View.NO_ID || id == 0) return null;
        try {
            return v.getResources().getResourceEntryName(id);
        } catch (Throwable t) {
            return null;
        }
    }

    private Probe() {
    }
}
