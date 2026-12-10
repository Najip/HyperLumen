package io.github.najip.hyperlumen.hook;

import android.content.Context;
import android.view.MotionEvent;
import android.view.View;
import android.widget.TextView;

import org.luckypray.dexkit.query.matchers.ClassMatcher;
import org.luckypray.dexkit.query.matchers.MethodMatcher;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Control center (it lives in the miui.systemui.plugin APK, loaded inside SystemUI).
 *
 * How we find the glass pieces, most reliable first:
 *  1. Stock HyperOS 3 gives every control center piece (tiles, cards, sliders, media card) its
 *     frosted look with MIUI's blended blur: View.setMiBackgroundBlendColors. That method is in
 *     the framework, so hooking it catches every piece without knowing its class, including
 *     ones a ROM or theme adds. We keep only views that belong to the control center.
 *  2. The stock classes themselves (QSTileItemIconView, QSCardItemView, MainPanelItemViewHolder),
 *     as a fallback for builds where the blend call is missing or renamed.
 *  3. miuix's HyperMaterialUtils / HyperBloomStrokeUtils. On stock HyperOS 3 these are mostly
 *     unused by control center (they're what HyperOS 4 and some CC mods use), which is why the
 *     first version, hooking only these, showed nothing there.
 *
 * Blend colors are set again on every animation frame while a tile switches on/off, so the
 * hot path is: "already tracked?" -> return. The control-center check runs once per view.
 */
final class CcHook {
    private static final Map<ClassLoader, Boolean> DONE = new WeakHashMap<>();
    /** Class loaders of the plugin, to recognise its views by their context. */
    private static final Set<ClassLoader> PLUGIN = Collections.newSetFromMap(new WeakHashMap<>());
    /** Views we already decided are not ours (SystemUI's own blurred views, e.g. notifications). */
    private static final Map<View, Boolean> NOT_CC = new WeakHashMap<>();
    private static final android.os.Handler MAIN = new android.os.Handler(android.os.Looper.getMainLooper());
    private static boolean frameworkDone;
    private static int seen;

    /** In SystemUI, before the plugin loads: the framework-level blend hook. */
    static synchronized void installFramework() {
        if (frameworkDone) return;
        frameworkDone = true;
        int n = 0;
        try {
            Method blend = View.class.getMethod("setMiBackgroundBlendColors", ArrayList.class);
            if (X.hook(blend, new X.Hook() {
                @Override
                public void after(X.Call c) {
                    final View v = (View) c.self;
                    if (X.offMain()) {
                        // Set from a background thread (a view being inflated there): our maps
                        // are main-thread only, so look at it from the main thread instead.
                        MAIN.post(X.guard("control center piece", () -> consider(v)));
                        return;
                    }
                    consider(v);                 // new control center piece? start tracking it
                    if (switching) return;      // our own clear/restore call
                    if (Highlight.tracked(v) && c.args[0] instanceof ArrayList) {
                        GlassLayer.of(v).setTint(onColour((ArrayList<?>) c.args[0]));
                        LAST_BLEND.put(v, (ArrayList<?>) c.args[0]);
                        syncMiBlur(v);
                    }
                }
            })) n++;
            // HyperOS turning the tile's blend layer back on (state change, theme): re-check.
            X.hook(View.class.getMethod("setMiViewBlurMode", int.class), new X.Hook() {
                @Override
                public boolean skip(Object self) {
                    return switching || X.offMain() || CLEARED.isEmpty() || !CLEARED.containsKey(self);
                }

                @Override
                public void after(X.Call c) {
                    if ((Integer) c.args[0] != 0) {
                        CLEARED.remove(c.self);
                        syncMiBlur((View) c.self);
                    }
                }
            });
            Conf.onChange(CcHook::syncAll);
            // The blend list itself is left alone: HyperOS also colours text and icons with it,
            // so changing it made labels dark and icons odd. Clarity only affects our glass.
        } catch (Throwable ignored) {
            // Not a MIUI/HyperOS framework: only the class hooks below will work.
        }
        Report.put("cc.blend_hook", n > 0 ? "true" : "false");
    }

    /** With the plugin's class loader. */
    static synchronized void install(ClassLoader cl, String apk) {
        if (DONE.containsKey(cl)) return;
        DONE.put(cl, Boolean.TRUE);
        PLUGIN.add(cl);
        installFramework();

        X.Hook attachArg0 = new X.Hook() {
            @Override
            public void after(X.Call c) {
                // These run when HyperOS (re)applies its own material or stroke, which can reset
                // ours, so they re-apply rather than attach once.
                if (c.args.length > 0 && c.args[0] instanceof View) Highlight.attach((View) c.args[0], Highlight.CC);
            }
        };

        int n = 0;
        Class<?> material = Find.cls(cl, apk, "miuix.core.util.HyperMaterialUtils", "cc.material",
                () -> ClassMatcher.create().addMethod(MethodMatcher.create().name("applyViewMaterial")));
        if (material != null) {
            for (Method m : material.getDeclaredMethods()) {
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length < 2 || pt[0] != View.class) continue;
                String name = m.getName();
                if (!name.equals("applyViewMaterial") && !name.startsWith("applyElement")) continue;
                if (X.hook(m, attachArg0)) n++;
            }
            X.deoptAll(material);
        }
        Report.put("cc.material_hooks", String.valueOf(n));

        int s = 0;
        Class<?> bloom = Find.cls(cl, apk, "miuix.core.util.HyperBloomStrokeUtils", "cc.bloom",
                () -> ClassMatcher.create().addMethod(MethodMatcher.create().name("setBloomStroke", org.luckypray.dexkit.query.enums.StringMatchType.StartsWith, false)));
        if (bloom != null) {
            for (Method m : bloom.getDeclaredMethods()) {
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length < 2 || pt[0] != View.class || !m.getName().startsWith("setBloomStroke")) continue;
                if (X.hook(m, attachArg0)) s++;
            }
            X.deoptAll(bloom);
        }
        Report.put("cc.bloom_hooks", String.valueOf(s));

        Report.put("cc.tile_hooks", String.valueOf(installClasses(cl)));
        hookOpening(cl);
        Report.log("control center hooked: material " + n + ", bloom " + s);
        Find.closeAll();
    }

    /**
     * Control center opens with its blur ratio going from 0 up (HyperOS 3 drives the opening by
     * that ratio; setExpandProgress isn't called). At 0 -> above 0 the panel is still invisible:
     * that's when the glass picture is taken.
     */
    private static void hookOpening(ClassLoader cl) {
        Class<?> c = X.cls("miui.systemui.controlcenter.windowview.ControlCenterWindowViewController", cl);
        if (c == null) {
            Report.put("cc.open_hook", "controller not found");
            return;
        }
        final Field ratio = X.field(c, "blurRatio");
        final Method view = X.method(c, "getView");
        int n = 0;
        for (Method m : c.getDeclaredMethods()) {
            if (!m.getName().equals("setBlurRatio") || m.getParameterTypes().length != 1
                    || m.getParameterTypes()[0] != float.class) continue;
            if (X.hook(m, new X.Hook() {
                @Override
                public void before(X.Call call) throws Throwable {
                    float old = ratio != null ? ratio.getFloat(call.self) : 0f;
                    float now = (Float) call.args[0];
                    Backdrop.ccRatio = now;
                    if (old < 0.98f && now >= 0.98f) Backdrop.liveKick();   // fully open: live starts
                    if (old <= 0.001f && now > 0.001f) {
                        Object v = view != null ? view.invoke(call.self) : null;
                        Backdrop.panelOpening(v instanceof View ? ((View) v).getRootView() : null);
                    }
                }
            })) n++;
        }
        if (n > 0) X.deoptAll(c);
        Report.put("cc.open_hook", n > 0 ? (ratio != null ? "ok" : "ok, no ratio field") : "setBlurRatio not found");
    }

    /** Stock piece classes. Field names are from HyperOS 3 (OS3.0.x); missing ones are skipped. */
    private static int installClasses(ClassLoader cl) {
        int f = 0;
        // Round toggle buttons: the circle is the child view in field "icon".
        f += hookPiece(cl, "miui.systemui.controlcenter.qs.tileview.QSTileItemIconView", "icon",
                "setIconProgress", "updateIcon", "updateIconInternal", "updateResources", "setCornerRadius");
        f += hookIconBackgrounds(cl);
        // Big cards (Wi-Fi, Bluetooth, mobile data): the card view itself.
        f += hookPiece(cl, "miui.systemui.controlcenter.qs.tileview.QSCardItemView", null,
                "updateBlurBlendBackground", "setBackgroundProgress", "onFinishInflate", "updateState");
        // Panel items (media, sliders, device controls) are RecyclerView holders: their itemView.
        f += hookPiece(cl, "miui.systemui.controlcenter.panel.main.recyclerview.MainPanelItemViewHolder", "itemView",
                "updateBlendBlur");
        f += hookPiece(cl, "miui.systemui.controlcenter.panel.main.recyclerview.ToggleSliderViewHolder", "itemView",
                "updateBlendBlur", "updateSize");
        return f;
    }

    // ---------------------------------------------------------------- round buttons' circle
    //
    // A round button draws its circle as the first layer of its icon image, above our glass.
    // HyperOS's blend layer normally tones it to grey; with that layer off (see syncMiBlur) the
    // circle's raw colour showed (red recorder, orange battery saver) wherever the button
    // went. Switched off, the circle is made transparent so the glass shows; switched on it
    // stays (HyperOS's "on" look). Glass off: put back as it was.
    private static final android.graphics.PorterDuffColorFilter CLEAR =
            new android.graphics.PorterDuffColorFilter(0, android.graphics.PorterDuff.Mode.SRC);
    private static final Map<View, Boolean> ICON_TILES = new WeakHashMap<>();
    private static Field fIcon, fProgress, fDisabledBg;

    private static int hookIconBackgrounds(ClassLoader cl) {
        Class<?> k = X.cls("miui.systemui.controlcenter.qs.tileview.QSTileItemIconView", cl);
        if (k == null) return 0;
        fIcon = X.field(k, "icon");
        fProgress = X.field(k, "iconProgress");
        fDisabledBg = X.field(k, "disabledBg");
        if (fIcon == null) return 0;
        X.Hook h = new X.Hook() {
            @Override
            public void after(X.Call c) {
                if (c.self instanceof View) iconBackground((View) c.self);
            }
        };
        int n = 0;
        for (String m : new String[]{"setIconProgress", "updateIcon", "updateIconInternal", "updateResources", "liteIconUpdate"}) {
            n += X.hookAll(k, m, h);
        }
        if (n > 0) X.deoptAll(k);
        Conf.onChange(() -> {
            for (View t : new ArrayList<>(ICON_TILES.keySet())) if (t != null) iconBackground(t);
        });
        Report.put("cc.icon_bg_hooks", String.valueOf(n));
        return n;
    }

    private static void iconBackground(View tile) {
        try {
            ICON_TILES.put(tile, Boolean.TRUE);
            Object icon = fIcon.get(tile);
            if (!(icon instanceof android.widget.ImageView)) return;
            float prog = fProgress != null ? fProgress.getFloat(tile) : 0f;
            // (A button HyperOS 4 draws as glass itself keeps its own circle, like with glass off.)
            boolean glass = Conf.glassOn() && Conf.cc && !NativeGlass.covers(tile);
            boolean hide = glass && prog < 0.5f;
            android.graphics.drawable.Drawable d = ((android.widget.ImageView) icon).getDrawable();
            if (d instanceof android.graphics.drawable.LayerDrawable
                    && ((android.graphics.drawable.LayerDrawable) d).getNumberOfLayers() >= 2) {
                android.graphics.drawable.Drawable bg = ((android.graphics.drawable.LayerDrawable) d).getDrawable(0);
                android.graphics.ColorFilter want = hide ? CLEAR : null;
                if (bg.getColorFilter() != want) {
                    bg.mutate();
                    bg.setColorFilter(want);
                    ((View) icon).invalidate();
                }
            }
            if (fDisabledBg != null) {
                Object o = fDisabledBg.get(tile);
                if (o instanceof android.graphics.drawable.Drawable) {
                    android.graphics.drawable.Drawable bg = (android.graphics.drawable.Drawable) o;
                    android.graphics.ColorFilter want = glass ? CLEAR : null;
                    if (bg.getColorFilter() != want) bg.setColorFilter(want);
                }
            }
        } catch (Throwable t) {
            Report.error("icon background", t);
        }
    }

    private static int hookPiece(ClassLoader cl, String className, String field, String... methods) {
        Class<?> k = X.cls(className, cl);
        if (k == null) return 0;
        final Field fv = field != null ? X.field(k, field) : null;
        if (field != null && fv == null) return 0;
        final boolean slider = className.endsWith("ToggleSliderViewHolder");
        X.Hook h = new X.Hook() {
            @Override
            public void after(X.Call c) throws Throwable {
                Object v = fv != null ? fv.get(c.self) : c.self;
                if (slider && !sliderReported && v instanceof View && ((View) v).getWidth() > 0) {
                    sliderReported = true;
                    StringBuilder b = new StringBuilder();
                    describe((View) v, 0, b);
                    Report.put("cc.slider_tree", b.toString());
                }
                if (v instanceof View && isPiece((View) v)) Highlight.attachOnce((View) v, Highlight.CC);
            }
        };
        int n = 0;
        for (String m : methods) n += X.hookAll(k, m, h);
        if (n > 0) X.deoptAll(k);
        return n;
    }

    /**
     * The tile's "on" colour from MIUI's blend list (pairs of colour + mode in a Point): a strong
     * normal-blend (mode 3, SRC_OVER) colour, e.g. the white of a connected Wi-Fi card or the blue
     * of an active toggle. It fades in and out with the tile's own animation. 0 = off.
     */
    private static int onColour(ArrayList<?> list) {
        int best = 0;
        for (Object o : list) {
            if (!(o instanceof android.graphics.Point)) continue;
            android.graphics.Point pt = (android.graphics.Point) o;
            if (pt.y == 3 && (pt.x >>> 24) > (best >>> 24)) best = pt.x;
        }
        // Weak overlays are part of the frosted look, not an "on" state.
        int a = best >>> 24;
        if (a < 64) return 0;
        int k = Math.min(255, Math.round((a - 64) * 255f / 160f));
        return (k << 24) | (best & 0xFFFFFF);
    }

    // ---------------------------------------------------------------- HyperOS's blend layer
    //
    // With its blend layer on (setMiViewBlurMode 1 + blend colours), HyperOS keeps showing an old
    // copy of what the tile drew: our glass stayed frozen on the tile while the panel scrolled
    // (the picture and positions were right; with our glass off nothing moved). So on tiles
    // that have our glass and are switched off, the layer is turned off; switched on (the layer
    // carries the "on" colour) or with glass off, HyperOS's own layer is put back exactly.
    private static final Map<View, Boolean> CLEARED = new WeakHashMap<>();
    private static boolean switching;
    private static Method mViewBlur, mClearBlend, mSetBlend;
    private static int clears;

    /** Our glass just started drawing on v. */
    static void glassStarted(View v) {
        // The blend may sit on the glass view or on a same-size parent of it.
        Object o = v;
        for (int i = 0; i < 3 && o instanceof View; i++, o = ((View) o).getParent()) {
            View b = (View) o;
            if (b != v && (Math.abs(b.getWidth() - v.getWidth()) > 2 || Math.abs(b.getHeight() - v.getHeight()) > 2)) break;
            if (LAST_BLEND.containsKey(b)) {
                syncMiBlur(b);
                return;
            }
        }
    }

    /** The glass for blend view b: on b itself or on a same-size child of it. */
    private static GlassLayer glassFor(View b) {
        GlassLayer g = GlassLayer.peek(b);
        if (g != null && g.drawn()) return g;
        if (b instanceof android.view.ViewGroup) {
            android.view.ViewGroup vg = (android.view.ViewGroup) b;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View ch = vg.getChildAt(i);
                if (Math.abs(ch.getWidth() - b.getWidth()) > 2 || Math.abs(ch.getHeight() - b.getHeight()) > 2) continue;
                GlassLayer cg = GlassLayer.peek(ch);
                if (cg != null && cg.drawn()) return cg;
            }
        }
        return g;
    }

    static void syncMiBlur(View v) {
        GlassLayer g = glassFor(v);
        if (g != null && g != GlassLayer.peek(v)) {
            // Glass on a child: it needs the tile's "on" colour too.
            ArrayList<?> list = LAST_BLEND.get(v);
            if (list != null) g.setTint(onColour(list));
        }
        boolean want = Conf.glassOn() && Conf.cc && g != null && g.drawn() && (Conf.glassTest || g.tintAlpha() < 80)
                && !NativeGlass.covers(v);
        if (want && !CLEARED.containsKey(v)) clearMi(v);
        else if (!want && CLEARED.containsKey(v)) restoreMi(v);
    }

    /** Main thread: every blended piece's layer is brought in line with the settings again. */
    static void syncAll() {
        for (View v : new ArrayList<>(LAST_BLEND.keySet())) if (v != null) syncMiBlur(v);
    }

    private static void resolveMi() {
        if (mViewBlur != null) return;
        try {
            mViewBlur = View.class.getMethod("setMiViewBlurMode", int.class);
            mClearBlend = View.class.getMethod("clearMiBackgroundBlendColor");
            mSetBlend = View.class.getMethod("setMiBackgroundBlendColors", ArrayList.class);
        } catch (Throwable t) {
            Report.error("mi blur methods", t);
        }
    }

    private static void clearMi(View v) {
        resolveMi();
        if (mViewBlur == null || mClearBlend == null) return;
        switching = true;
        try {
            mClearBlend.invoke(v);
            mViewBlur.invoke(v, 0);
            CLEARED.put(v, Boolean.TRUE);
            v.invalidate();
            clears++;
            if (clears == 1 || clears == 50) Report.put("cc.mi_blend_off", clears + " tiles");
        } catch (Throwable t) {
            Report.error("mi blend off", t);
        } finally {
            switching = false;
        }
    }

    private static void restoreMi(View v) {
        resolveMi();
        CLEARED.remove(v);
        ArrayList<?> list = LAST_BLEND.get(v);
        if (mViewBlur == null || mSetBlend == null || list == null) return;
        switching = true;
        try {
            mViewBlur.invoke(v, 1);
            mSetBlend.invoke(v, list);
            v.invalidate();
        } catch (Throwable t) {
            Report.error("mi blend restore", t);
        } finally {
            switching = false;
        }
    }

    private static boolean sliderReported;
    private static final Map<View, ArrayList<?>> LAST_BLEND = new WeakHashMap<>();

    private static long dragProbeAt;

    /**
     * Troubleshooting: while a finger is down in control center, now and then describe the
     * brightness slider with each layer's alpha and scale (dragging it fades the panel and may
     * scale or duplicate the slider).
     */
    static void sliderDragProbe(View root, MotionEvent e) {
        if (!Conf.debug || e.getActionMasked() != MotionEvent.ACTION_MOVE) return;
        long now = android.os.SystemClock.uptimeMillis();
        if (now - dragProbeAt < 1500) return;
        dragProbeAt = now;
        try {
            StringBuilder b = new StringBuilder();
            dragSearch(root, b);
            if (b.length() > 0) Report.put("cc.slider_drag", b.toString());
        } catch (Throwable t) {
            Report.error("slider drag probe", t);
        }
    }

    private static void dragSearch(View v, StringBuilder b) {
        if (b.length() > 1400 || v.getVisibility() != View.VISIBLE) return;
        if (v.getClass().getName().contains("ToggleSlider") || v.getClass().getName().contains("Mirror")) {
            dragDescribe(v, 0, b);
            b.append("| ");
            return;
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) dragSearch(g.getChildAt(i), b);
        }
    }

    private static void dragDescribe(View v, int depth, StringBuilder b) {
        if (depth > 4 || b.length() > 1400) return;
        float dp = v.getResources().getDisplayMetrics().density;
        int[] loc = new int[2];
        v.getLocationOnScreen(loc);
        b.append(depth).append(':').append(v.getClass().getSimpleName()).append(' ')
                .append(Math.round(v.getWidth() / dp)).append('x').append(Math.round(v.getHeight() / dp))
                .append("@").append(Math.round(loc[0] / dp)).append(',').append(Math.round(loc[1] / dp));
        if (v.getAlpha() != 1f) b.append(" a").append(Math.round(v.getAlpha() * 100));
        if (v.getScaleX() != 1f) b.append(" s").append(Math.round(v.getScaleX() * 100));
        if (Highlight.tracked(v)) b.append(" T");
        GlassLayer g = GlassLayer.peek(v);
        if (g != null && g.drawn()) b.append(" G");
        if (v.getBackground() != null) b.append(" bg");
        b.append("; ");
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup vg = (android.view.ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) dragDescribe(vg.getChildAt(i), depth + 1, b);
        }
    }

    /** Once: find the brightness/volume sliders in the panel and describe them for Diagnostics. */
    private static void findSliders(View any) {
        if (sliderReported) return;
        View root = any.getRootView();
        StringBuilder b = new StringBuilder();
        searchSliders(root, b);
        if (b.length() > 0) {
            sliderReported = true;
            Report.put("cc.slider_tree", b.toString());
        }
    }

    private static void searchSliders(View v, StringBuilder b) {
        if (b.length() > 900) return;
        String n = v.getClass().getName();
        if (n.contains("Slider") || n.contains("slider")) {
            describe(v, 0, b);
            b.append("| ");
            return;
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) searchSliders(g.getChildAt(i), b);
        }
    }

    /** For Diagnostics: what a slider is made of (class, size in dp, background, tracked). */
    private static void describe(View v, int depth, StringBuilder b) {
        if (depth > 5 || b.length() > 900) return;
        float dp = v.getResources().getDisplayMetrics().density;
        b.append(depth).append(':').append(v.getClass().getSimpleName()).append(' ')
                .append(Math.round(v.getWidth() / dp)).append('x').append(Math.round(v.getHeight() / dp));
        if (v.getBackground() != null) b.append(" bg=").append(v.getBackground().getClass().getSimpleName());
        if (Highlight.tracked(v)) b.append(" T");
        if (LAST_BLEND.containsKey(v)) b.append(" B");
        if (v.getClipToOutline()) b.append(" clip");
        b.append("; ");
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) describe(g.getChildAt(i), depth + 1, b);
        }
    }

    /** Called for every blended-blur view in SystemUI; cheap unless the view is new. */
    private static void consider(final View v) {
        if (v == null || Highlight.tracked(v) || NOT_CC.containsKey(v)) return;
        if (v instanceof TextView) return;           // e.g. the edit pencil: text, not a glass piece
        if (!isPiece(v)) return;
        if (v.getParent() == null) {
            // Not placed yet, so we can't tell whose it is. post() on an unattached view waits
            // until it is attached to a window.
            v.post(X.guard("control center piece", () -> {
                if (v.getParent() != null) consider(v);
            }));
            return;
        }
        if (!isCc(v)) {
            NOT_CC.put(v, Boolean.TRUE);
            return;
        }
        Highlight.attachOnce(v, Highlight.CC);
        seen++;
        if (seen == 20) {
            try {
                findSliders(v);
            } catch (Throwable t) {
                Report.error("slider search", t);
            }
        }
        // A few milestones only: every report is a broadcast to the settings app.
        if (seen == 1 || seen == 5 || seen == 20 || seen == 50) {
            Report.put("cc.views", seen + (seen == 1 ? " (first: " + v.getClass().getName() + ")" : ""));
        }
    }

    /**
     * Icons are content, not glass: HyperOS colours some of them (the brightness sun, the volume
     * speaker) through the same blend call, and glass under them was coloured with them. The one
     * image that is a piece is a round toggle's circle (QSTileItemIconView's icon).
     */
    private static boolean isPiece(View v) {
        if (v instanceof android.widget.ImageView) {
            Object p = v.getParent();
            if (p == null) return true;              // not placed yet: decided again after attach
            if (!p.getClass().getName().endsWith("QSTileItemIconView")) return false;
        }
        float dp = v.getResources().getDisplayMetrics().density;
        int w = v.getWidth(), h = v.getHeight();
        return (w == 0 && h == 0) || Math.min(w, h) >= 36 * dp;   // unmeasured: allow, sized later
    }

    /** Does v belong to the control center? By the plugin's context, else by its parents. */
    private static boolean isCc(View v) {
        Context c = v.getContext();
        if (c != null) {
            if ("miui.systemui.plugin".equals(c.getPackageName())) return true;
            ClassLoader cl = c.getClassLoader();
            synchronized (CcHook.class) {
                if (cl != null && PLUGIN.contains(cl)) return true;
            }
        }
        int depth = 0;
        for (Object o = v; o instanceof View && depth < 40; o = ((View) o).getParent(), depth++) {
            String n = o.getClass().getName();
            if (n.startsWith("miui.systemui.") || n.contains("ControlCenter")) return true;
            if (n.startsWith("com.android.systemui.")) return false;
        }
        return false;
    }

    /**
     * Backup for frameworks that don't report miui.systemui.plugin: catch the class loader
     * SystemUI creates for the plugin APK.
     */
    static void watchPluginLoader() {
        X.hookCtors(dalvik.system.BaseDexClassLoader.class, new X.Hook() {
            @Override
            public void after(X.Call c) {
                Object path = c.args.length > 0 ? c.args[0] : null;
                if (!(path instanceof String) || !(c.self instanceof ClassLoader)) return;
                String p = (String) path;
                ClassLoader cl = (ClassLoader) c.self;
                seenLoader(p);
                // Other plugins System UI loads have pieces of ours too (the lock screen's
                // corner buttons live in the always-on display's on newer HyperOS).
                LockHook.plugin(cl);
                if (!p.contains("SystemUIPlugin") && !p.contains("miui.systemui.plugin")) return;
                if (X.cls("miui.systemui.controlcenter.qs.tileview.QSTileItemIconView", cl) == null) return;
                // The path may list several APKs; the first one is the plugin.
                String apk = p.split(java.io.File.pathSeparator)[0];
                install(cl, apk);
            }
        });
    }

    private static final StringBuilder LOADERS = new StringBuilder();

    /**
     * Diagnostics: which of the system's own packages System UI loads code from (its plugins),
     * by file name. On a ROM that keeps something in another plugin, this says where to look.
     * Only files on the system's own partitions are named: never an app the user installed.
     */
    private static synchronized void seenLoader(String path) {
        try {
            for (String one : path.split(java.io.File.pathSeparator)) {
                if (!one.startsWith("/system") && !one.startsWith("/product") && !one.startsWith("/vendor")
                        && !one.startsWith("/apex") && !one.startsWith("/odm") && !one.startsWith("/mi_ext")) continue;
                String name = one.substring(one.lastIndexOf('/') + 1);
                if (name.isEmpty() || LOADERS.indexOf(name) >= 0 || LOADERS.length() > 340) continue;
                LOADERS.append(name).append(' ');
                Report.put("plugins.loaded", LOADERS.toString().trim());
            }
        } catch (Throwable ignored) {
        }
    }

    private CcHook() {
    }
}
