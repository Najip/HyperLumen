package io.github.najip.hyperlumen.hook;

import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.widget.ImageView;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * A round button that paints its own solid disc with a glyph on it, turned into glass: the
 * "clear all" buttons of recents (launcher) and of the notification shade (SystemUI).
 *
 * The glass goes under the button like under any other piece. Two things are then measured
 * from the button itself (it is drawn once into a picture of its own), so a light theme, a
 * dark theme, or a ROM's own shapes and colours all work without naming any of them:
 *
 *  - Where its disc is. A button's view is often a touch target much bigger than the disc
 *    drawn in it (recents: about 108 dp around a 63 dp disc); glass over the whole view was
 *    a huge lens with the button floating in it. The glass is exactly the disc.
 *  - Which colour is the disc and which the glyph. The disc's colour is then made see-through
 *    and the glyph kept, wherever the disc is painted: in the view's background (a colour
 *    filter while it draws), in the view's own onDraw (its drawing goes through a filtered
 *    layer), or in an ImageView's picture (the ImageView's own colour filter).
 *
 * A button whose disc is already see-through, or whose colours can't be told apart, keeps its
 * own look with the glass under it.
 */
final class DiscButton {
    private static final class State {
        final String key;                   // its Diagnostics line
        final boolean ownDraw;              // its class has an onDraw of its own (hooked)
        // 0 leave the colours alone, 1 keep the light parts, 2 keep the dark parts; -1 not measured
        int mode = -1, w, h, fails;
        boolean night, posted, inBackground, imageKeyed;
        long sampledAt;
        final RectF disc = new RectF();
        ColorFilter imageOld;

        State(String key, boolean ownDraw) {
            this.key = key;
            this.ownDraw = ownDraw;
        }
    }

    private static final Map<View, State> STATES = new WeakHashMap<>();
    private static final java.util.Set<Class<?>> HOOKED = new java.util.HashSet<>();
    private static boolean sampling, listening;
    private static int saved;

    // Alpha from brightness; colours stay. Light kept: a white glyph stays solid, a dark disc goes.
    private static final ColorFilter LIGHT = new ColorMatrixColorFilter(new ColorMatrix(new float[]{
            1, 0, 0, 0, 0,
            0, 1, 0, 0, 0,
            0, 0, 1, 0, 0,
            0.72f, 1.41f, 0.27f, 1f, -484f}));
    // Dark kept: a dark glyph stays solid, a light disc goes.
    private static final ColorFilter DARK = new ColorMatrixColorFilter(new ColorMatrix(new float[]{
            1, 0, 0, 0, 0,
            0, 1, 0, 0, 0,
            0, 0, 1, 0, 0,
            -0.72f, -1.41f, -0.27f, 1.5f, 0f}));
    private static final Paint KEEP_LIGHT = new Paint(), KEEP_DARK = new Paint();

    static {
        KEEP_LIGHT.setColorFilter(LIGHT);
        KEEP_DARK.setColorFilter(DARK);
    }

    /** Main thread. v becomes a glass piece of the given Highlight kind; key names its Diagnostics line. */
    static void attach(View v, int kind, String key) {
        if (v == null || STATES.containsKey(v)) return;
        String how = hookDrawing(v.getClass());
        STATES.put(v, new State(key, how != null));
        Highlight.attach(v, kind);
        Report.put(key + "_view", v.getClass().getName() + ", "
                + (how != null ? "own drawing filtered in " + how : v instanceof ImageView
                ? "an ImageView: picture filtered" : "draws through the framework: only its background can be filtered"));
        if (!listening) {
            listening = true;
            Conf.onChange(DiscButton::settingsChanged);
        }
    }

    static boolean has(View v) {
        return v != null && STATES.containsKey(v);
    }

    /** For Highlight: box = the button's disc. False until it has been measured (no glass yet). */
    static boolean disc(View v, RectF box) {
        State s = STATES.get(v);
        if (s == null) return true;             // not one of ours: the whole view
        if (!measured(v, s)) return false;
        box.set(s.disc);
        return true;
    }

    /** For Highlight: the filter for the view's background while it is drawn on glass, or null. */
    static ColorFilter backgroundKey(View v) {
        State s = STATES.get(v);
        if (s == null || !measured(v, s) || s.mode == 0 || !s.inBackground) return null;
        return s.mode == 1 ? LIGHT : DARK;
    }

    /** Wraps the button's own drawing: the first onDraw one of its (non-framework) classes declares. */
    private static String hookDrawing(Class<?> cls) {
        for (Class<?> k = cls; k != null; k = k.getSuperclass()) {
            String n = k.getName();
            if (n.startsWith("android.") || n.startsWith("androidx.") || n.startsWith("com.android.internal.")) break;
            Method m;
            try {
                m = k.getDeclaredMethod("onDraw", Canvas.class);
            } catch (Throwable none) {
                continue;
            }
            if (!HOOKED.add(k)) return k.getSimpleName();
            m.setAccessible(true);
            boolean ok = X.hook(m, new X.Hook() {
                @Override
                public boolean skip(Object self) {
                    return sampling || X.offMain() || !Conf.master || STATES.isEmpty() || !STATES.containsKey(self);
                }

                @Override
                public void before(X.Call c) {
                    saved = 0;
                    if (c.args.length != 1 || !(c.args[0] instanceof Canvas)) return;
                    Canvas cv = (Canvas) c.args[0];
                    View v = (View) c.self;
                    State s = STATES.get(v);
                    if (s == null || !cv.isHardwareAccelerated() || !Highlight.onGlass(v) || !measured(v, s) || s.mode == 0) return;
                    float x = v.getScrollX(), y = v.getScrollY();
                    saved = cv.saveLayer(x, y, x + v.getWidth(), y + v.getHeight(), s.mode == 1 ? KEEP_LIGHT : KEEP_DARK);
                }

                @Override
                public void after(X.Call c) {
                    if (saved == 0) return;
                    ((Canvas) c.args[0]).restoreToCount(saved);
                    saved = 0;
                }
            });
            if (!ok) HOOKED.remove(k);
            return ok ? k.getSimpleName() : null;
        }
        return null;
    }

    /** Measured for the button's present size and theme? If not, asks for it (outside the draw pass). */
    private static boolean measured(final View v, final State s) {
        boolean night = (v.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        if (s.mode >= 0 && s.w == v.getWidth() && s.h == v.getHeight() && s.night == night) return true;
        // Drawing a view from inside its own draw is asking for trouble: measure right after.
        // Not more than twice a second: a button that is still fading in measures as nothing.
        long now = android.os.SystemClock.uptimeMillis();
        if (!sampling && !s.posted && now - s.sampledAt > 500) {
            s.posted = true;
            v.post(X.guard("button measure", () -> {
                s.posted = false;
                s.sampledAt = android.os.SystemClock.uptimeMillis();
                try {
                    sample(v, s);
                } catch (Throwable t) {
                    // E.g. a picture that can only be drawn by the GPU: it can't be measured.
                    Report.error("button measure " + s.key, t);
                    if (++s.fails >= 3) plain(v, s, "can't be drawn for measuring");
                }
                v.invalidate();
            }));
        }
        return false;
    }

    private static void sample(View v, State s) {
        int w = v.getWidth(), h = v.getHeight();
        if (w <= 0 || h <= 0 || !v.isShown()) return;
        float dp = v.getResources().getDisplayMetrics().density;
        unkeyImage(v, s);                       // measure the button as HyperOS draws it
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        sampling = true;
        try {
            v.draw(c);
        } finally {
            sampling = false;
        }
        // The disc: from the middle outwards, as far as the button is solid.
        int cx = w / 2, cy = h / 2;
        int l = cx, r = cx, t = cy, bt = cy;
        if ((b.getPixel(cx, cy) >>> 24) >= 96) {
            while (l > 0 && (b.getPixel(l - 1, cy) >>> 24) >= 96) l--;
            while (r < w - 1 && (b.getPixel(r + 1, cy) >>> 24) >= 96) r++;
            while (t > 0 && (b.getPixel(cx, t - 1) >>> 24) >= 96) t--;
            while (bt < h - 1 && (b.getPixel(cx, bt + 1) >>> 24) >= 96) bt++;
        }
        float d = Math.min(r - l + 1, bt - t + 1);
        if (d < 28 * dp) {
            // Nothing solid in the middle (mid-fade, hidden, or drawn another way): try again later.
            b.recycle();
            if (++s.fails >= 4) {
                plain(v, s, "no solid disc of its own");
            } else {
                Report.put(s.key, "not measurable yet: view " + Math.round(w / dp) + "x" + Math.round(h / dp)
                        + "dp, solid middle " + Math.round(d / dp) + "dp");
            }
            return;
        }
        s.fails = 0;
        float mx = (l + r + 1) / 2f, my = (t + bt + 1) / 2f;
        s.disc.set(mx - d / 2f, my - d / 2f, mx + d / 2f, my + d / 2f);

        int glyph = b.getPixel(Math.round(mx), Math.round(my));
        // The disc's own colour, where a cross's arms never are: straight above, below, left and
        // right of the middle, a little over half way out.
        float reach = d * 0.3f;
        int[][] at = {{Math.round(mx), Math.round(my - reach)}, {Math.round(mx), Math.round(my + reach)},
                {Math.round(mx - reach), Math.round(my)}, {Math.round(mx + reach), Math.round(my)}};
        int disc = 0;
        for (int[] p : at) {
            int px = b.getPixel(clamp(p[0], w), clamp(p[1], h));
            if ((px >>> 24) > (disc >>> 24)) disc = px;
        }
        // Is that disc the view's background? Draw the background alone and look at the same spots.
        boolean inBg = false;
        Drawable bg = v.getBackground();
        if (bg != null) {
            b.eraseColor(0);
            try {
                bg.draw(c);
                for (int[] p : at) inBg |= (b.getPixel(clamp(p[0], w), clamp(p[1], h)) >>> 24) >= 96;
            } catch (Throwable ignored) {
                // A background that can't be drawn on its own: treated as not the disc.
            }
        }
        b.recycle();

        float lg = lum(glyph), ld = lum(disc);
        int m;
        if ((disc >>> 24) < 70 || (glyph >>> 24) < 120) m = 0;       // already see-through, or no glyph found
        else if (lg - ld > 0.18f) m = 1;
        else if (ld - lg > 0.18f) m = 2;
        else m = 0;
        s.mode = m;
        s.w = w;
        s.h = h;
        s.inBackground = inBg;
        s.night = (v.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        // A plain ImageView whose picture holds the disc: its own colour filter does the keying.
        String image = "";
        if (m != 0 && !inBg && !s.ownDraw && v instanceof ImageView) {
            ImageView iv = (ImageView) v;
            s.imageOld = iv.getColorFilter();
            iv.setColorFilter(m == 1 ? LIGHT : DARK);
            s.imageKeyed = true;
            image = ", picture filtered";
        }
        Report.put(s.key, "view " + Math.round(w / dp) + "x" + Math.round(h / dp) + "dp, disc " + Math.round(d / dp)
                + "dp at " + Math.round(s.disc.left / dp) + "," + Math.round(s.disc.top / dp) + ", background "
                + (bg != null ? bg.getClass().getSimpleName() + (inBg ? " (the disc)" : " (not the disc)") : "none")
                + ", glyph #" + Integer.toHexString(glyph) + ", disc #" + Integer.toHexString(disc) + " -> "
                + (m == 1 ? "light glyph kept, disc removed" : m == 2 ? "dark glyph kept, disc removed"
                : "colours left as they are") + image);
        Report.event(s.key + ": measured, disc " + Math.round(d / dp) + "dp");
    }

    /**
     * A button that can't be measured, or has no disc of its own (just a glyph): it gets a glass
     * disc of the usual size in its middle, and its own drawing is left exactly as it is.
     */
    private static void plain(View v, State s, String why) {
        int w = v.getWidth(), h = v.getHeight();
        float dp = v.getResources().getDisplayMetrics().density;
        float d = Math.min(Math.min(w, h), 56f * dp);
        s.disc.set(w / 2f - d / 2f, h / 2f - d / 2f, w / 2f + d / 2f, h / 2f + d / 2f);
        s.mode = 0;
        s.inBackground = false;
        s.w = w;
        s.h = h;
        s.night = (v.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        Report.put(s.key, "view " + Math.round(w / dp) + "x" + Math.round(h / dp) + "dp, " + why
                + ": a " + Math.round(d / dp) + "dp glass disc under it, its own look untouched");
    }

    private static void unkeyImage(View v, State s) {
        if (!s.imageKeyed) return;
        s.imageKeyed = false;
        if (v instanceof ImageView) ((ImageView) v).setColorFilter(s.imageOld);
        s.imageOld = null;
    }

    /** A setting changed: a picture we filtered goes back to its own colours when its glass is off. */
    private static void settingsChanged() {
        for (Map.Entry<View, State> e : new java.util.ArrayList<>(STATES.entrySet())) {
            View v = e.getKey();
            State s = e.getValue();
            if (v == null || s == null || !s.imageKeyed) continue;
            if (Conf.glassOn() && Highlight.tracked(v) && Highlight.on(v)) continue;
            unkeyImage(v, s);
            s.mode = -1;                        // measured again when the glass comes back
            v.invalidate();
        }
    }

    private static int clamp(int at, int size) {
        return Math.max(0, Math.min(size - 1, at));
    }

    private static float lum(int c) {
        return (0.299f * ((c >> 16) & 255) + 0.587f * ((c >> 8) & 255) + 0.114f * (c & 255)) / 255f;
    }

    private DiscButton() {
    }
}
