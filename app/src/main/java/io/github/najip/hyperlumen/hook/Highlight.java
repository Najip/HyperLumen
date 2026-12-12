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

    /** An opened folder's layer -> the view inside it that holds the folder's icons. */
    private static final Map<View, java.lang.ref.WeakReference<View>> PANEL_CONTENT = new WeakHashMap<>();

    /**
     * An opened folder's panel. It is drawn in layer (the whole folder layer, behind everything
     * in it) and shaped around the icons inside content: see RimDrawable's panel section.
     */
    static void attachPanel(View layer, View content) {
        if (layer == null || content == null) return;
        PANEL_CONTENT.put(layer, new java.lang.ref.WeakReference<>(content));
        attach(layer, PANEL);
    }

    /**
     * The folder shown in this layer started opening: the panel leaves its icon this very moment.
     * icon = the folder icon it was opened from, if the launcher said (else the layer's own copy
     * of it is looked for).
     */
    static void panelOpening(View v, View icon) {
        openSignals = true;
        Spec s = TRACKED.get(v);
        RimDrawable o = s != null ? s.overlay : null;
        if (o != null) {
            long now = android.os.SystemClock.uptimeMillis();
            // Several hooks tell us about the same opening (the tap, then openFolder twice):
            // the first one is the start, the rest are the same event.
            if (now - o.panelOpenAt < 600 && o.panelCloseAt == 0) {
                if (icon != null && o.opened == null) o.opened = new java.lang.ref.WeakReference<>(icon);
                return;
            }
            o.fly(now, true);
            o.opened = icon != null ? new java.lang.ref.WeakReference<>(icon) : null;
            o.panelOpenAt = now;
            o.panelCloseAt = 0;
            Report.event("folder: open signal");
            v.invalidate();
        }
    }

    /**
     * Before every frame of the launcher's window. The panel is drawn in the folder layer, and
     * the layer is not redrawn when something inside it changes: so while the panel shows,
     * this looks at the folder's icons, and has it drawn again when they moved, faded or left
     * (a folder closed by a way nobody told us about takes its panel with it). With no panel
     * on screen it is two field reads, and four times a second a look whether a folder is
     * showing without one.
     */
    static void panelWatch(View layer) {
        Spec s = TRACKED.get(layer);
        RimDrawable o = s != null ? s.overlay : null;
        if (o == null || o.panelFlying) return;                 // (flying, it redraws itself)
        long now = android.os.SystemClock.uptimeMillis();
        if (!o.panelShown) {
            if (now - o.panelWatched < 250 || now - o.panelLastDraw < 1000) return;
            o.panelWatched = now;
            if (o.folderShowing(layer)) layer.invalidate();
            return;
        }
        if (o.contentState(layer) != o.panelDrawnState) layer.invalidate();
    }

    /** The folder shown in this layer is closing: the panel goes back into its icon. */
    static void panelClosing(View v) {
        Spec s = TRACKED.get(v);
        RimDrawable o = s != null ? s.overlay : null;       // the panel animation lives there
        if (o != null && o.panelCloseAt == 0) {
            long now = android.os.SystemClock.uptimeMillis();
            o.fly(now, false);
            o.panelCloseAt = now;
            Report.event("folder: close signal");
            v.invalidate();
        }
    }

    static boolean tracked(View v) {
        return TRACKED.containsKey(v);
    }

    /** v is a folder icon's plate with our glass (see the plate section of RimDrawable). */
    static boolean isPlate(View v) {
        Spec s = TRACKED.get(v);
        return s != null && s.kind == FOLDER && v instanceof ImageView;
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
            if (kind == PANEL) {
                try {
                    panelTick(v, android.os.SystemClock.uptimeMillis());
                } catch (Throwable t) {
                    Report.error("folder panel", t);
                }
            }
            float radius = shape(v, dp);
            // (Whatever is decided below: a flying panel asks for its next frame itself.)
            if (kind == PANEL && panelFlying) v.postInvalidateOnAnimation();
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
                // (A folder layer is not a piece: its panel is one shape somewhere in it. The
                // folder's own icon, shown in that layer while it opens and closes, keeps its glass.)
                if (ps != null && ps.kind != PANEL && ps.overlay != null && ps.overlay.glassDrawn) {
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
                a = panelA;                                     // shape() worked it out with the box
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
                // Over the notification cards, the shade's clear button is glass over them,
                // not a hole through them to the home screen (see Layered).
                if (glassDrawn && kind == CLEAR) Layered.under(v, c, box, radius, sx, sy);
            }
            if (isPlate) {
                // A folder being dragged (DragGlass): its glass stays, and on Premium it shows the
                // icons it passes over, not just the wallpaper.
                View drag = DragGlass.dragOf(v);
                if (drag != null) {
                    DragGlass.drawn(drag, v, c, glassDrawn);
                    if (glassDrawn && Conf.tier >= 2) Layered.behind(v, drag, c, box, radius, sx, sy, g.alpha);
                }
                plate((ImageView) v, glassDrawn);
            }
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
        private boolean listWindow;
        /** PANEL: how visible the icons it wraps are right now (they fade in as a folder opens). */
        private float panelAlpha = 1f;

        // ---------------------------------------------------------------- an opened folder's panel
        //
        // Like iOS: the folder's own icon grows into the panel, and the panel goes back into it.
        //
        // What this launcher does by itself when a folder opens (read off a screen recording of
        // HyperOS 3, frame by frame, and off its folder layer in Diagnostics): the folder layer
        // holds a copy of the folder's icon, in the icon's place on screen. The copy's nine
        // little previews fly out to where the first nine icons of the folder will be, on a
        // spring, and fly back on closing; the folder's real icons stay hidden meanwhile and
        // take over once the copies have landed. The copy is drawn before the folder's own view.
        //
        // The panel used to be drawn inside that view, around the real icons wherever their
        // own (slower) animation had them, and shrunk some more by an animation of ours. So it
        // came after the flying icons, smaller than them, on top of them (it is glass: what is
        // under it is covered), and on closing it shrank towards its own middle, not the icon.
        //
        // Now it is one shape of our own, drawn in the folder layer behind everything in it:
        //
        //   - It is the folder icon's plate at one end (the icon the launcher opened the folder
        //     from, else the layer's copy of it; read each frame, wherever HyperOS has it), and
        //     the shape around the folder's icons at rest at the other. In between it is on a
        //     spring of its own, like HyperOS's.
        //   - Opening, the spring is about twice as quick as the icons' own: the panel is in
        //     place before they land in it.
        //   - Closing, it is about as quick as theirs (0.24 s, as measured), and the icons
        //     stay inside it all the way back.
        //   - Near the icon it fades (see dissolve()). The icon's plate is glass too, with a lit
        //     edge of its own: a panel still a little bigger than it, a few frames behind,
        //     showed as a second rim around the icon at the end of every closing (seen in a
        //     screen recording on HyperOS 3, frame by frame). Now the panel is gone by the
        //     time it gets that close, and the plate alone lands. Opening, the same at the
        //     start: the panel comes out of the plate rather than drawing a rim beside it.
        //   - Once open, it is the shape around the icons where the layout has them, placed
        //     as the folder's view is on screen, and as visible as the icons are. A look
        //     before every frame (Highlight.panelWatch) has it drawn again when that changes.
        //
        // Where no folder icon is found (another launcher version), it grows from its own
        // middle and fades in, as it always did.
        private static final float OPEN_RESPONSE = 0.14f, CLOSE_RESPONSE = 0.25f;
        /** Between these two points of the flight the panel dissolves into the icon's plate. */
        private static final float DISSOLVE_FROM = 0.04f, DISSOLVE_TO = 0.32f;
        /** After this long an opening is over: the panel follows the real icons from here. */
        private static final long SETTLE_MS = 450, BLEND_MS = 120;
        long panelOpenAt;
        long panelCloseAt;
        long panelLastDraw;
        /** The flight: 0 = in the folder's icon, 1 = open. A critically damped spring from (pFrom, pVel) to pTo. */
        private float pFrom, pVel, pTo, pOmega = 1f;
        private long pAt;

        private float panelA;
        boolean panelFlying;
        /** The panel was drawn (not empty, not see-through) the last time its shape was worked out. */
        boolean panelShown;
        /** What the folder's icons looked like when the open panel was last drawn (see contentState). */
        int panelDrawnState;
        long panelWatched;
        /** The folder icon this opening came from, as the launcher told us. */
        java.lang.ref.WeakReference<View> opened;
        private final RectF rest = new RectF(), restKept = new RectF(), drawnKept = new RectF(), inContent = new RectF();
        private final RectF icon = new RectF(), iconKept = new RectF();
        private float iconKeptRadius;
        private boolean fromSaid, backSaid;
        private final Matrix m2 = new Matrix();
        private static boolean copySaid;

        private float flightP(long now) {
            if (pAt == 0) return pTo;
            float t = (now - pAt) / 1000f, a = pFrom - pTo, b = pVel + pOmega * a;
            return pTo + (a + b * t) * (float) Math.exp(-pOmega * t);
        }

        private float flightV(long now) {
            if (pAt == 0) return 0f;
            float t = (now - pAt) / 1000f, a = pFrom - pTo, b = pVel + pOmega * a;
            return (b - pOmega * (a + b * t)) * (float) Math.exp(-pOmega * t);
        }

        /** A folder opens (or closes): the spring turns round from wherever it is right now. */
        void fly(long now, boolean open) {
            float p, vel = 0f;
            if (open) {
                // From its icon, unless it was on its way back there: then from where it is.
                boolean back = panelCloseAt > 0 && pAt != 0;
                p = back ? flightP(now) : 0f;
                if (back) vel = flightV(now);
                if (p < 0.05f) {                        // a new opening, maybe of another folder
                    iconKept.setEmpty();
                    drawnKept.setEmpty();
                    restKept.setEmpty();
                }
                fromSaid = false;
            } else {
                p = pAt != 0 ? flightP(now) : 0f;       // (closing with nothing ever opened: stays shut)
                vel = flightV(now);
                backSaid = false;
            }
            pFrom = Math.max(0f, Math.min(1f, p));
            pVel = vel;
            pTo = open ? 1f : 0f;
            pOmega = (float) (2 * Math.PI / (open ? OPEN_RESPONSE : CLOSE_RESPONSE));
            pAt = now;
        }

        /** Once per drawn frame, before the shape is worked out. */
        private void panelTick(View layer, long now) {
            // Where nobody tells us about folders opening, the panel drawing again after a
            // pause is an opening. On a launcher that does tell us, a pause means nothing (an
            // open folder is simply still until something in it moves); there the one case
            // left is a folder showing a good while after its panel was sent back (it was
            // opened, or never closed, by a way nobody told us about).
            boolean paused = now - panelLastDraw > 300;
            if (paused && now - panelOpenAt > 500
                    && (!openSignals || (panelCloseAt > 0 && now - panelCloseAt > 1000))
                    && folderShowing(layer)) {
                fly(now, true);
                opened = null;
                panelOpenAt = now;
                panelCloseAt = 0;
                Report.event("folder: panel drawn without an open signal");
            } else if (paused && now - panelOpenAt <= 500 && panelCloseAt == 0) {
                Report.event("folder: panel's first draw, " + (now - panelOpenAt) + " ms after the open signal");
            }
            panelLastDraw = now;
        }

        private View panelContent(View layer) {
            java.lang.ref.WeakReference<View> ref = PANEL_CONTENT.get(layer);
            View content = ref != null ? ref.get() : null;
            return content instanceof android.view.ViewGroup && layer instanceof android.view.ViewGroup
                    && content.isAttachedToWindow() ? content : null;
        }

        /** A folder is on screen in this layer: its view is shown, with icons one can see. (Changes box.) */
        boolean folderShowing(View layer) {
            View content = panelContent(layer);
            if (content == null || !content.isShown() || alphaUpTo(content, layer) < 0.5f) return false;
            float dp = content.getResources().getDisplayMetrics().density;
            return wrapIcons((android.view.ViewGroup) content, dp, false) && panelAlpha > 0.5f;
        }

        /**
         * The folder's icons as one number: how many one can see, where the layout has them,
         * how visible, and where their view is. Different number = the open panel is out of
         * date. (Changes box.)
         */
        int contentState(View layer) {
            View content = panelContent(layer);
            if (content == null || !content.isShown()) return 0;
            float dp = content.getResources().getDisplayMetrics().density;
            if (!wrapIcons((android.view.ViewGroup) content, dp, false)) return 1;
            return stateNow(content, layer);
        }

        /** Right after wrapIcons (the icons one can see): see contentState. */
        private int stateNow(View content, View layer) {
            int h = iconCount;
            h = 31 * h + Math.round(dl);
            h = 31 * h + Math.round(dt);
            h = 31 * h + Math.round(dr);
            h = 31 * h + Math.round(db);
            h = 31 * h + Math.round(panelAlpha * 20f);
            h = 31 * h + Math.round(alphaUpTo(content, layer) * 20f);
            h = 31 * h + Math.round(content.getTranslationX()) + 7 * Math.round(content.getTranslationY());
            h = 31 * h + Math.round(content.getScaleX() * 200f);
            return h == 0 || h == 1 ? 2 : h;
        }

        /** How see-through v is made by itself and the views between it and layer (1 = not at all). */
        private static float alphaUpTo(View v, View layer) {
            float a = 1f;
            Object w = v;
            for (int up = 0; w instanceof View && w != layer && up < 8; w = ((View) w).getParent(), up++) {
                a *= ((View) w).getAlpha();
            }
            return a;
        }

        /**
         * box = where the panel is this frame, in the layer's own coordinates; panelA = how
         * solid; returns its corner radius. Nothing but the time and the views is looked at, so
         * asking twice in a frame (the glass, then the overlay) gives the same answer.
         */
        private float panelShape(View layer, float dp) {
            panelA = 0f;
            panelFlying = false;
            panelShown = false;
            float radius = 0f;
            try {
                radius = panelBox(layer, dp);
            } catch (Throwable t) {
                // No panel rather than a failing draw: this runs inside the hook all glass goes through.
                Report.error("folder panel shape", t);
                box.setEmpty();
                panelFlying = false;
            }
            if (box.isEmpty() || panelA <= 0.01f) panelA = 0f;
            else panelShown = true;
            return radius;
        }

        private float panelBox(View layer, float dp) {
            View content = panelContent(layer);
            if (content == null) {
                box.setEmpty();
                return 0f;
            }
            if (pAt == 0) {                             // no folder has been opened yet
                box.setEmpty();
                return 0f;
            }
            long now = android.os.SystemClock.uptimeMillis();
            boolean closing = panelCloseAt > 0;
            long open = now - panelOpenAt;
            float p = Math.max(0f, Math.min(1f, flightP(now)));

            // Where the panel rests: around the folder's icons where the layout has them
            // (while a folder opens they are already there, see-through). Closing, it is the
            // shape the panel last had while open: the launcher takes the icons away at once.
            boolean got = content.isShown() && wrapIcons((android.view.ViewGroup) content, dp, false);
            int state = got ? stateNow(content, layer) : 0;
            float seen = panelAlpha;
            if (got) {
                inContent.set(box);
                got = layoutToLayer(content, layer, box);
            }
            if (closing) rest.set(!drawnKept.isEmpty() ? drawnKept : restKept);
            else if (got) rest.set(box);
            else rest.setEmpty();
            if (got && !closing) restKept.set(box);
            if (rest.isEmpty()) {
                // No icons (yet): no panel. A folder that has just been opened may not have
                // been laid out: look again on the next frames.
                panelFlying = !closing && open < 1000;
                box.setEmpty();
                return 0f;
            }
            float restRadius = Math.min(Math.min(rest.width(), rest.height()) * 0.2f, 36f * dp);

            if (!closing && open >= SETTLE_MS && p > 0.995f) {
                // Open: the same shape, placed as the folder's view is on screen right now
                // (HyperOS may move the whole folder), and as visible as its icons are. Eased
                // into from the resting place, should the two differ.
                box.set(inContent);
                if (!mapToLayer(content, layer, box)) {
                    box.setEmpty();
                    return 0f;
                }
                panelDrawnState = state;
                float k = Math.min(1f, (open - SETTLE_MS) / (float) BLEND_MS);
                if (k < 1f) lerp(rest, box, k, box);
                drawnKept.set(box);
                // For its first moments the real icons may still be on their way in: solid
                // meanwhile, and one more frame after that to see how visible they really are.
                panelFlying = open < 650;
                panelA = open < 600 ? 1f : seen * alphaUpTo(content, layer);
                return Math.min(Math.min(box.width(), box.height()) * 0.2f, 36f * dp);
            }

            // On its way: between the folder's icon and the resting shape.
            float iconRadius;
            int found = iconPlate((android.view.ViewGroup) layer, content, dp);
            if (found != 0) {
                iconKept.set(icon);
                iconRadius = iconKeptRadius = Math.min(Math.min(icon.width(), icon.height()) * 0.25f, 22f * dp);
                if (!fromSaid && !closing) {
                    fromSaid = true;
                    Report.event("folder: panel leaves " + (found == 1 ? "the folder's icon" : "the layer's copy of the folder's icon")
                            + " (" + Math.round(icon.width() / dp) + "x" + Math.round(icon.height() / dp) + " at "
                            + Math.round(icon.left / dp) + "," + Math.round(icon.top / dp) + ") for "
                            + Math.round(rest.width() / dp) + "x" + Math.round(rest.height() / dp) + " at "
                            + Math.round(rest.left / dp) + "," + Math.round(rest.top / dp) + " (dp)");
                }
            } else if (!iconKept.isEmpty()) {
                icon.set(iconKept);                     // not there this frame: where it last was
                iconRadius = iconKeptRadius;
            } else {
                // No icon to come from: from its own middle, as it always did.
                icon.set(rest);
                icon.inset(rest.width() * 0.30f, rest.height() * 0.30f);
                iconRadius = restRadius;
                if (!fromSaid && !closing && now - pAt > 80) {
                    fromSaid = true;
                    Report.event("folder: no folder icon to come from, the panel grows from its own middle");
                }
            }
            lerp(icon, rest, p, box);
            boolean fromIcon = found != 0 || !iconKept.isEmpty();
            if (closing) {
                panelFlying = p > 0.002f && now - panelCloseAt < 1500;
                panelA = !panelFlying ? 0f : fromIcon ? dissolve(p) : p;
                if (!panelFlying && !backSaid) {
                    backSaid = true;
                    Report.event("folder: panel back in the icon, " + (now - panelCloseAt) + " ms after the close signal");
                }
            } else {
                panelFlying = true;
                // The icon may not be in its place on the very first frame: nothing for a
                // moment rather than a panel in the wrong one.
                panelA = !fromIcon && now - pAt < 50 ? 0f : fromIcon ? dissolve(p) : p;
                if (!copySaid && now - pAt > 60) {
                    copySaid = true;
                    describeCopy((android.view.ViewGroup) layer, content, dp);
                }
            }
            return iconRadius + (restRadius - iconRadius) * p;
        }

        /** How solid the panel is at point p of its flight: none in the icon, fully from DISSOLVE_TO on. */
        private static float dissolve(float p) {
            float x = Math.max(0f, Math.min(1f, (p - DISSOLVE_FROM) / (DISSOLVE_TO - DISSOLVE_FROM)));
            return x * x * (3f - 2f * x);
        }

        private static void lerp(RectF a, RectF b, float t, RectF out) {
            out.set(a.left + (b.left - a.left) * t, a.top + (b.top - a.top) * t,
                    a.right + (b.right - a.right) * t, a.bottom + (b.bottom - a.bottom) * t);
        }

        /** r, in content's coordinates, to layer's: by where the layout put content, animations left out. */
        private static boolean layoutToLayer(View content, View layer, RectF r) {
            float x = 0f, y = 0f;
            View w = content;
            for (int up = 0; w != layer; up++) {
                android.view.ViewParent par = w.getParent();
                if (!(par instanceof View) || up > 8) return false;
                x += w.getLeft() - ((View) par).getScrollX();
                y += w.getTop() - ((View) par).getScrollY();
                w = (View) par;
            }
            r.offset(x - content.getScrollX(), y - content.getScrollY());
            return true;
        }

        /** r, in from's coordinates, to layer's: as both are on screen this frame (animations included). */
        private boolean mapToLayer(View from, View layer, RectF r) {
            m.reset();
            from.transformMatrixToGlobal(m);
            m2.reset();
            layer.transformMatrixToGlobal(m2);
            if (!m2.invert(m2)) return false;
            m.postConcat(m2);
            r.offset(-from.getScrollX(), -from.getScrollY());
            m.mapRect(r);
            return !r.isEmpty();
        }

        /**
         * icon = the plate the panel comes out of and goes back into, in layer's coordinates,
         * wherever HyperOS has it this frame (it scales the home screen back a little while a
         * folder is open). 1 = of the folder icon the launcher named when the folder opened,
         * 2 = of the copy of it that the folder layer shows while a folder opens and closes,
         * 0 = neither is there.
         */
        private int iconPlate(android.view.ViewGroup layer, View content, float dp) {
            View from = opened != null ? opened.get() : null;
            if (from != null && from.isAttachedToWindow() && from.getWidth() > 0 && plateOf(from, layer, dp)) return 1;
            for (int i = 0; i < layer.getChildCount(); i++) {
                View ch = layer.getChildAt(i);
                if (ch == content || ch.getVisibility() != View.VISIBLE || ch.getWidth() <= 0) continue;
                if (plateOf(ch, layer, dp)) return 2;
            }
            return 0;
        }

        private boolean plateOf(View folderIcon, View layer, float dp) {
            View img = iconImage(folderIcon);
            if (img == null || img.getWidth() <= 0 || !img.isAttachedToWindow()) return false;
            pictureRect(img);
            icon.set(iconRect);
            if (!mapToLayer(img, layer, icon)) return false;
            // Something else entirely (a full-screen picture, a dot): not a folder's plate.
            return icon.width() >= 24 * dp && icon.height() >= 24 * dp
                    && icon.width() <= layer.getWidth() * 0.8f && icon.height() <= layer.getHeight() * 0.8f;
        }

        /**
         * Diagnostics, once: what the copy of the folder's icon is made of while it flies (its
         * previews with their scale and place), for tying the panel to them one day.
         */
        private void describeCopy(android.view.ViewGroup layer, View content, float dp) {
            try {
                StringBuilder b = new StringBuilder();
                for (int i = 0; i < layer.getChildCount(); i++) {
                    View ch = layer.getChildAt(i);
                    if (ch == content || ch.getVisibility() != View.VISIBLE || ch.getWidth() <= 0 || iconImage(ch) == null) continue;
                    View img = iconImage(ch);
                    b.append(ch.getClass().getSimpleName()).append(" s").append(Math.round(ch.getScaleX() * 100))
                            .append(" a").append(Math.round(ch.getAlpha() * 100)).append(", plate ")
                            .append(img.getClass().getSimpleName()).append(" a").append(Math.round(img.getAlpha() * 100))
                            .append(" s").append(Math.round(img.getScaleX() * 100)).append("; ");
                    describeLeaves(ch, 0, b, dp, new int[1]);
                    break;
                }
                Report.put("home.folder_copy", b.length() > 0 ? b.toString() : "none");
            } catch (Throwable t) {
                Report.error("folder copy", t);
            }
        }

        private static void describeLeaves(View v, int depth, StringBuilder b, float dp, int[] said) {
            if (depth > 7 || said[0] >= 4 || b.length() > 360) return;
            if (v instanceof android.view.ViewGroup) {
                android.view.ViewGroup g = (android.view.ViewGroup) v;
                if (g.getScaleX() != 1f || g.getTranslationX() != 0f || g.getTranslationY() != 0f) {
                    b.append(g.getClass().getSimpleName()).append(" s").append(Math.round(g.getScaleX() * 100)).append(" t")
                            .append(Math.round(g.getTranslationX() / dp)).append(',').append(Math.round(g.getTranslationY() / dp)).append("; ");
                }
                for (int i = 0; i < g.getChildCount(); i++) describeLeaves(g.getChildAt(i), depth + 1, b, dp, said);
            } else if (v.getClass().getName().contains("Preview")) {
                said[0]++;
                b.append(v.getClass().getSimpleName()).append(' ').append(Math.round(v.getWidth() / dp)).append("dp s")
                        .append(Math.round(v.getScaleX() * 100)).append(" t").append(Math.round(v.getTranslationX() / dp)).append(',')
                        .append(Math.round(v.getTranslationY() / dp)).append(" a").append(Math.round(v.getAlpha() * 100))
                        .append(v.getVisibility() == View.VISIBLE ? "" : " hidden").append("; ");
            }
        }

        /**
         * box = the shape around host's icons. pictures: measure the icon pictures only (dock);
         * otherwise the whole icon with its label (an opened folder).
         */
        private boolean wrapIcons(android.view.ViewGroup host, float dp, boolean pictures) {
            iconCount = 0;
            panelAlpha = 0f;
            listWindow = false;
            collectIcons(host, 0f, 0f, 0, pictures, 0f, host.getHeight());
            if (iconCount == 0) return false;
            // (A scrolling list's window already has some room around the icons at rest: with
            // less added, the panel is the size it is for a folder that doesn't scroll.)
            float padX = (pictures ? 14 : 16) * dp, padY = (pictures ? 13 : listWindow ? 10 : 16) * dp;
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

        /**
         * top..bottom = the part of g one can see, in the host's coordinates (an opened folder
         * only). A folder with more icons than fit scrolls: its list moves the icons themselves
         * and cuts them off at its own edges. Measured as they are, the shape followed them up
         * and down, over the folder's name and off the list's end. So an icon counts only as
         * far as it shows, and a list that scrolls counts as a whole: the panel is the list's
         * window, and holds still while the icons move in it.
         */
        private void collectIcons(android.view.ViewGroup g, float ox, float oy, int depth, boolean pictures,
                float top, float bottom) {
            int before = iconCount;
            boolean scrolls = !pictures && depth > 0 && (g.canScrollVertically(1) || g.canScrollVertically(-1));
            for (int i = 0; i < g.getChildCount(); i++) {
                View ch = g.getChildAt(i);
                if (ch.getVisibility() != View.VISIBLE || ch.getWidth() <= 0) continue;
                float l = ox + ch.getLeft(), t = oy + ch.getTop();
                if (!pictures && (t + ch.getHeight() <= top || t >= bottom)) {
                    scrolls = true;                     // scrolled out of sight
                    continue;
                }
                if (isIcon(ch)) {
                    // Where the layout has it, not where its own animation does: a pressed or
                    // dragged icon must not make the shape twitch. For an opened folder this
                    // is also the shape it will have once open: while a folder opens, its real
                    // icons are already there, see-through, with copies of them flying in (a
                    // folder's panel flies on a spring of its own, see the panel section).
                    float il = l, it = t, ir = l + ch.getWidth(), ib = t + ch.getHeight();
                    if (!pictures) panelAlpha = Math.max(panelAlpha, ch.getAlpha());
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
                    if (!pictures && (it < top || ib > bottom)) {
                        scrolls = true;                 // cut off at the list's edge
                        it = Math.max(it, top);
                        ib = Math.min(ib, bottom);
                    }
                    if (iconCount == 0) {
                        dl = il; dt = it; dr = ir; db = ib;
                    } else {
                        dl = Math.min(dl, il); dt = Math.min(dt, it); dr = Math.max(dr, ir); db = Math.max(db, ib);
                    }
                    iconCount++;
                } else if (ch instanceof android.view.ViewGroup && depth < (pictures ? 3 : 5)) {
                    collectIcons((android.view.ViewGroup) ch, l - ch.getScrollX(), t - ch.getScrollY(), depth + 1, pictures,
                            Math.max(top, t), Math.min(bottom, t + ch.getHeight()));
                }
            }
            if (scrolls && iconCount > before) {
                dt = Math.min(dt, top);
                db = Math.max(db, bottom);
                listWindow = true;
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
                // (Without glass nothing else redraws a folder's panel while it flies.)
                if (kind == PANEL && panelFlying) v.postInvalidateOnAnimation();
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
            if (kind == PANEL) return panelShape(v, dp);     // (no icons found: an empty box, no panel)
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
