package io.github.najip.hyperlumen.hook;

import android.graphics.Canvas;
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
 * Glass over glass: the notification shade's "clear all" button, over the notification cards.
 *
 * Every piece of glass shows a picture of what is behind the shade (Backdrop), and the cards
 * are not in that picture: the shade's own window is left out of it on purpose. So where the
 * button sat over a card, its glass showed the home screen under the whole shade (the dock's
 * icons, magnified) as if the card weren't there: a hole through the card. Seen in a screen
 * recording on HyperOS 3, with the list pulled down under the button.
 *
 * Now the button draws, right over its own glass, the cards that are under it, frosted: the
 * notification list's rows, drawn again from what they already drew this frame (their
 * RenderNodes, the way Android's own GhostView draws a view in a second place), blurred and
 * cut to the disc. Where no card is under it, nothing is drawn and its glass is as before;
 * where a card's edge crosses it, the edge shows, soft. The rows' places are read by the GPU
 * at the time it draws, so the cards slide under the button with the list, frame by frame.
 *
 * Only the button's own window is read, and only its views. Anything unexpected (no list
 * found, a call missing on this ROM) and the button keeps the glass it had.
 */
final class Layered {
    private static final class State {
        final RenderNode node = new RenderNode("HyperLumen-layered");
        float blur = -1f;
        int seen;
        boolean watching;
    }

    private static final Map<View, State> STATES = new WeakHashMap<>();
    private static WeakReference<ViewGroup> listRef;
    private static Method displayList;
    private static boolean broken;
    private static int fails;
    private static String said;
    private static final Matrix M = new Matrix(), INV = new Matrix();
    private static final Path CLIP = new Path();

    /**
     * Right after the button's own glass, on its canvas (in its drawBackground). disc = the
     * glass's place in the button's own coordinates, radius its corners; sx, sy = the canvas's
     * offset from them (the view's scroll).
     */
    static void under(View button, Canvas c, RectF disc, float radius, float sx, float sy) {
        if (broken || !(c instanceof RecordingCanvas) || !c.isHardwareAccelerated()) return;
        try {
            ViewGroup list = list(button);
            if (list == null) {
                say("no notification list found in the button's window");
                return;
            }
            State st = STATES.get(button);
            if (st == null) {
                st = new State();
                STATES.put(button, st);
            }
            watch(button, st, list);
            int w = button.getWidth(), h = button.getHeight();
            if (w <= 0 || h <= 0) return;
            if (!INV.isIdentity()) INV.reset();
            button.transformMatrixToGlobal(INV);
            if (!INV.invert(INV)) return;
            // The list's own coordinates (its children sit at left - scroll in them) to the button's.
            M.reset();
            list.transformMatrixToGlobal(M);
            M.preTranslate(-list.getScrollX(), -list.getScrollY());
            M.postConcat(INV);

            RenderNode node = st.node;
            node.setPosition(0, 0, w, h);
            RecordingCanvas rc = node.beginRecording(w, h);
            int drawn = 0;
            try {
                rc.concat(M);
                for (int i = 0; i < list.getChildCount(); i++) {
                    View ch = list.getChildAt(i);
                    // (Never the button itself, nor anything it is inside: that would draw itself.)
                    if (ch.getVisibility() != View.VISIBLE || ch.getAlpha() <= 0f || ch.getWidth() <= 0 || inside(button, ch)) continue;
                    RenderNode rn = (RenderNode) displayList.invoke(ch);
                    if (rn == null || !rn.hasDisplayList()) continue;
                    rc.drawRenderNode(rn);
                    drawn++;
                }
            } finally {
                node.endRecording();
            }
            st.seen = signature(list);
            if (drawn == 0) return;
            float dp = button.getResources().getDisplayMetrics().density;
            // As frosted as the glass itself is set to be: the cards' words become light and shade.
            float blur = (6f + 10f * Conf.frost) * dp;
            if (blur != st.blur) {
                st.blur = blur;
                node.setRenderEffect(RenderEffect.createBlurEffect(blur, blur, Shader.TileMode.DECAL));
            }
            int save = c.save();
            try {
                c.translate(sx, sy);
                CLIP.rewind();
                CLIP.addRoundRect(disc, radius, radius, Path.Direction.CW);
                c.clipPath(CLIP);
                ((RecordingCanvas) c).drawRenderNode(node);
            } finally {
                c.restoreToCount(save);
            }
            fails = 0;
            say("glass over the notification cards under it (" + list.getClass().getSimpleName() + ", " + drawn + " row(s))");
        } catch (Throwable t) {
            if (++fails >= 3) {
                broken = true;
                Report.put("shade.clear_layered", "off: " + t);
            }
            Report.error("clear button over cards", t);
        }
    }

    /** The notification list in the button's window: the parent of the cards' rows. */
    private static ViewGroup list(View button) throws Exception {
        if (displayList == null) {
            // Hidden, but stable since Android 5: what GhostView and every view's parent call.
            displayList = View.class.getDeclaredMethod("updateDisplayListIfDirty");
            displayList.setAccessible(true);
        }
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

    private static boolean inside(View button, View ancestor) {
        for (ViewParent p = button.getParent(); p instanceof View; p = p.getParent()) {
            if (p == ancestor) return true;
        }
        return button == ancestor;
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

    private static void say(String what) {
        if (what.equals(said)) return;
        said = what;
        Report.put("shade.clear_layered", what);
    }

    private Layered() {
    }
}
