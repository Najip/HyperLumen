package io.github.najip.hyperlumen.hook;

import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * The layer behind an open shade / control center, like iOS: instead of HyperOS's dark dim, the
 * whole background becomes frosted glass (the heavily blurred picture the glass already takes
 * when the panel opens, so this costs no extra capture).
 *
 * SystemUI dims the background with ScrimView (one view per layer: behind, notifications,
 * front). We take over the "behind" scrim's drawing: the frosted picture, faded in with the
 * scrim's own alpha, with a slight veil for contrast. The lock screen is left alone (its scrim
 * does more jobs there, and the wallpaper is already the background).
 */
final class PanelFrost {
    private static final Map<View, String> NAMES = new WeakHashMap<>();
    private static final StringBuilder SEEN = new StringBuilder();
    private static Method viewAlpha;

    static void install(ClassLoader cl) {
        Class<?> scrim = X.cls("com.android.systemui.scrim.ScrimView", cl);
        if (scrim == null) scrim = X.cls("com.android.systemui.statusbar.ScrimView", cl);
        if (scrim == null) {
            Report.put("panel.frost", "ScrimView not found");
            return;
        }
        viewAlpha = X.method(scrim, "getViewAlpha");
        int n = X.hookAll(scrim, "onDraw", new X.Hook() {
            @Override
            public void before(X.Call c) {
                if (c.args.length != 1 || !(c.args[0] instanceof Canvas) || X.offMain()) return;
                if (draw((View) c.self, (Canvas) c.args[0])) c.setResult(null);
            }
        });
        if (n == 0) {
            // This ROM's scrim draws in draw() instead.
            n = X.hookAll(scrim, "draw", new X.Hook() {
                @Override
                public void before(X.Call c) {
                    if (c.args.length != 1 || !(c.args[0] instanceof Canvas) || X.offMain()) return;
                    if (draw((View) c.self, (Canvas) c.args[0])) c.setResult(null);
                }
            });
        }
        Report.put("panel.frost", n > 0 ? "hooked " + scrim.getName() + " (" + n + ")" : "no draw method");
    }

    private static final Paint PAINT = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** True = we drew the frosted layer; the scrim's own dim is skipped. */
    private static boolean draw(View v, Canvas c) {
        if (!Conf.panelFrost || !Conf.glassOn()) return false;
        // HyperOS 4 with its own glass on the panel's pieces: the layer behind them is its design too.
        if (NativeGlass.active()) return false;
        String name = NAMES.get(v);
        if (name == null) {
            try {
                name = v.getId() != View.NO_ID ? v.getResources().getResourceEntryName(v.getId()) : "no-id";
            } catch (Throwable t) {
                name = "id?";
            }
            NAMES.put(v, name);
            // Diagnostics: which scrims this ROM has, so the right one can be picked.
            if (SEEN.indexOf(name) < 0) {
                SEEN.append(name).append(' ');
                Report.put("panel.scrims", SEEN.toString());
            }
        }
        // The layer behind everything. The notification and front scrims keep their jobs.
        if (!"scrim_behind".equals(name)) return false;
        if (Backdrop.onKeyguard(v)) return false;
        float a;
        try {
            a = viewAlpha != null ? (Float) viewAlpha.invoke(v) : v.getAlpha();
        } catch (Throwable t) {
            a = 1f;
        }
        if (a <= 0.02f) return true;        // panel closed: draw nothing at all
        Backdrop.Tex t = Backdrop.get(v);
        if (t == null) return false;        // no picture yet: keep HyperOS's dim for this frame
        // The frosted picture, faded in with the scrim (the drag in and out stays smooth). The
        // shader is shared with the glass pieces, so its own matrix is left alone: the canvas is
        // scaled instead, which maps the small picture onto the whole screen.
        PAINT.setShader(t.frost);
        PAINT.setAlpha(Math.round(255 * Math.min(1f, a * 1.1f)));
        int save = c.save();
        c.scale(1f / t.scale, 1f / t.scale);
        c.drawRect(0, 0, v.getWidth() * t.scale, v.getHeight() * t.scale, PAINT);
        c.restoreToCount(save);
        PAINT.setShader(null);
        // A slight veil so the panel's own glass and text stand out against it.
        boolean night = (v.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        PAINT.setColor(night ? 0xFF000000 : 0xFFFFFFFF);
        PAINT.setAlpha(Math.round(255 * (night ? 0.30f : 0.18f) * a));
        c.drawRect(0, 0, v.getWidth(), v.getHeight(), PAINT);
        return true;
    }

    private PanelFrost() {
    }
}
