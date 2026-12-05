package io.github.najip.hyperlumen.hook;

import android.content.pm.ApplicationInfo;
import android.graphics.Canvas;
import android.view.View;

import org.luckypray.dexkit.query.matchers.ClassMatcher;
import org.luckypray.dexkit.query.matchers.MethodMatcher;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Highlight rim on notification cards: notification shade, heads-up and lock screen
 * (they all draw their card in NotificationBackgroundView).
 *
 * We draw right after HyperOS draws the card, using the card's real bounds (it is shorter than
 * the view while it expands or clips) and its own corner radii, so grouped notifications keep
 * their small inner corners. No screen capture: this stays cheap even with a long list.
 */
final class NotifHook {
    private static final String BG = "com.android.systemui.statusbar.notification.row.NotificationBackgroundView";

    private static Field fActualHeight, fActualWidth, fClipTop, fClipBottom, fBackgroundTop, fRadii;
    private static final Map<View, Rim> RIMS = new WeakHashMap<>();
    private static int fails;

    static void install(ClassLoader cl, ApplicationInfo ai) {
        // If the class moved, find it by its fields (they are what we read anyway).
        Class<?> bg = Find.cls(cl, ai != null ? ai.sourceDir : null, BG, "notif.bg", () -> ClassMatcher.create()
                .addFieldForName("mActualHeight")
                .addFieldForName("mBackgroundTop")
                .addFieldForName("mClipTopAmount")
                .addMethod(MethodMatcher.create().name("onDraw")));
        if (bg == null) {
            Report.put("notif", "class not found");
            return;
        }
        fActualHeight = X.field(bg, "mActualHeight");
        fActualWidth = X.field(bg, "mActualWidth");
        fClipTop = X.field(bg, "mClipTopAmount");
        fClipBottom = X.field(bg, "mClipBottomAmount");
        fBackgroundTop = X.field(bg, "mBackgroundTop");
        fRadii = X.field(bg, "mCornerRadii");
        int n = X.hookAll(bg, "onDraw", new X.Hook() {
            @Override
            public boolean skip(Object self) {
                return !Conf.master || !Conf.notif || fails > 5;
            }

            @Override
            public void after(X.Call c) {
                if (c.args.length != 1 || !(c.args[0] instanceof Canvas)) return;
                try {
                    draw((View) c.self, (Canvas) c.args[0]);
                    fails = 0;
                } catch (Throwable t) {
                    fails++;
                    Report.error("notif draw", t);
                }
            }
        });
        Report.put("notif", n > 0 ? "hooked " + bg.getName() : "onDraw not found");
        Report.put("notif.fields", (fActualHeight != null) + "," + (fBackgroundTop != null) + "," + (fRadii != null));
        hookShadeOpening(cl);
        Conf.onChange(() -> {
            for (View v : RIMS.keySet()) if (v != null) v.invalidate();
        });
    }

    private static float lastExpand;

    /**
     * The notification shade starts being pulled down (HyperOS's own controller: expand height
     * leaves 0; AOSP's expansion fraction as a fallback): take the glass picture now, while
     * the shade is still invisible.
     */
    private static void hookShadeOpening(ClassLoader cl) {
        int n = 0;
        Class<?> npec = X.cls("com.android.systemui.shade.NotificationPanelExpandController", cl);
        if (npec != null) {
            for (java.lang.reflect.Method m : npec.getDeclaredMethods()) {
                Class<?>[] pt = m.getParameterTypes();
                if (!m.getName().equals("notifyExpandHeightChanged") || pt.length < 1 || pt[0] != float.class) continue;
                if (X.hook(m, opening(0.5f))) n++;          // height in px
            }
        }
        if (n == 0) {
            Class<?> sesm = X.cls("com.android.systemui.shade.ShadeExpansionStateManager", cl);
            if (sesm != null) {
                for (java.lang.reflect.Method m : sesm.getDeclaredMethods()) {
                    Class<?>[] pt = m.getParameterTypes();
                    if (!m.getName().equals("onPanelExpansionChanged") || pt.length < 1 || pt[0] != float.class) continue;
                    if (X.hook(m, opening(0.001f))) n++;   // fraction 0..1
                }
            }
        }
        Report.put("notif.open_hook", n > 0 ? "ok" : "not found");
    }

    private static X.Hook opening(final float closed) {
        return new X.Hook() {
            @Override
            public void before(X.Call c) {
                float now = (Float) c.args[0];
                if (lastExpand <= closed && now > closed) Backdrop.panelOpening(null);
                boolean wasOpen = Backdrop.shadeOpen;
                Backdrop.shadeOpen = now > closed;
                // Live glass: the shade just finished opening, start refreshing from here.
                if (!wasOpen && Backdrop.shadeOpen) Backdrop.liveKick();
                lastExpand = now;
            }
        };
    }

    private static void draw(View v, Canvas c) throws Exception {
        float dp = v.getResources().getDisplayMetrics().density;
        int actual = intOf(fActualHeight, v, v.getHeight());
        if (actual <= 0) actual = v.getHeight();
        int top = Math.max(intOf(fBackgroundTop, v, 0), intOf(fClipTop, v, 0));
        int bottom = actual - Math.max(0, intOf(fClipBottom, v, 0));
        int aw = intOf(fActualWidth, v, -1);
        float w = aw > 0 ? Math.min(aw, v.getWidth()) : v.getWidth();
        if (w <= 0 || bottom - top < 24 * dp) return;

        float rt = 16 * dp, rb = 16 * dp;
        if (fRadii != null) {
            float[] rr = (float[]) fRadii.get(v);
            if (rr != null && rr.length >= 8) {
                rt = rr[0];
                rb = rr[4];
            }
        }
        Rim rim = RIMS.get(v);
        if (rim == null) {
            rim = new Rim();
            RIMS.put(v, rim);
        }
        int tier = Conf.tier;
        float k = Conf.notifK;
        // Liquid glass over HyperOS's card (the text is in other views, above this one). It has
        // its own lit edge, so no extra rim then.
        // A group is one glass card: the notifications inside draw plain glass (no edge of their
        // own, which made stacked lines) and a soft separator at their top.
        GlassLayer g = GlassLayer.of(v);
        boolean child = inGroup(v);
        g.style = child ? 1 : 0;
        boolean glass = g.draw(v, c, 0, top, w, bottom, rt, rb, k);
        if (child) {
            // The group stays one glass card either way; only the line between them is optional.
            if (Conf.notifSeparator) separator(v, c, dp, top, w);
            return;
        }
        if (glass) return;
        float sheen = tier >= 1 ? k * (tier >= 2 ? 0.8f : 0.5f) : 0f;
        rim.draw(c, 0, top, w, bottom, rt, rb, Conf.strokeWidth * dp, Tilt.angle(Conf.angle),
                k, sheen, 0f, 0f, 0f, tier >= 1);
    }

    private static final android.graphics.Paint SEP = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
    private static float sepW;
    private static int sepColor;

    /** Thin line that fades out towards both ends, inset from the card's sides. */
    private static void separator(View v, Canvas c, float dp, float y, float w) {
        boolean night = (v.getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        int color = night ? 0x40FFFFFF : 0x26000000;
        float inset = 16 * dp;
        if (sepW != w || sepColor != color) {
            sepW = w;
            sepColor = color;
            SEP.setShader(new android.graphics.LinearGradient(inset, 0, w - inset, 0,
                    new int[]{color & 0x00FFFFFF, color, color, color & 0x00FFFFFF},
                    new float[]{0f, 0.2f, 0.8f, 1f}, android.graphics.Shader.TileMode.CLAMP));
            SEP.setStrokeWidth(Math.max(1f, 0.6f * dp));
        }
        float ly = y + SEP.getStrokeWidth() / 2f;
        c.drawLine(inset, ly, w - inset, ly, SEP);
    }

    private static final Map<Class<?>, Boolean> GROUP_CLASS = new java.util.HashMap<>();

    /**
     * A notification inside a group (its row sits in the group's NotificationChildrenContainer).
     * The group's own background covers the whole group, so the children draw plain glass with
     * no edge and the lines between them disappear.
     *
     * Looked up on every draw: a row joins or leaves a group while its background view stays the
     * same object, so a remembered answer went stale. Only the class-name test is remembered.
     */
    private static boolean inGroup(View bg) {
        int depth = 0;
        for (Object o = bg.getParent(); o instanceof View && depth < 8; o = ((View) o).getParent(), depth++) {
            Class<?> k = o.getClass();
            Boolean is = GROUP_CLASS.get(k);
            if (is == null) {
                is = k.getName().endsWith("NotificationChildrenContainer");
                GROUP_CLASS.put(k, is);
            }
            if (is) return true;
        }
        return false;
    }

    private static int intOf(Field f, Object o, int def) {
        if (f == null) return def;
        try {
            return f.getInt(o);
        } catch (Throwable t) {
            return def;
        }
    }

    private NotifHook() {
    }
}
