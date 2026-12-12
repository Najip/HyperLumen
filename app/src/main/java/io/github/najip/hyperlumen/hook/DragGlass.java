package io.github.najip.hyperlumen.hook;

import android.graphics.Canvas;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;

/**
 * A folder being dragged on the home screen keeps its glass.
 *
 * While an icon is dragged, the launcher shows it in a DragView: a view of its own in the drag
 * layer that follows the finger (com.miui.home.launcher.DragView, with getContent(),
 * getDragInfo(), showWithAnim() and remove(), as other modules and a disassembly of HyperOS 3's
 * launcher show). Its folder icon is a real one, with HyperLumen's plate glass in it. But the
 * glass never came: the folder turned into HyperOS's dark plate for as long as it was dragged
 * (seen in a screen recording on HyperOS 3). Other modules that put a blur behind a dragged
 * folder give the DragView a hardware layer first: it draws in software otherwise, and a
 * shader (ours, or HyperOS's own blur) can't run on a software canvas. So:
 *
 *  - When a DragView shows with a folder's glass inside, it gets a hardware layer (only if it
 *    had a software one). Should something give it a software layer again later, the plate's
 *    next draw notices (no glass on a software canvas) and puts the hardware layer back.
 *  - On Premium the glass also shows what it passes over: the icons and widgets under the
 *    folder, frosted, the way the glass would bend them (Layered.behind). Without it, the glass
 *    shows only the wallpaper, as every launcher glass does.
 *
 * What the DragView turned out to be is in Diagnostics (home.drag_view), so a launcher that
 * builds it differently can be read from there.
 */
final class DragGlass {
    private static WeakReference<View> current;
    private static Class<?> dragClass;
    private static Method content;
    private static boolean said, healed;

    static void install(ClassLoader cl) {
        Class<?> c = X.cls("com.miui.home.launcher.DragView", cl);
        if (c == null || !View.class.isAssignableFrom(c)) {
            Report.put("home.drag", "DragView not found: a dragged folder looks as HyperOS draws it");
            return;
        }
        dragClass = c;
        content = X.method(c, "getContent");
        X.Hook shown = new X.Hook() {
            @Override
            public boolean skip(Object self) {
                return !Conf.master || !Conf.folder;
            }

            @Override
            public void after(X.Call call) {
                shown((View) call.self);
            }
        };
        int n = X.hookAll(c, "showWithAnim", shown);
        // (No showWithAnim on this launcher: the first draw of a DragView is its showing.)
        if (n == 0) n = X.hookAllUp(c, "onAttachedToWindow", shown);
        int r = X.hookAll(c, "remove", new X.Hook() {
            @Override
            public void before(X.Call call) {
                View had = current != null ? current.get() : null;
                if (had == call.self) current = null;
            }
        });
        Report.put("home.drag", n > 0 ? "hooked " + c.getName() + " (" + n + " show, " + r + " remove)" : "no way to see it show");
    }

    private static void shown(final View dv) {
        if (dragClass == null || !dragClass.isInstance(dv)) return;
        current = new WeakReference<>(dv);
        check(dv);
        // Its content may only arrive (or be laid out) once it is on screen.
        dv.post(X.guard("drag view", () -> check(dv)));
    }

    /** A software-drawn DragView with a folder's glass in it gets a hardware layer. */
    private static void check(View dv) {
        View plate = plateIn(dv, 0);
        int was = dv.getLayerType();
        boolean fix = plate != null && was == View.LAYER_TYPE_SOFTWARE && Highlight.on(plate) && Conf.glassOn();
        if (fix) dv.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        if (said && !fix) return;
        said = true;
        Object in = null;
        try {
            if (content != null) in = content.invoke(dv);
        } catch (Throwable ignored) {
        }
        Report.put("home.drag_view", dv.getClass().getSimpleName() + " (" + dv.getClass().getSuperclass().getSimpleName()
                + "), layer " + layer(was) + (fix ? " -> hardware" : "") + ", content "
                + (in != null ? in.getClass().getSimpleName() : "?") + ", folder glass inside: " + (plate != null ? "yes" : "no"));
    }

    private static View plateIn(View v, int depth) {
        if (Highlight.isPlate(v)) return v;
        if (!(v instanceof ViewGroup) || depth > 6) return null;
        ViewGroup g = (ViewGroup) v;
        for (int i = 0; i < g.getChildCount(); i++) {
            View p = plateIn(g.getChildAt(i), depth + 1);
            if (p != null) return p;
        }
        return null;
    }

    /** The DragView v is being dragged in, or null (two field reads when nothing is dragged). */
    static View dragOf(View v) {
        View dv = current != null ? current.get() : null;
        if (dv == null) return null;
        ViewParent p = v.getParent();
        for (int up = 0; up < 8 && p instanceof View; up++, p = p.getParent()) {
            if (p == dv) return dv;
        }
        return null;
    }

    /**
     * A plate inside a DragView was drawn (with glass or without). Without, on a software
     * canvas: the DragView was given a software layer after all; the hardware one goes back,
     * from the next frame on (a view's layer can't change while it draws).
     */
    static void drawn(final View dv, View plate, Canvas c, boolean glass) {
        if (glass || c.isHardwareAccelerated() || dv.getLayerType() != View.LAYER_TYPE_SOFTWARE) return;
        if (!Highlight.on(plate) || !Conf.glassOn()) return;
        dv.post(X.guard("drag view layer", () -> {
            if (dv.getLayerType() != View.LAYER_TYPE_SOFTWARE) return;
            dv.setLayerType(View.LAYER_TYPE_HARDWARE, null);
            dv.invalidate();
        }));
        if (!healed) {
            healed = true;
            Report.event("drag: the dragged folder was drawn in software again, hardware layer put back");
        }
    }

    private static String layer(int t) {
        return t == View.LAYER_TYPE_SOFTWARE ? "software" : t == View.LAYER_TYPE_HARDWARE ? "hardware" : "none";
    }

    private DragGlass() {
    }
}
