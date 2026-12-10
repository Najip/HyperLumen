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
    /** PANEL = an opened folder's panel (HyperOS draws none: ours wraps the folder's icons). */
    static final int CC = 0, FOLDER = 1, DOCK = 2, ISLAND = 3, PANEL = 4;
    /**
     * LOCK = a lock screen corner button (a circle around the icon, inside a bigger view),
     * RECENT = the recents "clear all" button, POWER = a power menu slider's track,
     * CLEAR = the notification shade's "clear all" button. (RECENT and CLEAR are DiscButtons.)
     */
    static final int LOCK = 5, RECENT = 6, POWER = 7, CLEAR = 8;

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

    /** This launcher tells us when a folder opens (panelOpening has been called at least once). */
    private static boolean openSignals;

    /** The folder this panel sits in started opening: the bloom runs from this very moment. */
    static void panelOpening(View v) {
        openSignals = true;
        Spec s = TRACKED.get(v);
        RimDrawable o = s != null ? s.overlay : null;
        if (o != null) {
            long now = android.os.SystemClock.uptimeMillis();
            // Several hooks tell us about the same opening (the tap, then openFolder twice):
            // the first one is the start, the rest are the same event.
            if (now - o.panelOpenAt < 250 && o.panelCloseAt == 0) return;
            o.panelOpenAt = now;
            o.panelCloseAt = 0;
            // Not "now": the first draw is recognised by its distance from the last one.
            Report.event("folder: open signal");
            v.invalidate();
        }
    }

    /** The folder this panel sits in is closing: shrink and fade the panel out. */
    static void panelClosing(View v) {
        Spec s = TRACKED.get(v);
        RimDrawable o = s != null ? s.overlay : null;       // the panel animation lives there
        if (o != null && o.panelCloseAt == 0) {
            o.panelCloseAt = android.os.SystemClock.uptimeMillis();
            Report.event("folder: close signal");
            v.invalidate();
        }
    }

    static boolean tracked(View v) {
        return TRACKED.containsKey(v);
    }

    /** v is one of ours and its kind is switched on. */
    static boolean on(View v) {
        Spec s = TRACKED.get(v);
        return s != null && enabled(s.kind);
    }

    /** Glass was drawn under v on its last draw (so what v draws itself sits on glass now). */
    static boolean onGlass(View v) {
        Spec s = TRACKED.get(v);
        return s != null && s.overlay != null && s.overlay.glassDrawn && Conf.glassOn() && enabled(s.kind);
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
            case FOLDER:
            case PANEL: return Conf.folder;
            case DOCK: return Conf.dock;
            case ISLAND: return Conf.island;
            case LOCK: return Conf.lockButtons;
            case RECENT: return Conf.recents;
            case POWER: return Conf.power;
            case CLEAR: return Conf.notifClear;
            default: return false;
        }
    }

    static float strength(int kind) {
        if (kind == CLEAR) return Conf.notifK;
        return kind == CC || kind == ISLAND || kind == LOCK || kind == POWER ? Conf.ccK : Conf.homeK;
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
     *
     * False when the hook didn't go in: without it no glass of ours can be drawn (see Ability).
     */
    static boolean installGlass() {
        boolean hooked = false;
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
                    if (NativeGlass.covers(v)) {
                        // HyperOS's own glass arrived after ours was set up: stand down for
                        // this frame already (apply() takes the overlay away right after).
                        s.overlay.glassDrawn = false;
                        s.overlay.delegated = true;
                        return;
                    }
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
            hooked = ok;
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
        return hooked;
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
                // Not on a piece HyperOS 4 draws as glass itself: that one is HyperOS's.
                boolean on = enabled(kind) && strength(kind) > 0f && !NativeGlass.covers(v);
                float dp = v.getResources().getDisplayMetrics().density;
                // HyperOS's own edge is a crisp line; liquid glass has its own soft lit rim, so the
                // native one is only used where there is no glass (glass off, or the island).
                // The dock bar is a shape of our own inside the dock's view, so HyperOS's edge (which
                // follows the view's own bounds) can't draw it.
                // (The newer pieces - lock buttons, recents button, power sliders - are shapes
                // of our own too, or sit in windows where HyperOS's edge was never tried.)
                boolean nat = on && kind != DOCK && kind != PANEL && kind < LOCK && Native.strokeWorks()
                        && (!Conf.glassOn() || kind == ISLAND);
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
            overlay.restorePlate();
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
            // (Light backgrounds as "on" states are a control center thing; a folder's panel is
            // light in light mode and still has to let the glass through.)
            if (bg == null || (kind == CC && light(bg) && !Conf.glassTest)) return;
            if (kind == RECENT || kind == CLEAR) {
                // A clear button's solid disc may be its background: it gets the same colour
                // key as the button's own drawing (disc out, cross kept; see DiscButton), not a
                // fade - a fade left a grey disc sitting on the glass.
                ColorFilter key = DiscButton.backgroundKey(v);
                if (key != null) {
                    bgFilterSaved = bg.getColorFilter();
                    bgFiltered = true;
                    setFilterQuietly(bg, key);
                    return;
                }
                // Colours that couldn't be told apart: thinned like any other piece's background.
            }
            float through = 0.75f * Conf.clarity;
            // A power slider's track crossfades with its glass as the menu opens and closes.
            if (kind == POWER) through *= GlassLayer.of(v).alpha;
            savedAlpha = bg.getAlpha();
            setAlphaQuietly(bg, Conf.glassTest ? 0 : Math.round(savedAlpha * (1f - through)));
        }

        private ColorFilter bgFilterSaved;
        private boolean bgFiltered;

        void restoreOwnBackground(View v) {
            android.graphics.drawable.Drawable bg = v.getBackground();
            if (bgFiltered) {
                if (bg != null) setFilterQuietly(bg, bgFilterSaved);
                bgFiltered = false;
                bgFilterSaved = null;
            }
            if (savedAlpha < 0) return;
            if (bg != null) setAlphaQuietly(bg, savedAlpha);
            savedAlpha = -1;
        }

        // POWER: when this track's glass could first be drawn (0 = its picture isn't there yet),
        // and the most visible the track has ever been: its alpha when the menu is fully open.
        private long appearAt;
        private float trackPeak;

        /**
         * How solid a power slider's glass is this frame.
         *
         * HyperOS fades the track in and out (it starts and ends at 16%). The glass is drawn
         * inside the track, so it fades with it, but it is darker than HyperOS's pale fill: at
         * a third of its strength it was still three dark blobs over the home screen in the
         * menu's last frames. So measured against the most visible the track has been (its
         * alpha when the menu is open), the glass goes faster than the track: none left when
         * the track is down to 30% of that, all of it from 85% up. While the track is still on
         * its way up to that for the first time, it is simply as solid as the track.
         *
         * And when its picture arrives a few frames into the opening (it is asked for before the
         * menu shows), the glass takes 160 ms to come in instead of popping in over the track.
         *
         * The track's own fill goes the other way (fadeOwnBackground): a crossfade both times.
         */
        private float powerAlpha(View v) {
            long now = android.os.SystemClock.uptimeMillis();
            if (!Backdrop.ready(v)) {
                appearAt = 0;
                return 1f;          // the draw itself asks for the picture and draws nothing yet
            }
            // (Only a missing picture restarts this: a menu that sat still for a while and
            // then redraws must not blink.)
            if (appearAt == 0) appearAt = now;
            float ramp = Math.min(1f, (now - appearAt) / 160f);
            android.graphics.drawable.Drawable bg = v.getBackground();
            float track = v.getAlpha() * (bg != null ? bg.getAlpha() / 255f : 1f);
            trackPeak = Math.max(trackPeak, track);
            float t = Math.max(0f, Math.min(1f, (track / Math.max(0.01f, trackPeak) - 0.3f) / 0.55f));
            t = t * t * (3f - 2f * t);
            if (ramp < 1f) v.postInvalidateOnAnimation();
            return t * ramp;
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
            GlassLayer g = GlassLayer.of(v);
            boolean isPlate = kind == FOLDER && v instanceof ImageView;
            float a = 1f;
            if (isPlate) {
                a = plateOpacity((ImageView) v);
            } else if (kind == PANEL) {
                long now = android.os.SystemClock.uptimeMillis();
                // A fresh open = the panel starts drawing again after a pause. (Watching the
                // layer's visibility missed reopens: this launcher keeps the folder layer
                // attached and visible between folders, so only the very first open bloomed.)
                // Usually panelOpening was already told the exact start (Launcher.openFolder,
                // a moment before the first draw): keep that earlier start, so the bloom runs
                // while the icons fly in instead of starting late and dragging behind them.
                //
                // Only where nobody tells us, though. On a launcher that does, a pause means
                // nothing: an open folder is simply still until something in it moves, and
                // taking that next draw for a new opening made the panel vanish and bloom
                // again in the middle of an open folder. There, the one case left is a panel
                // that was closed (it has faded out) and draws again a good while later.
                boolean paused = now - panelLastDraw > 300;
                if (paused && now - panelOpenAt > 500
                        && (!openSignals || (panelCloseAt > 0 && now - panelCloseAt > 1000))) {
                    panelOpenAt = now;
                    panelCloseAt = 0;
                    Report.event("folder: panel drawn without an open signal");
                } else if (paused && now - panelOpenAt <= 500) {
                    Report.event("folder: panel's first draw, " + (now - panelOpenAt) + " ms after the open signal");
                }
                panelLastDraw = now;
                if (panelCloseAt > 0) {
                    // The folder is closing: shrink and fade, roughly with the flying icons.
                    float out = Math.min(1f, (now - panelCloseAt) / 240f);
                    out = 1f - (1f - out) * (1f - out);
                    box.inset(box.width() * 0.30f * out, box.height() * 0.30f * out);
                    // Not tied to the icons here: the launcher hides the grid's own icons the
                    // moment the flight back starts, which made the panel vanish at once.
                    a = 1f - out;
                    if (out < 1f) v.postInvalidateOnAnimation();
                } else {
                    float bloom = panelOpenAt == 0 ? 1f : Math.min(1f, (now - panelOpenAt) / 300f);
                    bloom = 1f - (1f - bloom) * (1f - bloom);
                    if (bloom < 1f) {
                        box.inset(box.width() * 0.30f * (1f - bloom), box.height() * 0.30f * (1f - bloom));
                        v.postInvalidateOnAnimation();
                    }
                    // While the icons fly in, the grid's own icons are still hidden (the flying
                    // ones are copies), so following their alpha kept the panel invisible until
                    // they landed: that was the remaining delay. For the first 600 ms the bloom
                    // alone decides; after that the panel follows the icons again.
                    a = bloom * (now - panelOpenAt < 600 ? 1f : panelAlpha);
                }
            } else if (kind == POWER) {
                a = powerAlpha(v);
            }
            g.alpha = a;
            // Control center: a card with words on it gets the frosted, adaptive glass; a round
            // button or a slider stays clear. The dock and folders are always clear.
            // A power slider sits on a dimmed screen with white icons on it: frosted as well.
            g.text = kind == POWER || (kind == CC && hasText(v));
            if (g.alpha <= 0.01f) {
                glassDrawn = true;      // faded out with the plate: nothing to draw, and no rim either
            } else {
                glassDrawn = g.draw(v, c, box.left + sx, box.top + sy, box.right + sx, box.bottom + sy,
                        radius, radius, strength(kind));
                if (glassDrawn && kind == POWER) PowerHook.glassDrawn();
            }
            if (isPlate) plate((ImageView) v, glassDrawn);
        }

        // ---------------------------------------------------------------- folder icon's plate
        //
        // A folder icon's image is HyperOS's own plate (the frosted square behind the little
        // icons, which are separate views). Our glass takes its place: the plate is made
        // invisible with a colour filter, and put back exactly without glass.
        //
        // Its alpha is left alone, and the glass is drawn as solid as the plate would be. So
        // whatever HyperOS does to the plate while a folder opens and closes (fading it out and
        // back in), the glass does too, instead of popping in and out at full strength.
        private static final ColorFilter HIDE =
                new android.graphics.PorterDuffColorFilter(0, android.graphics.PorterDuff.Mode.SRC);
        private java.lang.ref.WeakReference<Drawable> plateRef;
        private ColorFilter plateFilter;

        private static float plateOpacity(ImageView iv) {
            Drawable d = iv.getDrawable();
            return d != null ? d.getAlpha() / 255f : 1f;
        }

        private void plate(ImageView iv, boolean hide) {
            Drawable d = iv.getDrawable();
            Drawable had = plateRef != null ? plateRef.get() : null;
            if (had != null && had != d) restorePlate();    // HyperOS gave the icon a new image
            if (!hide) {
                restorePlate();
                return;
            }
            if (d == null || d.getColorFilter() == HIDE) return;
            if (plateRef == null) d = d.mutate();           // its filter must not leak to other pictures
            plateFilter = d.getColorFilter();               // also when HyperOS set a new one over ours
            plateRef = new java.lang.ref.WeakReference<>(d);
            setFilterQuietly(d, HIDE);
        }

        void restorePlate() {
            Drawable d = plateRef != null ? plateRef.get() : null;
            if (d != null && d.getColorFilter() == HIDE) {
                setFilterQuietly(d, plateFilter);
                View v = host.get();
                if (v != null) v.invalidate();
            }
            plateRef = null;
            plateFilter = null;
        }

        /** Like setAlphaQuietly: changed in the middle of the view's draw, so without telling it. */
        private static void setFilterQuietly(Drawable d, ColorFilter f) {
            Drawable.Callback cb = d.getCallback();
            d.setCallback(null);
            try {
                d.setColorFilter(f);
            } finally {
                d.setCallback(cb);
            }
        }

        // Does this piece carry text (looked at again only when its size changes)?
        private int textW = -1, textH = -1;
        private boolean textFound;

        private boolean hasText(View v) {
            if (v.getWidth() != textW || v.getHeight() != textH) {
                textW = v.getWidth();
                textH = v.getHeight();
                textFound = findText(v, 0);
            }
            return textFound;
        }

        private static boolean findText(View v, int depth) {
            if (v.getVisibility() != View.VISIBLE) return false;
            if (v instanceof android.widget.TextView) {
                CharSequence t = ((android.widget.TextView) v).getText();
                return t != null && t.length() > 0;
            }
            if (v instanceof android.view.ViewGroup && depth < 4) {
                android.view.ViewGroup g = (android.view.ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) if (findText(g.getChildAt(i), depth + 1)) return true;
            }
            return false;
        }

        private static boolean bigReported;

        /** Diagnostics, once: what a big folder's plate is, to match its shape exactly. */
        private void plateInfo(ImageView iv, Drawable d, float dp) {
            if (bigReported || iv.getWidth() < 100 * dp) return;
            bigReported = true;
            Report.put("home.big_folder", iv.getClass().getSimpleName() + " " + Math.round(iv.getWidth() / dp) + "x"
                    + Math.round(iv.getHeight() / dp) + "dp " + iv.getScaleType() + ", picture " + d.getClass().getSimpleName()
                    + " " + d.getIntrinsicWidth() + "x" + d.getIntrinsicHeight() + " bounds " + d.getBounds().toShortString()
                    + ", glass " + Math.round(box.left) + "," + Math.round(box.top) + "-" + Math.round(box.right) + ","
                    + Math.round(box.bottom) + ", bg " + (iv.getBackground() != null ? iv.getBackground().getClass().getSimpleName() : "none")
                    + ", scale " + iv.getScaleX() + ", parent " + (iv.getParent() != null ? iv.getParent().getClass().getSimpleName() : "?"));
        }

        // ---------------------------------------------------------------- dock bar, folder panel
        //
        // HyperOS 3 draws nothing behind the dock, and nothing behind an opened folder's icons.
        // Ours are floating glass shapes like iOS's: they wrap the icons with a little room
        // around them, whatever size and padding the host view has. Icons are found by class
        // (the launcher's icon classes) and measured by where the layout put them, so a pressed
        // or dragged icon doesn't make the shape twitch.
        private static final Map<Class<?>, Boolean> ICON_CLASS = new java.util.HashMap<>();
        private static final Map<Class<?>, java.lang.reflect.Method> ICON_IMAGE = new java.util.HashMap<>();
        private final RectF iconRect = new RectF();
        private float dl, dt, dr, db;
        private int iconCount;
        /** PANEL: how visible the icons it wraps are right now (they fade in as a folder opens). */
        private float panelAlpha = 1f;
        // PANEL: our own open and close animation. HyperOS 3 doesn't animate the folder's own
        // grid at all - the flying icons of its transition are copies drawn by an overlay while
        // the grid snaps in and out - so a panel can only move by animating itself: in over
        // 300 ms from small and transparent, and out again when the folder starts to close
        // (HomeHook tells us through panelClosing).
        long panelOpenAt;
        long panelCloseAt;
        long panelLastDraw;

        /**
         * box = the shape around host's icons. pictures: measure the icon pictures only (dock);
         * otherwise the whole icon with its label (an opened folder).
         */
        private boolean wrapIcons(android.view.ViewGroup host, float dp, boolean pictures) {
            iconCount = 0;
            panelAlpha = 0f;
            collectIcons(host, 0f, 0f, 0, pictures);
            if (iconCount == 0) return false;
            float padX = (pictures ? 14 : 16) * dp, padY = (pictures ? 13 : 16) * dp;
            // Never wider than the host less a margin: a floating shape, not an edge-to-edge band
            // (the dock's icons sit close to the screen's edges).
            float edge = (pictures ? 7 : 10) * dp;
            float l = Math.max(dl - padX, edge), r = Math.min(dr + padX, host.getWidth() - edge);
            float t = dt - padY, b = db + padY;
            if (!pictures) {
                t = Math.max(t, edge);
                b = Math.min(b, host.getHeight() - edge);
            }
            box.set(l, t, r, b);
            return box.width() > 0f && box.height() > 0f;
        }

        private void collectIcons(android.view.ViewGroup g, float ox, float oy, int depth, boolean pictures) {
            for (int i = 0; i < g.getChildCount(); i++) {
                View ch = g.getChildAt(i);
                if (ch.getVisibility() != View.VISIBLE || ch.getWidth() <= 0) continue;
                float l = ox + ch.getLeft(), t = oy + ch.getTop();
                if (isIcon(ch)) {
                    float il = l, it = t, ir = l + ch.getWidth(), ib = t + ch.getHeight();
                    if (!pictures) {
                        // An opened folder's icons fly and fade while it opens and closes: take
                        // each icon where its animation has it this frame, not where it will
                        // land, so the panel moves and fades with them. (The dock keeps layout
                        // positions on purpose: a pressed icon must not make the bar twitch.)
                        float sw = ch.getWidth() * ch.getScaleX(), sh = ch.getHeight() * ch.getScaleY();
                        il = ox + ch.getX() + (ch.getWidth() - sw) / 2f;
                        it = oy + ch.getY() + (ch.getHeight() - sh) / 2f;
                        ir = il + sw;
                        ib = it + sh;
                        panelAlpha = Math.max(panelAlpha, ch.getAlpha());
                    }
                    if (pictures) {
                        // The picture itself where the icon says where it is; else the square at
                        // the top of the icon's view (the label, if any, is below it).
                        ib = t + Math.min(ch.getHeight(), ch.getWidth());
                        View img = iconImage(ch);
                        if (img != null && img != ch && img.getWidth() > 0) {
                            float x = 0f, y = 0f;
                            Object o = img;
                            int up = 0;
                            for (; o instanceof View && o != ch && up < 6; o = ((View) o).getParent(), up++) {
                                x += ((View) o).getLeft();
                                y += ((View) o).getTop();
                            }
                            if (o == ch) {
                                pictureRect(img);
                                il = l + x + iconRect.left;
                                it = t + y + iconRect.top;
                                ir = l + x + iconRect.right;
                                ib = t + y + iconRect.bottom;
                            }
                        }
                    }
                    if (iconCount == 0) {
                        dl = il; dt = it; dr = ir; db = ib;
                    } else {
                        dl = Math.min(dl, il); dt = Math.min(dt, it); dr = Math.max(dr, ir); db = Math.max(db, ib);
                    }
                    iconCount++;
                } else if (ch instanceof android.view.ViewGroup && depth < (pictures ? 3 : 5)) {
                    collectIcons((android.view.ViewGroup) ch, l - ch.getScrollX(), t - ch.getScrollY(), depth + 1, pictures);
                }
            }
        }

        /** iconRect = where img really draws its picture, in img's own coordinates. */
        private void pictureRect(View img) {
            iconRect.set(0, 0, img.getWidth(), img.getHeight());
            if (!(img instanceof ImageView)) return;
            Drawable d = ((ImageView) img).getDrawable();
            if (d == null || d.getBounds().isEmpty()) return;
            iconRect.set(d.getBounds());
            m.set(((ImageView) img).getImageMatrix());
            m.mapRect(iconRect);
            iconRect.offset(img.getPaddingLeft(), img.getPaddingTop());
            // Something odd (a picture far bigger than its view): fall back to the view.
            if (iconRect.width() > img.getWidth() * 1.5f || iconRect.height() > img.getHeight() * 1.5f) {
                iconRect.set(0, 0, img.getWidth(), img.getHeight());
            }
        }

        private static boolean isIcon(View v) {
            Class<?> k = v.getClass();
            Boolean is = ICON_CLASS.get(k);
            if (is == null) {
                is = false;
                for (Class<?> c = k; c != null && !is; c = c.getSuperclass()) {
                    String n = c.getName();
                    if (n.startsWith("android.")) break;
                    is = n.endsWith("ItemIcon") || n.endsWith("ShortcutIcon") || n.endsWith("FolderIcon");
                }
                ICON_CLASS.put(k, is);
            }
            return is;
        }

        private static View iconImage(View icon) {
            Class<?> k = icon.getClass();
            java.lang.reflect.Method m = ICON_IMAGE.get(k);
            if (m == null && !ICON_IMAGE.containsKey(k)) {
                m = X.method(k, "getIconImageView");
                ICON_IMAGE.put(k, m);
            }
            if (m == null) return null;
            try {
                Object o = m.invoke(icon);
                return o instanceof View ? (View) o : null;
            } catch (Throwable t) {
                return null;
            }
        }

        @Override
        public void draw(Canvas c) {
            View v = host.get();
            if (v == null || !enabled(kind)) return;
            // The glass already has its own lit edge, sheen and touch glow; a piece that handed its
            // glass to another (a slider frame to its track, which HyperOS squeezes to 94% while
            // dragging) must not draw a second outline either.
            if ((glassDrawn || delegated) && Conf.glassOn()) return;
            // A power slider whose glass is still on its way: no bare outline flashing ahead of it.
            if (kind == POWER && Conf.glassOn()) return;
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
                if (d != null && !d.getBounds().isEmpty()) {
                    // Where ImageView put the picture: its bounds through the image matrix. (The
                    // picture's own size was used before; that is wrong for a stretched picture,
                    // whose bounds are the view's and whose matrix is empty.)
                    box.set(d.getBounds());
                    m.set(((ImageView) v).getImageMatrix());
                    m.mapRect(box);
                    box.offset(v.getPaddingLeft(), v.getPaddingTop());
                    plateInfo((ImageView) v, d, dp);
                    // A quarter of the side suits a normal icon; a big folder's plate keeps about
                    // the same corner as a small one instead of growing with it.
                    return Math.min(Math.min(box.width(), box.height()) * 0.25f, 22f * dp);
                }
            }
            if (kind == DOCK && v instanceof android.view.ViewGroup && wrapIcons((android.view.ViewGroup) v, dp, true)) {
                return Math.min(box.height() * 0.42f, 34f * dp);
            }
            if (kind == PANEL) {
                // No icons found (yet): nothing to wrap, so no panel.
                if (!(v instanceof android.view.ViewGroup) || !wrapIcons((android.view.ViewGroup) v, dp, false)) {
                    box.setEmpty();
                    return 0f;
                }
                return Math.min(Math.min(box.width(), box.height()) * 0.2f, 36f * dp);
            }
            if (kind == LOCK) {
                // The button's view is much bigger than its icon: a circle around the middle,
                // the size of iOS's lock screen buttons.
                float d = Math.min(Math.min(v.getWidth(), v.getHeight()), 54f * dp);
                float cx = v.getWidth() / 2f, cy = v.getHeight() / 2f;
                box.set(cx - d / 2f, cy - d / 2f, cx + d / 2f, cy + d / 2f);
                return d / 2f;
            }
            if (kind == RECENT || kind == CLEAR) {
                // The view is a touch target far bigger than the disc drawn in it: the glass is
                // the disc, measured from the button itself. Nothing until that is known.
                if (!DiscButton.disc(v, box)) {
                    box.setEmpty();
                    return 0f;
                }
                return Math.min(box.width(), box.height()) / 2f;
            }
            // A slider's track: always a full pill, whatever the view's outline says.
            if (kind == POWER) return Math.min(box.width(), box.height()) / 2f;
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
                // An opened folder's panel is big: a quarter of its side would make it a pill.
                else r = kind == CC ? 22f * dp : Math.min(Math.min(box.width(), box.height()) * 0.25f, 36f * dp);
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
