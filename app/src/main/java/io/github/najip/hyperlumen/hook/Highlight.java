package io.github.najip.hyperlumen.hook;

import android.animation.ValueAnimator;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Matrix;
import android.graphics.Outline;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.ViewParent;
import android.widget.ImageView;

import java.util.ArrayList;
import java.util.Map;
import java.util.WeakHashMap;


/**
 * Puts a highlight on a view and keeps it in sync with the settings.
 *
 * Per view we choose the cheapest thing that looks right:
 *  1. HyperOS's native bloom stroke when the device supports it (free, drawn by the system).
 *  2. Otherwise our Rim, drawn from a ViewOverlay (no draw hook needed, sits above the content).
 * On Balanced/Premium the overlay also adds the sheen, and on Premium a glow under the finger.
 *
 * Views are kept in a WeakHashMap, so nothing here keeps a view alive.
 */
final class Highlight {
    static final int CC = 0, FOLDER = 1, DOCK = 2, ISLAND = 3;

    private static final Map<View, Spec> TRACKED = new WeakHashMap<>();
    private static boolean listening;

    /** Start highlighting v (idempotent). Call on the view's UI thread. */
    static void attach(View v, int kind) {
        if (v == null) return;
        Spec s = TRACKED.get(v);
        if (s == null) {
            s = new Spec(v, kind);
            TRACKED.put(v, s);
            if (!listening) {
                listening = true;
                Conf.onChange(new Runnable() {
                    @Override
                    public void run() {
                        refreshAll();
                    }
                });
            }
        }
        s.apply();
    }

    static boolean tracked(View v) {
        return TRACKED.containsKey(v);
    }

    /**
     * For hooks that fire every frame (control center blend updates): set up a new view, but
     * leave one we already handle alone. Setting changes reach it through refreshAll().
     */
    static void attachOnce(View v, int kind) {
        if (v != null && !TRACKED.containsKey(v)) attach(v, kind);
    }

    static void refreshAll() {
        for (View v : new ArrayList<>(TRACKED.keySet())) {
            Spec s = v != null ? TRACKED.get(v) : null;
            if (s != null) s.apply();
        }
    }

    static boolean enabled(int kind) {
        if (!Conf.master) return false;
        switch (kind) {
            case CC: return Conf.cc;
            case FOLDER: return Conf.folder;
            case DOCK: return Conf.dock;
            case ISLAND: return Conf.island;
            default: return false;
        }
    }

    static float strength(int kind) {
        return kind == CC || kind == ISLAND ? Conf.ccK : Conf.homeK;
    }

    /**
     * Touch glow (Premium only). dispatchTouchEvent runs for every view a finger passes through,
     * so skip() rejects everything that isn't ours before any object is created.
     */
    static void installTouch() {
        // Windows' root views are containers: their touches go through ViewGroup's own
        // dispatchTouchEvent, which doesn't pass through View's. Hook it for glass windows.
        try {
            X.hook(android.view.ViewGroup.class.getMethod("dispatchTouchEvent", MotionEvent.class), new X.Hook() {
                @Override
                public boolean skip(Object self) {
                    return Conf.tier < 1 || X.offMain() || GlassLayer.ROOTS.isEmpty() || !GlassLayer.ROOTS.containsKey(self);
                }

                @Override
                public void before(X.Call c) {
                    View v = (View) c.self;
                    GlassLayer.kick();
                    Backdrop.touched(v);
                    CcHook.sliderDragProbe(v, (MotionEvent) c.args[0]);
                }
            });
        } catch (Throwable t) {
            Report.error("root touch hook", t);
        }
        try {
            X.hook(View.class.getMethod("dispatchTouchEvent", MotionEvent.class), new X.Hook() {
                @Override
                public boolean skip(Object self) {
                    return Conf.tier < 1 || X.offMain() || ((TRACKED.isEmpty() || !TRACKED.containsKey(self))
                            && !GlassLayer.ROOTS.containsKey(self));
                }

                @Override
                public void before(X.Call c) {
                    View v = (View) c.self;
                    if (GlassLayer.ROOTS.containsKey(v)) {
                        GlassLayer.kick();       // a finger on a glass window: things will move
                        Backdrop.touched(v);
                        CcHook.sliderDragProbe(v, (MotionEvent) c.args[0]);
                        if (!TRACKED.containsKey(v)) return;
                    }
                    MotionEvent e = (MotionEvent) c.args[0];
                    GlassLayer.touch(v, e);
                    Spec s = TRACKED.get(v);
                    if (Conf.tier >= 2 && s != null && s.overlay != null) s.overlay.touch(e);
                }
            });
        } catch (Throwable t) {
            Report.error("touch hook", t);
        }
    }

    /**
     * Liquid glass under each tracked view's content: View.drawBackground runs after the view's
     * own background and before its children (icons, text), which is exactly the glass layer.
     * It runs for every view with a background on every frame, so skip() rejects all others
     * with one map lookup.
     */
    static void installGlass() {
        try {
            java.lang.reflect.Method db = View.class.getDeclaredMethod("drawBackground", Canvas.class);
            boolean ok = X.hook(db, new X.Hook() {
                @Override
                public boolean skip(Object self) {
                    return !Conf.glassOn() || X.offMain() || TRACKED.isEmpty() || !TRACKED.containsKey(self);
                }

                // Before HyperOS draws the piece's own background: the glass goes behind it, so
                // "on" colours (a white Wi-Fi card, a blue toggle) and text contrast stay exactly
                // as the theme made them, and the glass shows through where HyperOS is see-through.
                @Override
                public void before(X.Call c) {
                    View v = (View) c.self;
                    Spec s = TRACKED.get(v);
                    if (s == null || s.overlay == null || s.kind == ISLAND || !enabled(s.kind)) return;
                    s.overlay.drawGlass(v, (Canvas) c.args[0]);
                    if (s.overlay.glassDrawn) s.overlay.fadeOwnBackground(v);
                }

                @Override
                public void after(X.Call c) {
                    Spec s = TRACKED.get((View) c.self);
                    if (s != null && s.overlay != null) s.overlay.restoreOwnBackground((View) c.self);
                }

            });
            // drawBackground is private and small: ART may inline it into View.draw.
            java.util.List<java.lang.reflect.Executable> callers = new ArrayList<>();
            callers.add(View.class.getMethod("draw", Canvas.class));
            X.deopt(callers);
            Report.put("glass.hook", ok ? "ok" : "failed");
        } catch (Throwable t) {
            Report.error("glass hook", t);
        }
        // A window with glass was hidden: its backdrop picture is out of date.
        try {
            X.hook(View.class.getDeclaredMethod("dispatchWindowVisibilityChanged", int.class), new X.Hook() {
                @Override
                public boolean skip(Object self) {
                    return X.offMain() || GlassLayer.ROOTS.isEmpty() || !GlassLayer.ROOTS.containsKey(self);
                }

                @Override
                public void after(X.Call c) {
                    if ((Integer) c.args[0] != View.VISIBLE) Backdrop.windowHidden((View) c.self);
                }
            });
        } catch (Throwable t) {
            Report.error("glass visibility hook", t);
        }
    }

    /** The light moved (tilt). native: also re-apply HyperOS's own edge (costlier, throttled). */
    static void lightChanged(boolean nativeToo) {
        for (View v : new ArrayList<>(TRACKED.keySet())) {
            if (v == null || !v.isShown()) continue;
            Spec s = TRACKED.get(v);
            if (s == null) continue;
            if (nativeToo) s.apply();
            // Where the glass draws the edge (or this piece handed its glass on), the overlay
            // draws nothing: GlassLayer.lightChanged() already redraws the glass itself.
            else if (s.overlay != null && !((s.overlay.glassDrawn || s.overlay.delegated) && Conf.glassOn())) {
                s.overlay.invalidateSelf();
            }
        }
    }

    // ------------------------------------------------------------------------------------

    private static final class Spec {
        final java.lang.ref.WeakReference<View> host;
        final int kind;
        boolean nativeOn;
        RimDrawable overlay;
        View.OnLayoutChangeListener layout;

        Spec(View v, int kind) {
            this.host = new java.lang.ref.WeakReference<>(v);
            this.kind = kind;
        }

        void apply() {
            View v = host.get();
            if (v == null) return;
            try {
                boolean on = enabled(kind) && strength(kind) > 0f;
                float dp = v.getResources().getDisplayMetrics().density;
                // HyperOS's own edge is a crisp line; liquid glass has its own soft lit rim, so the
                // native one is only used where there is no glass (glass off, or the island).
                boolean nat = on && Native.strokeWorks() && (!Conf.glassOn() || kind == ISLAND);
                if (nat) {
                    nativeOn = Native.setStroke(v, Native.strokeParams(dp, strength(kind), Conf.strokeWidth, Tilt.angle(Conf.angle)));
                    nat = nativeOn;
                } else if (nativeOn) {
                    Native.setStroke(v, null);
                    nativeOn = false;
                }
                boolean wantOverlay = on && (!nat || Conf.tier >= 1);
                if (wantOverlay && overlay == null) addOverlay(v);
                else if (!wantOverlay && overlay != null) removeOverlay(v);
                if (overlay != null) {
                    overlay.nativeStroke = nat;
                    overlay.invalidateSelf();
                }
                v.invalidate();
            } catch (Throwable t) {
                Report.error("highlight apply", t);
            }
        }

        private void addOverlay(View v) {
            // Containers with no background skip View.draw() (and so drawBackground, where the
            // glass goes) unless told they draw something.
            v.setWillNotDraw(false);
            overlay = new RimDrawable(v, kind);
            overlay.setBounds(0, 0, v.getWidth(), v.getHeight());
            v.getOverlay().add(overlay);
            layout = new View.OnLayoutChangeListener() {
                @Override
                public void onLayoutChange(View view, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                    Spec s = TRACKED.get(view);
                    if (s != null && s.overlay != null) s.overlay.setBounds(0, 0, r - l, b - t);
                }
            };
            v.addOnLayoutChangeListener(layout);
        }

        private void removeOverlay(View v) {
            v.getOverlay().remove(overlay);
            if (layout != null) v.removeOnLayoutChangeListener(layout);
            overlay = null;
            layout = null;
        }
    }

    /** The overlay that draws our rim / sheen / glow over one view. */
    static final class RimDrawable extends Drawable {
        private final java.lang.ref.WeakReference<View> host;
        private final int kind;
        private final Rim rim = new Rim();
        private final Outline outline = new Outline();
        private final RectF box = new RectF();
        private final Matrix m = new Matrix();
        boolean nativeStroke, glassDrawn, delegated;
        private float glow, gx, gy;
        private ValueAnimator glowAnim;

        RimDrawable(View v, int kind) {
            this.host = new java.lang.ref.WeakReference<>(v);
            this.kind = kind;
        }

        private boolean coveredBySibling(View v, float dp) {
            if (!(v.getParent() instanceof android.view.ViewGroup)) return false;
            android.view.ViewGroup g = (android.view.ViewGroup) v.getParent();
            float tol = 12 * dp;
            for (int i = 0; i < g.getChildCount(); i++) {
                View o = g.getChildAt(i);
                if (o == v) break;                       // only pieces drawn before us
                if (o.getVisibility() != View.VISIBLE) continue;
                Spec os = TRACKED.get(o);
                if (os == null || os.overlay == null || !os.overlay.glassDrawn) continue;
                if (o.getLeft() <= v.getLeft() + tol && o.getTop() <= v.getTop() + tol
                        && o.getRight() >= v.getRight() - tol && o.getBottom() >= v.getBottom() - tol) return true;
            }
            return false;
        }

        private boolean sameSizeTrackedInside(View v, int w, int h, int depth) {
            if (!(v instanceof android.view.ViewGroup) || depth > 2) return false;
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View ch = g.getChildAt(i);
                if (ch.getVisibility() != View.VISIBLE) continue;
                if (Math.abs(ch.getWidth() - w) <= 2 && Math.abs(ch.getHeight() - h) <= 2) {
                    if (TRACKED.containsKey(ch)) return true;
                    if (sameSizeTrackedInside(ch, w, h, depth + 1)) return true;
                }
            }
            return false;
        }

        private int savedAlpha = -1;

        /**
         * HyperOS's own background is drawn right after our glass and can hide it (the slider
         * tracks are nearly opaque). While it draws, make it fainter by the clarity setting.
         * Skipped for light backgrounds: those are "on" states whose dark text needs them.
         */
        void fadeOwnBackground(View v) {
            android.graphics.drawable.Drawable bg = v.getBackground();
            if (bg == null || (light(bg) && !Conf.glassTest)) return;
            savedAlpha = bg.getAlpha();
            setAlphaQuietly(bg, Conf.glassTest ? 0 : Math.round(savedAlpha * (1f - 0.75f * Conf.clarity)));
        }

        void restoreOwnBackground(View v) {
            if (savedAlpha < 0) return;
            android.graphics.drawable.Drawable bg = v.getBackground();
            if (bg != null) setAlphaQuietly(bg, savedAlpha);
            savedAlpha = -1;
        }

        /**
         * setAlpha tells the drawable's view to redraw. We change the alpha in the middle of that
         * view's draw and put it back right after, so each frame asked for the next one: every
         * glass piece with a background kept its whole window redrawing at the full refresh rate
         * for as long as it was on screen. Detached from the view for the change, it stays quiet.
         */
        private static void setAlphaQuietly(android.graphics.drawable.Drawable d, int alpha) {
            android.graphics.drawable.Drawable.Callback cb = d.getCallback();
            d.setCallback(null);
            try {
                d.setAlpha(alpha);
            } finally {
                d.setCallback(cb);
            }
        }

        private static boolean light(android.graphics.drawable.Drawable d) {
            int c;
            if (d instanceof android.graphics.drawable.ColorDrawable) {
                c = ((android.graphics.drawable.ColorDrawable) d).getColor();
            } else if (d instanceof GradientDrawable && ((GradientDrawable) d).getColor() != null) {
                c = ((GradientDrawable) d).getColor().getDefaultColor();
            } else {
                return false;
            }
            float lum = (0.299f * ((c >> 16) & 255) + 0.587f * ((c >> 8) & 255) + 0.114f * (c & 255)) / 255f;
            return lum > 0.6f && (c >>> 24) > 100;
        }

        /** Glass under the content (from the drawBackground hook). Canvas is in scrolled coords. */
        void drawGlass(View v, Canvas c) {
            glassDrawn = false;
            delegated = false;
            // The island draws its content (art, title, visualizer) in its own background
            // layer, so any fill would cover it: the island only gets the lit edge.
            if (kind == ISLAND) return;
            float dp = v.getResources().getDisplayMetrics().density;
            float radius = shape(v, dp);
            // Small things (icons, glyphs, labels) are content, not glass pieces.
            float min = kind == ISLAND ? 28 * dp : 36 * dp;
            if (box.width() < min || box.height() < min) return;
            // A same-size glass piece inside (a slider's track inside its frame): HyperOS draws
            // that one's background over ours, so the glass belongs on the inner one.
            if (sameSizeTrackedInside(v, v.getWidth(), v.getHeight(), 0)) {
                delegated = true;
                return;
            }
            // Glass inside glass (a tile's icon inside the tile) would double the lens.
            ViewParent p = v.getParent();
            for (int i = 0; i < 4 && p instanceof View; i++, p = p.getParent()) {
                Spec ps = TRACKED.get((View) p);
                if (ps != null && ps.overlay != null && ps.overlay.glassDrawn) {
                    delegated = true;
                    return;
                }
            }
            // A glass piece drawn just before this one under the same parent that already covers
            // it (the volume popup's frame and its track are siblings): one glass, one edge.
            if (coveredBySibling(v, dp)) {
                delegated = true;
                return;
            }
            // A whole-screen panel is a background, not a glass piece.
            android.util.DisplayMetrics dm = v.getResources().getDisplayMetrics();
            if (box.width() > dm.widthPixels * 0.95f && box.height() > dm.heightPixels * 0.5f) return;
            float sx = v.getScrollX(), sy = v.getScrollY();
            glassDrawn = GlassLayer.of(v).draw(v, c, box.left + sx, box.top + sy, box.right + sx, box.bottom + sy,
                    radius, radius, strength(kind));
        }

        @Override
        public void draw(Canvas c) {
            View v = host.get();
            if (v == null || !enabled(kind)) return;
            // The glass already has its own lit edge, sheen and touch glow; a piece that handed its
            // glass to another (a slider frame to its track, which HyperOS squeezes to 94% while
            // dragging) must not draw a second outline either.
            if ((glassDrawn || delegated) && Conf.glassOn()) return;
            try {
                float dp = v.getResources().getDisplayMetrics().density;
                float radius = shape(v, dp);
                if (box.width() < 24 * dp || box.height() < 24 * dp) return;   // skip tiny bits
                float k = strength(kind);
                int tier = Conf.tier;
                float rimK = nativeStroke ? 0f : k;                   // HyperOS already draws the edge
                float sheen = tier >= 1 ? k * (tier >= 2 ? 1f : 0.6f) : 0f;
                rim.draw(c, box.left, box.top, box.right, box.bottom, radius, radius,
                        Conf.strokeWidth * dp, Tilt.angle(Conf.angle), rimK, sheen,
                        tier >= 2 ? glow * k : 0f, gx, gy, tier >= 1);
            } catch (Throwable t) {
                Report.error("rim draw", t);
            }
        }

        /** Works out where the view's visible shape is (box) and its corner radius. */
        private float shape(View v, float dp) {
            box.set(0, 0, v.getWidth(), v.getHeight());
            // ImageViews (folder icons): use where the image is actually drawn.
            // Folder icons: where the image is drawn. Control center and island pieces: the view
            // itself (their images are small glyphs, not the piece's shape).
            if (v instanceof ImageView && (kind == FOLDER || kind == DOCK)) {
                Drawable d = ((ImageView) v).getDrawable();
                if (d != null && d.getIntrinsicWidth() > 0) {
                    box.set(0, 0, d.getIntrinsicWidth(), d.getIntrinsicHeight());
                    m.set(((ImageView) v).getImageMatrix());
                    m.mapRect(box);
                    box.offset(v.getPaddingLeft(), v.getPaddingTop());
                    return Math.min(box.width(), box.height()) * 0.25f;
                }
            }
            float r = -1f;
            try {
                ViewOutlineProvider op = v.getOutlineProvider();
                if (op != null) {
                    outline.setEmpty();
                    op.getOutline(v, outline);
                    r = outline.getRadius();
                }
            } catch (Throwable ignored) {
            }
            if (r <= 0f && v.getBackground() instanceof GradientDrawable) {
                r = ((GradientDrawable) v.getBackground()).getCornerRadius();
            }
            if (r <= 0f) {
                if (kind == ISLAND) r = Math.min(box.width(), box.height()) / 2f;   // pill
                else r = kind == CC ? 22f * dp : Math.min(box.width(), box.height()) * 0.25f;
            }
            return r;
        }

        void touch(MotionEvent e) {
            int a = e.getActionMasked();
            gx = e.getX();
            gy = e.getY();
            if (a == MotionEvent.ACTION_DOWN) animateGlow(1f, 120);
            else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) animateGlow(0f, 420);
            else invalidateSelf();
        }

        private void animateGlow(float to, long ms) {
            if (glowAnim != null) glowAnim.cancel();
            glowAnim = ValueAnimator.ofFloat(glow, to);
            glowAnim.setDuration(ms);
            glowAnim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override
                public void onAnimationUpdate(ValueAnimator va) {
                    glow = (Float) va.getAnimatedValue();
                    invalidateSelf();
                }
            });
            glowAnim.start();
        }

        @Override
        public void setAlpha(int alpha) {
        }

        @Override
        public void setColorFilter(ColorFilter cf) {
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    private Highlight() {
    }
}
