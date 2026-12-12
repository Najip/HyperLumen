package io.github.najip.hyperlumen.hook;

import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Matrix;
import android.graphics.Path;
import android.graphics.RecordingCanvas;
import android.graphics.RectF;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.Shader;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Glass over things in its own window: what a piece of glass sits on, when that is not in the
 * picture behind it.
 *
 * Every piece of glass shows a picture of what is behind its whole window (Backdrop): the home
 * screen behind the shade, or the wallpaper behind the launcher. Things in the same window are
 * not in it. So a piece of glass over them showed what is behind them instead, as if they
 * weren't there. Two such pieces:
 *
 *  - The notification shade's "clear all" button, over the notification cards (under()). Its
 *    glass showed the home screen under the whole shade (the dock's icons, magnified): a hole
 *    through the card. Seen in a screen recording on HyperOS 3, with the list pulled down under
 *    the button.
 *  - A folder being dragged on the home screen (behind(), Premium only, see DragGlass). Its
 *    glass showed only the wallpaper, never the icons it passes over.
 *
 * Now such a piece draws, right over its own glass, what is under it, frosted: those views,
 * drawn again from what they already drew this frame (their RenderNodes, the way Android's own
 * GhostView draws a view in a second place), blurred, coloured like the glass, and cut to its
 * shape. Where nothing is under it, nothing is drawn and its glass is as before. Where an edge
 * crosses it, the edge shows, soft. Where things are is read by the GPU when it draws, so they
 * slide under the glass frame by frame.
 *
 * Only the piece's own window is read, and only its views. Anything unexpected (a call missing
 * on this ROM, a view that can't be drawn) and the piece keeps the glass it had.
 */
final class Layered {
    private static final class State {
        final RenderNode node = new RenderNode("HyperLumen-layered");
        float blur = -1f;
        int effectGen = -1;
        boolean effectNight;
        int seen;
        boolean watching;
    }

    private static final Map<View, State> STATES = new WeakHashMap<>();
    private static WeakReference<ViewGroup> listRef;
    private static Method displayList;
    private static boolean broken;
    private static int fails;
    private static String said, saidDrag;
    private static final Matrix M = new Matrix(), INV = new Matrix();
    private static final Path CLIP = new Path();
    private static final RectF SHAPE = new RectF();
    private static final ViewGroup[] LEVEL = new ViewGroup[4];
    private static final int[] UPTO = new int[4];

    // ---------------------------------------------------------------- the shade's clear button

    /**
     * Right after the clear button's own glass, on its canvas (in its drawBackground). disc =
     * the glass's place in the button's own coordinates, radius its corners; sx, sy = the
     * canvas's offset from them (the view's scroll).
     */
    static void under(View button, Canvas c, RectF disc, float radius, float sx, float sy) {
        if (broken || !(c instanceof RecordingCanvas) || !c.isHardwareAccelerated()) return;
        try {
            ViewGroup list = list(button);
            if (list == null) {
                say("no notification list found in the button's window");
                return;
            }
            State st = state(button);
            watch(button, st, list);
            LEVEL[0] = list;
            UPTO[0] = list.getChildCount();
            float dp = button.getResources().getDisplayMetrics().density;
            // As frosted as the glass itself is set to be: the cards' words become light and shade.
            int drawn = draw(button, c, st, 1, disc, radius, 0f, sx, sy, (6f + 10f * Conf.frost) * dp, 1f, false);
            st.seen = signature(list);
            if (drawn > 0) {
                fails = 0;
                say("glass over the notification cards under it (" + list.getClass().getSimpleName() + ", " + drawn + " row(s))");
            }
        } catch (Throwable t) {
            failed("clear button over cards", t);
        }
    }

    /** The notification list in the button's window: the parent of the cards' rows. */
    private static ViewGroup list(View button) throws Exception {
        resolve();
        ViewGroup had = listRef != null ? listRef.get() : null;
        if (had != null && had.isAttachedToWindow() && had.getRootView() == button.getRootView()) return had;
        View card = NotifHook.anyCard(button);
        if (card == null) return null;
        View v = card;
        for (int up = 0; up < 8; up++) {
            ViewParent p = v.getParent();
            if (!(p instanceof ViewGroup)) break;
            if (p.getClass().getName().endsWith("StackScrollLayout")) {
                listRef = new WeakReference<>((ViewGroup) p);
                return (ViewGroup) p;
            }
            v = (View) p;
        }
        return null;
    }

    /** The list's rows as one number: which are shown. */
    private static int signature(ViewGroup list) {
        int h = list.getChildCount();
        for (int i = 0; i < list.getChildCount(); i++) {
            View ch = list.getChildAt(i);
            h = 31 * h + System.identityHashCode(ch) + (ch.getVisibility() == View.VISIBLE ? 1 : 0);
        }
        return h;
    }

    /**
     * Where the rows are is read when the GPU draws, so a list that scrolls needs nothing from
     * us. A row that comes or goes does: before each frame, while the button is on screen, the
     * rows are compared with the ones it drew, and it is drawn again when they differ.
     */
    private static void watch(final View button, final State st, final ViewGroup list) {
        if (st.watching) return;
        st.watching = true;
        final WeakReference<View> b = new WeakReference<>(button);
        final WeakReference<ViewGroup> l = new WeakReference<>(list);
        button.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                View bt = b.get();
                ViewGroup ls = l.get();
                if (bt == null || ls == null) return true;
                try {
                    if (bt.isShown() && signature(ls) != st.seen) bt.invalidate();
                } catch (Throwable ignored) {
                }
                return true;
            }
        });
    }

    // ---------------------------------------------------------------- a dragged folder

    /**
     * Right after a dragged folder's plate glass (Premium). plate = the folder icon's plate,
     * inside dragView; shape = its glass in the plate's own coordinates. What is drawn: every
     * view drawn before the DragView in its window, up to four levels up (the home screen's
     * pages, the dock, a widget), as it is right now; the icon being dragged is not among them.
     */
    static void behind(View plate, View dragView, Canvas c, RectF shape, float radius, float sx, float sy, float alpha) {
        if (broken || !(c instanceof RecordingCanvas) || !c.isHardwareAccelerated()) return;
        try {
            resolve();
            int levels = 0;
            View el = dragView;
            for (; levels < LEVEL.length; levels++) {
                ViewParent p = el.getParent();
                if (!(p instanceof ViewGroup)) break;
                ViewGroup g = (ViewGroup) p;
                LEVEL[levels] = g;
                UPTO[levels] = g.indexOfChild(el);
                el = g;
            }
            if (levels == 0) return;
            State st = state(plate);
            float dp = plate.getResources().getDisplayMetrics().density;
            // Lighter than the frost of a panel's glass: the icons stay icons, softened. The
            // glass's own lit edge stays clear of them.
            float edge = Math.max(1f, Conf.strokeWidth * 1.2f * dp) + dp;
            int drawn = draw(plate, c, st, levels, shape, radius, edge, sx, sy, (3f + 6f * Conf.frost) * dp, alpha, true);
            if (drawn > 0) {
                fails = 0;
                String what = "the icons under the dragged folder show through its glass (" + drawn + " view(s), "
                        + levels + " level(s) up from " + dragView.getClass().getSimpleName() + ")";
                if (!what.equals(saidDrag)) {
                    saidDrag = what;
                    Report.put("home.drag_layered", what);
                }
            }
        } catch (Throwable t) {
            failed("dragged folder over the home screen", t);
        }
    }

    // ---------------------------------------------------------------- shared

    private static void resolve() throws Exception {
        if (displayList != null) return;
        // Hidden, but stable since Android 5: what GhostView and every view's parent call.
        Method m = View.class.getDeclaredMethod("updateDisplayListIfDirty");
        m.setAccessible(true);
        displayList = m;
    }

    private static State state(View host) {
        State st = STATES.get(host);
        if (st == null) {
            st = new State();
            STATES.put(host, st);
        }
        return st;
    }

    /**
     * Records LEVEL[0..levels-1]'s children (each up to UPTO, outermost level first, so the
     * innermost ends up on top) into st's node, as they are on screen relative to host, and
     * draws it on c blurred and cut to shape (inset by inset). glassy: coloured like the
     * launcher's glass (its saturation and veil). Returns how many views were drawn.
     */
    private static int draw(View host, Canvas c, State st, int levels, RectF shape, float radius, float inset,
            float sx, float sy, float blur, float alpha, boolean glassy) throws Exception {
        int w = host.getWidth(), h = host.getHeight();
        if (w <= 0 || h <= 0) return 0;
        INV.reset();
        host.transformMatrixToGlobal(INV);
        if (!INV.invert(INV)) return 0;
        RenderNode node = st.node;
        node.setPosition(0, 0, w, h);
        RecordingCanvas rc = node.beginRecording(w, h);
        int drawn = 0;
        try {
            for (int lv = levels - 1; lv >= 0; lv--) {
                ViewGroup g = LEVEL[lv];
                // That level's own coordinates (its children sit at left - scroll in them) to host's.
                M.reset();
                g.transformMatrixToGlobal(M);
                M.preTranslate(-g.getScrollX(), -g.getScrollY());
                M.postConcat(INV);
                int save = rc.save();
                rc.concat(M);
                int upTo = Math.min(UPTO[lv], g.getChildCount());
                for (int i = 0; i < upTo; i++) {
                    View ch = g.getChildAt(i);
                    // (Never the host itself, nor anything it is inside: that would draw itself.)
                    if (ch.getVisibility() != View.VISIBLE || ch.getAlpha() <= 0f || ch.getWidth() <= 0 || inside(host, ch)) continue;
                    RenderNode rn = (RenderNode) displayList.invoke(ch);
                    if (rn == null || !rn.hasDisplayList()) continue;
                    rc.drawRenderNode(rn);
                    drawn++;
                }
                rc.restoreToCount(save);
            }
        } finally {
            node.endRecording();
            for (int i = 0; i < LEVEL.length; i++) LEVEL[i] = null;
        }
        if (drawn == 0) return 0;
        boolean night = (host.getResources().getConfiguration().uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        if (blur != st.blur || (glassy && (st.effectGen != Conf.gen || st.effectNight != night))) {
            st.blur = blur;
            st.effectGen = Conf.gen;
            st.effectNight = night;
            RenderEffect fx = RenderEffect.createBlurEffect(blur, blur, Shader.TileMode.DECAL);
            if (glassy) fx = RenderEffect.createColorFilterEffect(new ColorMatrixColorFilter(glassColour(night)), fx);
            node.setRenderEffect(fx);
        }
        node.setAlpha(Math.max(0f, Math.min(1f, alpha)));
        int save = c.save();
        try {
            c.translate(sx, sy);
            SHAPE.set(shape);
            SHAPE.inset(inset, inset);
            float r = Math.max(0f, radius - inset);
            CLIP.rewind();
            CLIP.addRoundRect(SHAPE, r, r, Path.Direction.CW);
            c.clipPath(CLIP);
            ((RecordingCanvas) c).drawRenderNode(node);
        } finally {
            c.restoreToCount(save);
        }
        return drawn;
    }

    /**
     * What the launcher's glass does to the wallpaper (GlassLayer: saturation 1.25 + 0.2 x
     * clarity, a white veil of 8% at night and 14% by day), done to what is under it as well, so
     * the two read as one glass.
     */
    private static ColorMatrix glassColour(boolean night) {
        ColorMatrix cm = new ColorMatrix();
        cm.setSaturation(1.25f + 0.2f * Conf.clarity);
        float veil = night ? 0.08f : 0.14f, keep = 1f - veil, add = 255f * veil;
        cm.postConcat(new ColorMatrix(new float[]{
                keep, 0, 0, 0, add,
                0, keep, 0, 0, add,
                0, 0, keep, 0, add,
                0, 0, 0, 1, 0}));
        return cm;
    }

    private static boolean inside(View host, View ancestor) {
        for (ViewParent p = host.getParent(); p instanceof View; p = p.getParent()) {
            if (p == ancestor) return true;
        }
        return host == ancestor;
    }

    private static void failed(String what, Throwable t) {
        if (++fails >= 3) {
            broken = true;
            Report.put("layered", "off: " + t);
        }
        Report.error(what, t);
    }

    private static void say(String what) {
        if (what.equals(said)) return;
        said = what;
        Report.put("shade.clear_layered", what);
    }

    private Layered() {
    }
}
