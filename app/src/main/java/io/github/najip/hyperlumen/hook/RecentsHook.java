package io.github.najip.hyperlumen.hook;

import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Locale;

/**
 * Recents (it lives in the launcher): the round "clear all" button becomes liquid glass.
 *
 * The glass goes under the button like under any other piece (Highlight.RECENT). The button
 * paints its own solid disc over that, with the cross on top, in one go: there is no separate
 * background to fade. So its drawing is filtered instead: the disc's colour is made
 * see-through and the cross is kept. Which is which is measured from the button itself (it is
 * drawn once into a tiny picture), so a light theme, a dark theme or a ROM's own colours all
 * work, and a button whose disc is already see-through is left alone.
 */
final class RecentsHook {
    private static final String CONTAINER = "com.miui.home.recents.views.RecentsContainer";

    private static WeakReference<View> clearRef;
    private static boolean treeReported;

    static void install(ClassLoader cl) {
        final Class<?> rc = X.cls(CONTAINER, cl);
        if (rc == null) {
            Report.put("home.recents", "RecentsContainer not found");
            return;
        }
        Method built = X.method(rc, "onFinishInflate");
        boolean ok = built != null && X.hook(built, new X.Hook() {
            @Override
            public boolean skip(Object self) {
                return !rc.isInstance(self);        // the method may be View's own
            }

            @Override
            public void after(X.Call c) {
                container((View) c.self);
            }
        });
        Report.put("home.recents", ok ? "watching" : "onFinishInflate not hooked");
    }

    private static void container(final View root) {
        find(root);
        root.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
            @Override
            public void onGlobalLayout() {
                if (clearRef == null || clearRef.get() == null) find(root);     // set after inflate on some builds
                if (treeReported || root.getWidth() <= 0 || !root.isShown()) return;
                treeReported = true;
                Probe.tree(root, "home.recents_tree", 4);
            }
        });
    }

    /** The clear button: the container's own field for it, else its usual id. */
    private static void find(View root) {
        try {
            View clear = null;
            int best = 0;
            StringBuilder names = new StringBuilder();
            for (Class<?> k = root.getClass(); k != null && !k.getName().startsWith("android."); k = k.getSuperclass()) {
                Field[] fields;
                try {
                    fields = k.getDeclaredFields();
                } catch (Throwable t) {
                    continue;
                }
                for (Field f : fields) {
                    try {
                        String n = f.getName();
                        if (!n.toLowerCase(Locale.ROOT).contains("clear") || !View.class.isAssignableFrom(f.getType())) continue;
                        f.setAccessible(true);
                        Object o = f.get(root);
                        names.append(n).append(':').append(o != null ? o.getClass().getSimpleName() : "null").append(' ');
                        if (!(o instanceof View)) continue;
                        // The button itself rather than a box around it.
                        int rank = n.equals("mClearAnimView") ? 3 : o instanceof ViewGroup ? 1 : 2;
                        if (rank > best) {
                            best = rank;
                            clear = (View) o;
                        }
                    } catch (Throwable ignored) {
                        // A field whose type this ROM doesn't ship: not the one we want.
                    }
                }
            }
            if (clear == null) {
                for (String id : new String[]{"clearAnimView", "clear_all_button", "clear_button"}) {
                    int res = root.getResources().getIdentifier(id, "id", root.getContext().getPackageName());
                    View v = res != 0 ? root.findViewById(res) : null;
                    if (v != null) {
                        clear = v;
                        names.append('#').append(id);
                        break;
                    }
                }
            }
            if (clear == null) {
                Report.put("home.recents_clear", "button not found; fields: " + names.toString().trim());
                return;
            }
            clearRef = new WeakReference<>(clear);
            Highlight.attach(clear, Highlight.RECENT);
            Report.put("home.recents_clear", clear.getClass().getName() + " (" + names.toString().trim() + "), "
                    + hookDrawing(clear.getClass()));
        } catch (Throwable t) {
            Report.error("recents clear button", t);
        }
    }

    // ------------------------------------------------------------------ disc out, cross kept

    private static final Paint KEEP_LIGHT = new Paint(), KEEP_DARK = new Paint();

    static {
        // Alpha from brightness; colours stay. Light kept: white stays solid, a dark disc goes.
        KEEP_LIGHT.setColorFilter(new ColorMatrixColorFilter(new ColorMatrix(new float[]{
                1, 0, 0, 0, 0,
                0, 1, 0, 0, 0,
                0, 0, 1, 0, 0,
                0.72f, 1.41f, 0.27f, 1f, -484f})));
        // Dark kept: a dark cross stays solid, a light disc goes.
        KEEP_DARK.setColorFilter(new ColorMatrixColorFilter(new ColorMatrix(new float[]{
                1, 0, 0, 0, 0,
                0, 1, 0, 0, 0,
                0, 0, 1, 0, 0,
                -0.72f, -1.41f, -0.27f, 1.5f, 0f})));
    }

    private static final java.util.Set<Class<?>> HOOKED = new java.util.HashSet<>();
    private static boolean sampling;
    private static int saved;
    // What the button was measured as: 0 leave alone, 1 keep the light parts, 2 keep the dark parts.
    private static int mode = -1, modeW, modeH;
    private static boolean modeNight, samplePosted;

    /** Wraps the button's own drawing (the first onDraw one of its classes declares). */
    private static String hookDrawing(Class<?> cls) {
        for (Class<?> k = cls; k != null && !k.getName().startsWith("android."); k = k.getSuperclass()) {
            Method m;
            try {
                m = k.getDeclaredMethod("onDraw", Canvas.class);
            } catch (Throwable none) {
                continue;
            }
            if (!HOOKED.add(k)) return "drawing filtered in " + k.getSimpleName();
            m.setAccessible(true);
            boolean ok = X.hook(m, new X.Hook() {
                @Override
                public boolean skip(Object self) {
                    return sampling || !Conf.master || !Conf.recents || clearRef == null || clearRef.get() != self;
                }

                @Override
                public void before(X.Call c) {
                    saved = 0;
                    if (c.args.length != 1 || !(c.args[0] instanceof Canvas)) return;
                    Canvas cv = (Canvas) c.args[0];
                    View v = (View) c.self;
                    if (!cv.isHardwareAccelerated() || !Highlight.onGlass(v)) return;
                    int how = modeFor(v);
                    if (how == 0) return;
                    float x = v.getScrollX(), y = v.getScrollY();
                    saved = cv.saveLayer(x, y, x + v.getWidth(), y + v.getHeight(), how == 1 ? KEEP_LIGHT : KEEP_DARK);
                }

                @Override
                public void after(X.Call c) {
                    if (saved == 0) return;
                    ((Canvas) c.args[0]).restoreToCount(saved);
                    saved = 0;
                }
            });
            return ok ? "drawing filtered in " + k.getSimpleName() : "drawing hook failed";
        }
        return "draws through the framework (disc left as it is)";
    }

    private static int modeFor(final View v) {
        boolean night = (v.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        if (mode >= 0 && modeW == v.getWidth() && modeH == v.getHeight() && modeNight == night) return mode;
        // Measured outside the draw pass (drawing a view from inside its own draw is asking for trouble).
        if (!samplePosted) {
            samplePosted = true;
            v.post(() -> {
                samplePosted = false;
                try {
                    sample(v);
                } catch (Throwable t) {
                    mode = 0;
                    Report.error("recents button colours", t);
                }
                v.invalidate();
            });
        }
        return 0;
    }

    private static void sample(View v) {
        int w = v.getWidth(), h = v.getHeight();
        if (w <= 0 || h <= 0) return;
        int bw = Math.max(16, w / 4), bh = Math.max(16, h / 4);
        Bitmap b = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        c.scale(bw / (float) w, bh / (float) h);
        sampling = true;
        try {
            v.draw(c);
        } finally {
            sampling = false;
        }
        int cross = b.getPixel(bw / 2, bh / 2);
        // The disc, where the cross's arms never are: straight above, below, left and right of the middle.
        int disc = 0;
        float[][] at = {{0.5f, 0.27f}, {0.5f, 0.73f}, {0.27f, 0.5f}, {0.73f, 0.5f}};
        for (float[] p : at) {
            int px = b.getPixel(Math.round(bw * p[0]), Math.round(bh * p[1]));
            if ((px >>> 24) > (disc >>> 24)) disc = px;
        }
        b.recycle();
        float lc = lum(cross), ld = lum(disc);
        int m;
        if ((disc >>> 24) < 70 || (cross >>> 24) < 120) m = 0;       // already see-through, or no cross found
        else if (lc - ld > 0.18f) m = 1;
        else if (ld - lc > 0.18f) m = 2;
        else m = 0;
        mode = m;
        modeW = w;
        modeH = h;
        modeNight = (v.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        Report.put("home.recents_colours", "cross #" + Integer.toHexString(cross) + ", disc #" + Integer.toHexString(disc)
                + " -> " + (m == 1 ? "light cross kept" : m == 2 ? "dark cross kept" : "left as it is"));
    }

    private static float lum(int c) {
        return (0.299f * ((c >> 16) & 255) + 0.587f * ((c >> 8) & 255) + 0.114f * (c & 255)) / 255f;
    }

    private RecentsHook() {
    }
}
