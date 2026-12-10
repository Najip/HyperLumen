package io.github.najip.hyperlumen.hook;

import android.animation.ValueAnimator;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RuntimeShader;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.animation.OvershootInterpolator;

import java.util.ArrayList;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Liquid glass on one view, drawn under its content (icons, text stay on top).
 *
 * What the shader does, per pixel, with the blurred backdrop (Backdrop) as input:
 *  - centre: what is behind, very slightly magnified, more saturated, with a light veil that
 *    adapts to the background (lighter over dark, a little smoky over very bright);
 *  - lens band along the edge: the backdrop is pulled in from outside the shape, strongest at
 *    the very edge, like light bending through the thick rim of a glass lens, with a small
 *    colour split (chromatic dispersion);
 *  - a thin specular edge lit from the light direction (which follows phone tilt, see Tilt),
 *    a fainter glint on the opposite side, and a broad soft sheen;
 *  - pressing swells the lens a little (springy), Premium adds a glow under the finger.
 *
 * The view's display list is recorded with the backdrop mapping baked in. When the view moves
 * by animation (no redraw), a pre-draw check notices and redraws it, so the backdrop stays put
 * behind moving glass. Only views on screen are checked, a few dozen at most.
 */
final class GlassLayer {
    // Keep uniform names unique: a repeated name breaks the whole shader.
    private static final String GLASS_AGSL = ""
            + "uniform shader bd;\n"           // blurred backdrop, texture px
            + "uniform float3 mx;\n"           // local px -> texture px (affine rows)
            + "uniform float3 my;\n"
            + "uniform float4 box;\n"          // l, t, r, b (px)
            + "uniform float2 radii;\n"        // top, bottom corner radius (px)
            + "uniform float lens;\n"          // lens band width (px)
            + "uniform float refr;\n"          // edge refraction: how far outside we look (px)
            + "uniform float chroma;\n"        // colour split 0..1
            + "uniform float sat;\n"           // saturation
            + "uniform float tone;\n"          // exposure
            + "uniform float veil;\n"          // veil amount 0..1
            + "uniform float3 veilc;\n"        // veil colour (white in light mode)
            + "uniform float2 light;\n"        // unit vector pointing away from the light
            + "uniform float spec;\n"          // specular strength 0..1
            + "uniform float edgew;\n"         // specular edge width (px)
            + "uniform float press;\n"         // 0..1 (can overshoot a little)
            + "uniform float3 touch;\n"        // x, y (px), glow amount
            + "uniform float4 tint;\n"         // tile on-colour (rgb) and amount (a)
            + "uniform float clear;\n"         // test mode: 1 = plain window onto the backdrop
            + "uniform float2 tilt;\n"         // phone tilt -1..1 (gyro), 0 = straight
            + "uniform float para;\n"          // parallax depth (px at full tilt)
            + "uniform float2 ptilt;\n"        // parallax's own (smoothed, maybe flipped) tilt
            + "uniform float thick;\n"         // 3D strength 0..1: thickness, moving reflection, shade
            + "uniform float dark;\n"          // darkened outline (divider between cards)
            + "uniform float adapt;\n"         // text glass: > 0 dims bright spots (white text), < 0 lifts dark ones (dark text)
            + "uniform float3 shad;\n"         // soft shadow under the piece: strength, offset down (px), softness (px)
            + "float2 tcoord(float2 s) { return float2(dot(mx, float3(s, 1.0)), dot(my, float3(s, 1.0))); }\n"
            + "float3 tap(float2 s) { return bd.eval(tcoord(s)).rgb; }\n"
            + "half4 main(float2 xy) {\n"
            + "  float2 c = (box.xy + box.zw) * 0.5;\n"
            + "  float2 hs = (box.zw - box.xy) * 0.5;\n"
            + "  float2 p = xy - c;\n"
            + "  float rad = min(p.y < 0.0 ? radii.x : radii.y, min(hs.x, hs.y));\n"
            + "  float2 q = abs(p) - hs + float2(rad);\n"
            + "  float d = length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - rad;\n"
            + "  float inside = 1.0 - smoothstep(-0.75, 0.75, d);\n"
            // The piece floats: a soft shadow of the same shape, a little lower, shows around its
            // edge (only where the view has room around the glass; elsewhere it is clipped away).
            + "  float sa = 0.0;\n"
            + "  if (shad.x > 0.0 && d > -1.0) {\n"
            + "    float2 ps = p - float2(0.0, shad.y);\n"
            + "    float rs = min(ps.y < 0.0 ? radii.x : radii.y, min(hs.x, hs.y));\n"
            + "    float2 qs = abs(ps) - hs + float2(rs);\n"
            + "    float ds = length(max(qs, float2(0.0))) + min(max(qs.x, qs.y), 0.0) - rs;\n"
            + "    sa = shad.x * (1.0 - smoothstep(-shad.z, shad.z, ds));\n"
            + "  }\n"
            + "  if (inside <= 0.0) { return half4(0.0, 0.0, 0.0, half(sa)); }\n"
            + "  if (clear > 0.5) { return half4(half3(tap(xy) * inside), half(inside)); }\n"
            // Smooth outward normal: corners blend into the sides across the lens band.
            // Surface direction at the rim: radial round corners (and whole circles), straight
            // along the sides. (An earlier +lens offset bent it off-centre: circles had a cross.)
            + "  float2 qp = max(q, float2(0.0));\n"
            + "  float2 nEdge = qp.x + qp.y > 0.0 ? normalize(qp) * sign(p)\n"
            + "      : (q.x > q.y ? float2(sign(p.x), 0.0) : float2(0.0, sign(p.y)));\n"
            // Deep inside, that normal snaps to 4 diagonals (one per quarter), which drew a
            // cross on the tiles once the light reached inward. Blend to a smooth, dome-like
            // normal away from the rim.
            + "  float2 nIn = p / max(hs * hs, float2(1.0));\n"
            + "  nIn = nIn / max(length(nIn), 0.00001);\n"
            + "  float2 n = normalize(mix(nEdge, nIn, smoothstep(0.0, lens * 1.5, -d)) + float2(0.00001));\n"
            + "  float t = clamp(-d / max(lens, 1.0), 0.0, 1.0);\n"
            // Curved-glass profile (circle cross-section, like Kyant's liquid glass used by the
            // KernelSU manager): flat in the middle, bending ever more steeply at the rim.
            + "  float e = 1.0 - t;\n"
            + "  float bend = 1.0 - sqrt(max(1.0 - e * e, 0.0));\n"
            + "  float mag = 0.008 + 0.05 * press;\n"
            // 3D: the scene sits below the glass (parallax), and the rim is thicker on the side
            // the phone tilts towards, like a slab of glass seen at an angle.
            + "  float side = dot(n, tilt);\n"
            + "  float2 s = c + p * (1.0 - mag) + n * (refr * bend * (1.0 + 0.8 * thick * side)) - ptilt * para;\n"
            // Pressed: the glass bulges under the finger, magnifying what is behind it there.
            + "  if (press > 0.0) {\n"
            + "    float2 tv = xy - touch.xy;\n"
            + "    s -= tv * (0.20 * press * exp(-length(tv) / max(min(hs.x, hs.y) * 1.1, 1.0)));\n"
            + "  }\n"
            + "  float3 col;\n"
            + "  if (chroma > 0.0) {\n"
            + "    float2 o = n * (refr * bend * chroma * 0.3);\n"
            + "    col = float3(tap(s + o).r, tap(s).g, tap(s - o).b);\n"
            + "  } else {\n"
            + "    col = tap(s);\n"
            + "  }\n"
            // How bright is the background around this piece (4 taps, same for every pixel).
            + "  float3 w3 = float3(0.299, 0.587, 0.114);\n"
            + "  float bg = 0.25 * (dot(tap(c + hs * float2(-0.6, -0.6)), w3) + dot(tap(c + hs * float2(0.6, -0.6)), w3)\n"
            + "                   + dot(tap(c + hs * float2(-0.6, 0.6)), w3) + dot(tap(c + hs * float2(0.6, 0.6)), w3));\n"
            + "  float lum = dot(col, w3);\n"
            + "  col = mix(float3(lum), col, sat) * tone;\n"
            + "  float v = veil * (1.0 - 0.55 * bg);\n"
            + "  col = mix(col, veilc, v);\n"
            + "  col *= 1.0 - 0.14 * smoothstep(0.62, 1.0, bg);\n"
            // Glass with text on it adapts to what is behind, as iOS's does: under white text
            // bright spots are dimmed, under dark text dark spots are lifted. Judged from the
            // piece as a whole and from the spot itself, so one bright icon behind a card
            // doesn't wash out the word in front of it.
            + "  if (adapt > 0.0) {\n"
            + "    col *= 1.0 - adapt * smoothstep(0.25, 0.90, mix(bg, dot(col, w3), 0.6));\n"
            + "  } else if (adapt < 0.0) {\n"
            + "    col = mix(col, float3(1.0), -adapt * (1.0 - smoothstep(0.10, 0.65, mix(bg, dot(col, w3), 0.6))));\n"
            + "  }\n"
            // Light: thin specular edge, opposite glint, a brighter lens band, broad sheen.
            + "  float facing = dot(n, -light);\n"
            // Light on a shiny rim: no hard line. A glow that fades smoothly inward from the edge,
            // gathering into a soft hotspot where the rim faces the light, and a faint reflection
            // on the far side.
            + "  float dd = max(-d, 0.0);\n"
            // Kept to the rim zone whatever the edge width setting.
            + "  float rimZone = 1.0 - smoothstep(lens * 0.7, lens * 1.4, dd);\n"
            + "  float ew = min(edgew, lens * 0.5);\n"
            + "  float soft = exp(-dd / max(ew * 1.8, 1.0)) * rimZone;\n"
            + "  float wide = exp(-dd / max(ew * 4.0, 1.0)) * rimZone;\n"
            + "  float fa = max(facing, 0.0);\n"
            + "  float fb = max(-facing, 0.0);\n"
            + "  float glint = soft * (0.10 + 0.55 * pow(fa, 2.0)) + wide * 0.30 * pow(fa, 6.0) + soft * 0.22 * pow(fb, 3.0);\n"
            + "  float lensLit = bend * 0.16 * max(facing, 0.0);\n"
            + "  float along = dot(p / max(hs.x, hs.y), -light);\n"
            // A crisp bright line right at the edge, all the way round and strongest towards the
            // light: the thin rim that makes a piece read as glass even over a plain background.
            + "  float rimLine = (1.0 - smoothstep(0.0, edgew, dd)) * (0.16 + 0.50 * fa + 0.18 * fb);\n"
            + "  col += spec * (glint * 0.85 + rimLine * 0.55 + lensLit + 0.05 * smoothstep(0.1, 1.0, along));\n"
            + "  col += spec * 0.06 * press;\n"
            // A soft reflection band that glides across the glass with the tilt, and a faint
            // shade along the rim facing away from it: volume.
            + "  float2 rc = c - tilt * hs * 0.9;\n"
            + "  float rd = length((xy - rc) / max(hs, float2(1.0)));\n"
            + "  col += thick * spec * 0.12 * (1.0 - smoothstep(0.0, 0.9, rd));\n"
            // Bevel / emboss (always, gyro or not): across the lens band the rim facing the
            // light is brighter, the opposite rim darker, so the glass reads as a thick slab.
            // With the gyro the light turns, so the bevel's light and shade move round the edge.
            + "  float bev = smoothstep(0.0, 1.0, bend);\n"
            + "  col += thick * 0.32 * bev * max(facing, 0.0);\n"
            + "  col *= 1.0 - thick * 0.34 * bev * max(-facing, 0.0);\n"
            + "  col *= 1.0 - thick * 0.18 * bend * max(side, 0.0);\n"
            // Switched on: the theme's colour fills the glass (keeps text readable), the lens
            // band keeps a little of the refraction so it still reads as glass.
            + "  col = mix(col, tint.rgb, tint.a * (1.0 - 0.35 * bend));\n"
            + "  if (touch.z > 0.0) {\n"
            + "    float gl = exp(-length(xy - touch.xy) / max(min(hs.x, hs.y) * 0.9, 1.0));\n"
            + "    col += touch.z * gl * 0.16;\n"
            + "  }\n"
            + "  col *= 1.0 - dark * (1.0 - smoothstep(0.0, edgew * 1.6, -d));\n"
            + "  col = clamp(col, 0.0, 1.0) * inside;\n"
            + "  return half4(half3(col), half(inside + sa * (1.0 - inside)));\n"
            + "}\n";

    private static final Map<View, GlassLayer> ALL = new WeakHashMap<>();
    private static final Map<ViewTreeObserver, Boolean> WATCHED = new WeakHashMap<>();
    /** Root views of windows that have glass (for the window-hidden hook's fast check). */
    static final Map<View, Boolean> ROOTS = new WeakHashMap<>();
    /** Glass is off for this process: its shader doesn't compile here, or drawing keeps failing. */
    private static volatile boolean broken;
    /** Draws that failed in a row. One odd frame must not cost the whole process its glass. */
    private static int drawFails;

    /**
     * Does this ROM's graphics engine build the glass shader? Null when it does, else why not.
     * Asked once per process, before anything is installed (see Ability): it is built here
     * exactly as every piece of glass builds its own later.
     */
    static String shaderProblem() {
        try {
            new RuntimeShader(GLASS_AGSL);
            return null;
        } catch (Throwable t) {
            broken = true;
            Report.error("glass shader", t);
            return "its graphics engine doesn't build the glass shader";
        }
    }

    private RuntimeShader shader;
    private final Paint paint = new Paint();
    private Backdrop.Tex bound;
    private final Matrix m = new Matrix();
    private final float[] mv = new float[9];
    private final float[] drawnM = new float[6];
    private boolean hasDrawn;
    private float press, glow, gx, gy;
    private ValueAnimator pressAnim, glowAnim;
    private final java.lang.ref.WeakReference<View> host;
    private int tint;
    // What the "settings" uniforms were last sent for (see draw).
    private int uGen = -1, uStyle;
    private float uL, uT, uR, uB, uRt, uRb, uK, uDp, uES = 1f;
    private boolean uNight;
    /** Text sits on this glass (a notification, a card): the frosted picture and adaptive tint. */
    boolean text;
    /**
     * Scales the lit edge and glints, 0..1. The spec recipe has a floor (0.35 + 0.65k), so a low
     * strength alone can't quiet an edge: cards packed together (a group's notifications) set
     * this low, or their bright top edges read as separator lines - the look this replaces.
     */
    float edgeScale = 1f;
    private boolean boundFrost, uText;
    /** How solid the glass is drawn, 0..1 (a folder's glass fades with HyperOS's own plate). */
    float alpha = 1f;
    /** 0 = normal glass, 1 = plain (inside a group card: no lens, no lit edge), 2 = divided card. */
    int style;

    boolean drawn() {
        return hasDrawn;
    }

    int tintAlpha() {
        return tint >>> 24;
    }

    /** The piece's "on" colour (ARGB, alpha = how much). Redraws when it changes. */
    void setTint(int argb) {
        if (argb == tint) return;
        tint = argb;
        View v = host.get();
        if (v != null && hasDrawn) v.invalidate();
    }

    private GlassLayer(View v) {
        host = new java.lang.ref.WeakReference<>(v);
    }

    static GlassLayer of(View v) {
        GlassLayer g = ALL.get(v);
        if (g == null) {
            g = new GlassLayer(v);
            ALL.put(v, g);
        }
        return g;
    }

    static GlassLayer peek(View v) {
        return ALL.get(v);
    }

    private static final Map<View, GlassLayer[]> EXTRA = new WeakHashMap<>();

    /**
     * Two more layers for the same view: the edges of the cards "underneath" a closed
     * notification group. Not in ALL: they are drawn with the view's own glass and need no
     * following of their own.
     */
    static GlassLayer[] extras(View v) {
        GlassLayer[] e = EXTRA.get(v);
        if (e == null) {
            e = new GlassLayer[]{new GlassLayer(v), new GlassLayer(v)};
            EXTRA.put(v, e);
        }
        return e;
    }

    /**
     * Draw glass in (l,t,r,b) of canvas c (the view's own drawing coordinates).
     * Returns false when there is nothing to draw yet (no backdrop, or turned off).
     */
    boolean draw(View v, Canvas c, float l, float t, float r, float b, float rTop, float rBottom, float k) {
        if (broken || dead || !Conf.glassOn() || k <= 0f || !c.isHardwareAccelerated()) return false;
        if (r - l < 4f || b - t < 4f) return false;
        // (The view's window is asked for only when it changed: this runs for every piece drawn.)
        ViewTreeObserver vto = v.getViewTreeObserver();
        if (vto != watched) {
            watched = vto;
            watch(v, vto);
        }
        Tilt.use(v.getContext());
        Backdrop.Tex tex = Backdrop.get(v);
        if (tex == null) return false;
        if (shader == null) {
            try {
                shader = new RuntimeShader(GLASS_AGSL);
            } catch (Throwable e) {
                broken = true;          // it won't compile the next time either
                Report.error("glass shader", e);
                return false;
            }
            paint.setShader(shader);
            uGen = -1;
            java.util.Arrays.fill(sent, Float.NaN);
            sentTint = false;
        }
        try {
            if (bound != tex || boundFrost != text) {
                shader.setInputShader("bd", text ? tex.frost : tex.shader);
                bound = tex;
                boundFrost = text;
            }
            if (!mapping(v, tex)) return false;
            System.arraycopy(mv, 0, drawnM, 0, 6);
            draws++;
            if (host.get() != null && probe != null && probe.get() == v) {
                probeDraws++;
                probeDrawnY = Math.round(mv[5] / Math.max(0.01f, tex.scale));
            }
            if (!hasDrawn) {
                hasDrawn = true;
                if (!Backdrop.wallpaperMode) CcHook.glassStarted(v);
            }

            float dp = v.getResources().getDisplayMetrics().density;
            boolean night = (v.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                    == Configuration.UI_MODE_NIGHT_YES;
            double a = Math.toRadians(Tilt.angle(Conf.angle));
            int tier = Conf.tier;

            // What can differ from one draw to the next: where the piece is, the light, touch
            // and tilt. Each is sent only when it did: a uniform is a call into native code with
            // a name lookup, and it makes the shader rebuild itself for the draw. A piece that
            // is redrawn in place (a new picture behind it, something animating next to it)
            // sends nothing at all.
            if (differs(0, mv[0], mv[1], mv[2])) shader.setFloatUniform("mx", mv[0], mv[1], mv[2]);
            if (differs(3, mv[3], mv[4], mv[5])) shader.setFloatUniform("my", mv[3], mv[4], mv[5]);
            float lx = (float) -Math.cos(a), ly = (float) Math.sin(a);
            if (differs(6, lx, ly, 0f)) shader.setFloatUniform("light", lx, ly);
            // The glow under the finger: full on Premium, softer on Balanced.
            float gl = tier >= 2 ? glow : glow * 0.55f;
            if (differs(9, gx, gy, gl)) shader.setFloatUniform("touch", gx, gy, gl);
            float tx = Tilt.tiltX(), ty = Tilt.tiltY();
            float flip = Conf.parallaxFlip ? -1f : 1f;
            float px = flip * Tilt.parX(), py = flip * Tilt.parY();
            if (differs(12, tx, ty, press)) {
                shader.setFloatUniform("tilt", tx, ty);
                shader.setFloatUniform("press", press);
            }
            if (differs(15, px, py, 0f)) shader.setFloatUniform("ptilt", px, py);
            if (!sentTint || sentTintValue != tint) {
                sentTint = true;
                sentTintValue = tint;
                shader.setFloatUniform("tint", ((tint >> 16) & 255) / 255f, ((tint >> 8) & 255) / 255f,
                        (tint & 255) / 255f, (tint >>> 24) / 255f * 0.92f);
            }

            // The rest only depends on the settings, the piece's size and shape, and day/night.
            // Each uniform is a call into native code with a name lookup, and a panel has dozens
            // of pieces a frame, so these are sent again only when one of those changed.
            int gen = Conf.gen;
            if (uGen != gen || uL != l || uT != t || uR != r || uB != b || uRt != rTop || uRb != rBottom
                    || uK != k || uDp != dp || uNight != night || uStyle != style || uText != text
                    || uES != edgeScale) {
                uGen = gen; uL = l; uT = t; uR = r; uB = b; uRt = rTop; uRb = rBottom;
                uK = k; uDp = dp; uNight = night; uStyle = style; uText = text; uES = edgeScale;
                float minSide = Math.min(r - l, b - t);
                // Lens edges 0..100: from a thin, gentle rim to a KernelSU-style thick lens (wide
                // band, strong bend). Scaled down on small pieces so they don't turn inside out.
                float lensPx = Math.min(minSide * (0.2f + 0.25f * Conf.lens), (5f + 25f * Conf.lens) * dp);
                float refrPx = (2f + 42f * Conf.lens * Conf.lens) * dp * Math.min(1f, minSide / (60f * dp));
                shader.setFloatUniform("box", l, t, r, b);
                shader.setFloatUniform("radii", rTop, rBottom);
                shader.setFloatUniform("lens", lensPx);
                shader.setFloatUniform("sat", 1.25f + 0.2f * Conf.clarity);
                if (Backdrop.wallpaperMode) {
                    // Launcher: nothing has to be read on this glass (icons carry their own
                    // colours, labels sit outside it), so it stays bright and takes its colour
                    // from the wallpaper in dark mode too. The dark recipe below turned the dock
                    // into a grey slab over a light wallpaper.
                    shader.setFloatUniform("tone", night ? 0.92f : 1.0f);
                    shader.setFloatUniform("veil", night ? 0.08f : 0.14f);
                    shader.setFloatUniform("veilc", 1f, 1f, 1f);
                } else {
                    // Dark mode: deeper glass so white text stays readable; light mode: bright glass.
                    shader.setFloatUniform("tone", night ? 0.74f : 0.97f);
                    shader.setFloatUniform("veil", night ? 0.10f : 0.16f);
                    if (night) shader.setFloatUniform("veilc", 0.08f, 0.08f, 0.10f);
                    else shader.setFloatUniform("veilc", 1f, 1f, 1f);
                }
                shader.setFloatUniform("edgew", Math.max(1f, Conf.strokeWidth * 1.2f * dp));
                shader.setFloatUniform("clear", Conf.glassTest ? 1f : 0f);
                shader.setFloatUniform("para", Conf.parallaxOn ? 40f * dp * Conf.parallax : 0f);
                shader.setFloatUniform("thick", Conf.depth3d);
                shader.setFloatUniform("dark", style == 2 ? 0.35f : 0f);
                // Text glass: white text in dark mode, dark text in light mode.
                shader.setFloatUniform("adapt", !text || Conf.glassTest ? 0f : night ? 0.5f : -0.45f);
                // No shadow for a piece that is part of a bigger card, or in the test window.
                boolean shadow = style != 1 && !Conf.glassTest;
                shader.setFloatUniform("shad", shadow ? (night ? 0.26f : 0.16f) : 0f, 2.5f * dp, 7f * dp);
                if (style == 1) {
                    // Part of a bigger glass card: same picture, no edge of its own, so it blends in.
                    shader.setFloatUniform("refr", 0f);
                    shader.setFloatUniform("chroma", 0f);
                    shader.setFloatUniform("spec", 0f);
                } else {
                    shader.setFloatUniform("refr", Conf.lens > 0f ? refrPx : 0f);
                    shader.setFloatUniform("chroma", (tier >= 2 ? 0.7f : 0.4f) * Conf.lens);
                    shader.setFloatUniform("spec", edgeScale * (style == 2 ? Math.min(1f, 0.2f + 0.4f * k)
                            : Math.min(1f, 0.35f + 0.65f * k)));
                }
            }
            paint.setAlpha(Math.round(255 * Math.max(0f, Math.min(1f, alpha))));
            // Room for the shadow around the shape (clipped away where the view has none).
            float room = style != 1 && !Conf.glassTest ? 10f * dp : 0f;
            c.drawRect(l - room, t - room, r + room, b + room, paint);
            drawFails = 0;
            myFails = 0;
            return true;
        } catch (Throwable e) {
            // Whatever was half sent is sent again in full on the next draw.
            uGen = -1;
            java.util.Arrays.fill(sent, Float.NaN);
            sentTint = false;
            // Three in a row on this piece: it goes without glass (the others keep theirs).
            // Three in a row whoever drew: it is not about one piece, glass is off.
            if (++myFails >= 3) dead = true;
            if (++drawFails >= 3) broken = true;
            Report.error("glass draw", e);
            return false;
        }
    }

    private int myFails;
    private boolean dead;

    // The per-draw uniforms as this shader last got them, three numbers to a slot (NaN = never).
    private final float[] sent = new float[18];
    private boolean sentTint;
    private int sentTintValue;

    private boolean differs(int at, float a, float b, float c) {
        if (sent[at] == a && sent[at + 1] == b && sent[at + 2] == c) return false;
        sent[at] = a;
        sent[at + 1] = b;
        sent[at + 2] = c;
        return true;
    }

    /** Matrix from v's drawing coordinates to backdrop texture pixels, into mv. */
    private boolean mapping(View v, Backdrop.Tex tex) {
        m.reset();
        v.transformMatrixToGlobal(m);         // view -> screen, including animations and scale
        springCorrection(v);
        // We draw in content coordinates (scrolled); the matrix expects view coordinates.
        m.preTranslate(-v.getScrollX(), -v.getScrollY());
        m.postScale(tex.scale, tex.scale);
        m.getValues(mv);
        return true;
    }

    // HyperOS's spring lists (miuix SpringRecyclerView, control center's tile list) show the
    // over-pull at the top/bottom by shifting their drawing by (mSpringX, mSpringY) in draw(),
    // like a scroll, without moving any view. transformMatrixToGlobal can't see it, so the glass
    // slid along with the panel during the stretch. Add that shift for every such parent.
    private static final Map<Class<?>, java.lang.reflect.Field[]> SPRING = new java.util.HashMap<>();
    private final Matrix am = new Matrix();
    private final float[] vec = new float[2];

    private void springCorrection(View v) {
        for (Object o = v.getParent(); o instanceof View; o = ((View) o).getParent()) {
            View p = (View) o;
            java.lang.reflect.Field[] f = springFields(p.getClass());
            if (f == null) continue;
            try {
                float sx = f[0].getType() == int.class ? f[0].getInt(p) : f[0].getFloat(p);
                float sy = f[1].getType() == int.class ? f[1].getInt(p) : f[1].getFloat(p);
                if (sx == 0f && sy == 0f) continue;
                am.reset();
                p.transformMatrixToGlobal(am);
                // mSpringX/Y are the raw pull; what's drawn is damped (miuix's
                // obtainDampingDistance): using the raw value overshot the other way.
                vec[0] = -damp(sx, p.getWidth());
                vec[1] = -damp(sy, p.getHeight());
                am.mapVectors(vec);          // the parent's own scale, no translation
                m.postTranslate(vec[0], vec[1]);
            } catch (Throwable ignored) {
            }
        }
    }

    /** miuix spring damping: rate r = |d|/range (max 1), shown = (r^3/3 - r^2 + r) * range. */
    private static float damp(float d, int range) {
        if (range <= 0 || d == 0f) return 0f;
        float r = Math.min(Math.abs(d) / range, 1f);
        float shown = (r * r * r / 3f - r * r + r) * range;
        return Math.signum(d) * shown;
    }

    private static java.lang.reflect.Field[] springFields(Class<?> c) {
        if (SPRING.containsKey(c)) return SPRING.get(c);
        java.lang.reflect.Field[] r = null;
        java.lang.reflect.Field fx = null, fy = null;
        for (Class<?> k = c; k != null && k != View.class && (fx == null || fy == null); k = k.getSuperclass()) {
            try {
                if (fx == null) fx = k.getDeclaredField("mSpringX");
            } catch (Throwable ignored) {
            }
            try {
                if (fy == null) fy = k.getDeclaredField("mSpringY");
            } catch (Throwable ignored) {
            }
        }
        if (fx != null && fy != null) {
            fx.setAccessible(true);
            fy.setAccessible(true);
            r = new java.lang.reflect.Field[]{fx, fy};
        }
        SPRING.put(c, r);
        return r;
    }

    // ------------------------------------------------------------------ touch: press swell

    static void touch(View v, MotionEvent e) {
        GlassLayer g = ALL.get(v);
        if (g == null || !g.hasDrawn) return;
        int a = e.getActionMasked();
        g.gx = e.getX() + v.getScrollX();
        g.gy = e.getY() + v.getScrollY();
        if (a == MotionEvent.ACTION_DOWN) {
            g.animatePress(1f, 140, false);
            g.animateGlow(1f, 120);
        } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
            g.animatePress(0f, 420, true);
            g.animateGlow(0f, 420);
        } else {
            v.invalidate();     // the bulge and the glow follow the finger
        }
    }

    private void animatePress(float to, long ms, boolean springy) {
        if (pressAnim != null) pressAnim.cancel();
        pressAnim = ValueAnimator.ofFloat(press, to);
        pressAnim.setDuration(ms);
        if (springy) pressAnim.setInterpolator(new OvershootInterpolator(2.2f));
        pressAnim.addUpdateListener(va -> {
            press = (Float) va.getAnimatedValue();
            View v = host.get();
            if (v != null) v.invalidate();
        });
        pressAnim.start();
    }

    private void animateGlow(float to, long ms) {
        if (glowAnim != null) glowAnim.cancel();
        glowAnim = ValueAnimator.ofFloat(glow, to);
        glowAnim.setDuration(ms);
        glowAnim.addUpdateListener(va -> glow = (Float) va.getAnimatedValue());
        glowAnim.start();
    }

    // ------------------------------------------------------------------ keeping it in place

    /** The window (its tree observer) this layer last made sure is being watched. */
    private ViewTreeObserver watched;

    /** Once per window: before each frame, redraw glass whose position changed by animation. */
    private static void watch(View v, final ViewTreeObserver vto) {
        if (!vto.isAlive() || WATCHED.containsKey(vto)) return;
        WATCHED.put(vto, Boolean.TRUE);
        ROOTS.put(v.getRootView(), Boolean.TRUE);
        final java.lang.ref.WeakReference<View> rootRef = new java.lang.ref.WeakReference<>(v.getRootView());
        vto.addOnPreDrawListener(() -> {
            // Runs inside the app's own frame: nothing of ours may ever stop that frame.
            try {
                View root = rootRef.get();
                if (root != null) {
                    checkMoved(root);
                    // Panels only: the island redraws often (timers) and never scrolls.
                    if (root.getHeight() > root.getResources().getDisplayMetrics().heightPixels * 0.3f) kick();
                }
            } catch (Throwable t) {
                Report.error("glass pre-draw", t);
            }
            return true;
        });
    }

    // Some HyperOS animations (scrolling the panel, the close gesture) can move glass without a
    // UI traversal we'd see in onPreDraw. So for a moment after anything happens (a frame, a
    // touch) we also check every vsync. It stops by itself 1.5 s after the last activity.
    private static final android.view.Choreographer.FrameCallback POLL = new android.view.Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            try {
                if (android.os.SystemClock.uptimeMillis() - lastKick <= 1500) {
                    checkMoved(null);      // every glass window in one pass
                    android.view.Choreographer.getInstance().postFrameCallback(this);
                    return;
                }
            } catch (Throwable t) {
                Report.error("glass follow", t);
            }
            polling = false;        // quiet for a while, or something went wrong: the next kick starts it again
        }
    };
    private static boolean polling;
    private static long lastKick;
    private static int moves;

    /** Something happened in a glass window (frame, touch): watch positions for a moment. */
    static void kick() {
        lastKick = android.os.SystemClock.uptimeMillis();
        if (polling || Backdrop.wallpaperMode) return;   // launcher: wallpaper doesn't need it
        polling = true;
        try {
            android.view.Choreographer.getInstance().postFrameCallback(POLL);
        } catch (Throwable t) {
            polling = false;
        }
    }

    private static int checks;

    // Troubleshooting probe: one control center tile, where the view system says it is on screen
    // while the panel scrolls. If the tile visibly moves but these numbers don't, HyperOS moves
    // it in a way apps can't see. Its parents' positions show which one does the scrolling.
    private static java.lang.ref.WeakReference<View> probe;
    private static int draws, probeDraws, probeDrawnY, probeMoves;
    private static int probeMin = Integer.MAX_VALUE, probeMax = Integer.MIN_VALUE;
    private static final int[] LOC = new int[2];

    private static void probe(View root) {
        View p = probe != null ? probe.get() : null;
        if (p == null) {
            for (View v : ALL.keySet()) {
                if (v == null || v.getRootView() != root || !v.isShown()) continue;
                String n = v.getClass().getName() + "/" + (v.getParent() != null ? v.getParent().getClass().getName() : "");
                if (n.contains("QSTileItemIconView")) {
                    p = v;
                    probe = new java.lang.ref.WeakReference<>(v);
                    Report.put("glass.probe_chain_start", chain(v));
                    break;
                }
            }
            if (p == null) return;
        }
        if (p.getRootView() != root || !p.isShown()) return;
        overscrollProbe(p);
        p.getLocationOnScreen(LOC);
        probeMin = Math.min(probeMin, LOC[1]);
        probeMax = Math.max(probeMax, LOC[1]);
        if (checks % 150 == 0) {
            Report.put("glass.probe", "screen y " + probeMin + ".." + probeMax + " now " + LOC[1]
                    + "; glass drawn for y " + probeDrawnY + "; redraws asked " + probeMoves + ", done " + probeDraws
                    + "; all glass draws " + draws);
            Report.put("glass.probe_chain_now", chain(p));
        }
    }

    // Over-pull at the top/bottom of control center's list: which value moves then? Every
    // number-like field of the list whose name hints at spring/over-scroll/stretch, and the
    // stretch of its edge effects, with the smallest and largest value seen.
    private static java.lang.ref.WeakReference<View> listRef;
    private static final ArrayList<java.lang.reflect.Field> LIST_FIELDS = new ArrayList<>();
    private static final ArrayList<java.lang.reflect.Field> LIST_EDGES = new ArrayList<>();
    private static float[] fMin, fMax;
    private static float edgeMax;

    private static void overscrollProbe(View tile) {
        View list = listRef != null ? listRef.get() : null;
        if (list == null) {
            for (Object o = tile.getParent(); o instanceof View; o = ((View) o).getParent()) {
                if (o.getClass().getName().contains("RecyclerView")) {
                    list = (View) o;
                    break;
                }
            }
            if (list == null) return;
            listRef = new java.lang.ref.WeakReference<>(list);
            LIST_FIELDS.clear();
            LIST_EDGES.clear();
            StringBuilder chain = new StringBuilder();
            for (Class<?> c = list.getClass(); c != null && c != View.class; c = c.getSuperclass()) {
                chain.append(c.getName()).append(' ');
                for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                    if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                    Class<?> t = f.getType();
                    String n = f.getName().toLowerCase(java.util.Locale.ROOT);
                    try {
                        if (android.widget.EdgeEffect.class.isAssignableFrom(t)) {
                            f.setAccessible(true);
                            LIST_EDGES.add(f);
                        } else if ((t == float.class || t == int.class) && LIST_FIELDS.size() < 24
                                && (n.contains("spring") || n.contains("over") || n.contains("stretch")
                                || n.contains("glow") || n.contains("offset") || n.contains("pull") || n.contains("bounce"))) {
                            f.setAccessible(true);
                            LIST_FIELDS.add(f);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            fMin = new float[LIST_FIELDS.size()];
            fMax = new float[LIST_FIELDS.size()];
            java.util.Arrays.fill(fMin, Float.MAX_VALUE);
            java.util.Arrays.fill(fMax, -Float.MAX_VALUE);
            Report.put("glass.list_class", chain.toString() + "| edges " + LIST_EDGES.size() + ", fields " + LIST_FIELDS.size());
        }
        for (int i = 0; i < LIST_FIELDS.size(); i++) {
            try {
                java.lang.reflect.Field f = LIST_FIELDS.get(i);
                float v = f.getType() == int.class ? f.getInt(list) : f.getFloat(list);
                fMin[i] = Math.min(fMin[i], v);
                fMax[i] = Math.max(fMax[i], v);
            } catch (Throwable ignored) {
            }
        }
        for (java.lang.reflect.Field f : LIST_EDGES) {
            try {
                Object e = f.get(list);
                if (e instanceof android.widget.EdgeEffect) edgeMax = Math.max(edgeMax, ((android.widget.EdgeEffect) e).getDistance());
            } catch (Throwable ignored) {
            }
        }
        if (checks % 150 == 0) {
            StringBuilder b = new StringBuilder("edge stretch max ").append(edgeMax).append("; ");
            for (int i = 0; i < LIST_FIELDS.size(); i++) {
                if (fMin[i] == Float.MAX_VALUE) continue;
                b.append(LIST_FIELDS.get(i).getName()).append('=').append(Math.round(fMin[i])).append("..")
                        .append(Math.round(fMax[i])).append(' ');
            }
            b.append("| list y/ty/sy ").append(list.getTop()).append('/').append(Math.round(list.getTranslationY()))
                    .append('/').append(list.getScrollY());
            Report.put("glass.list_overscroll", b.toString());
        }
    }

    /** Class:top/translationY/scrollY of v and its parents (to see which one scrolls). */
    private static String chain(View v) {
        StringBuilder b = new StringBuilder();
        int i = 0;
        for (Object o = v; o instanceof View && i < 14; o = ((View) o).getParent(), i++) {
            View x = (View) o;
            b.append(x.getClass().getSimpleName()).append(':').append(x.getTop()).append('/')
                    .append(Math.round(x.getTranslationY())).append('/').append(x.getScrollY());
            if (x.getScaleY() != 1f) b.append("/s").append(Math.round(x.getScaleY() * 100));
            b.append(' ');
        }
        return b.toString();
    }

    private static boolean checking;

    /** Redraw the glass of root's window (null = every window) that moved since it was drawn. */
    private static void checkMoved(View root) {
        if (checking) return;
        checking = true;
        checks++;
        if (checks == 1 || checks == 200 || checks == 2000) Report.put("glass.follow_checks", String.valueOf(checks));
        if (Conf.debug && root != null) {
            try {
                probe(root);
            } catch (Throwable t) {
                Report.error("probe", t);
            }
        }
        // Runs every frame while a panel moves: walk the map itself instead of copying it.
        // Nothing in the loop touches ALL, so the only way the walk can break is the map
        // dropping a collected view half-way; then this pass ends early and the next frame's
        // pass covers it.
        // Cheapest tests first, each a field or two: most glass is not on screen at any one
        // time (a closed panel's tiles, recycled rows), and walking up a view's parents - which
        // is what "is it shown" and "where is it" both do - is kept for the pieces that are.
        final android.os.IBinder window = root != null ? root.getWindowToken() : null;
        try {
            for (Map.Entry<View, GlassLayer> e : ALL.entrySet()) {
                View v = e.getKey();
                GlassLayer g = e.getValue();
                if (v == null || g == null || !g.hasDrawn || g.bound == null || !v.isAttachedToWindow()) continue;
                if (v.getWindowVisibility() != View.VISIBLE) continue;
                if (root != null && (window != null ? v.getWindowToken() != window : v.getRootView() != root)) continue;
                if (!v.isShown()) continue;
                try {
                    g.mapping(v, g.bound);
                    for (int i = 0; i < 6; i++) {
                        float tol = i == 2 || i == 5 ? 0.15f : 0.002f;      // translation: texture px
                        if (Math.abs(g.mv[i] - g.drawnM[i]) > tol) {
                            // Remember it as drawn now: if it can't draw (panel closing), we don't
                            // ask for frames forever.
                            System.arraycopy(g.mv, 0, g.drawnM, 0, 6);
                            if (probe != null && probe.get() == v) probeMoves++;
                            // Ask the view and its parent: some HyperOS containers redraw a child
                            // only when they are invalidated themselves.
                            v.invalidate();
                            if (v.getParent() instanceof View) ((View) v.getParent()).invalidate();
                            moves++;
                            if (moves == 1 || moves == 50 || moves == 500) {
                                Report.put("glass.follow", moves + " moves redrawn (last: " + v.getClass().getSimpleName()
                                        + " moved to y=" + Math.round(g.mv[5] / Math.max(0.01f, g.bound.scale)) + ")");
                            }
                            break;
                        }
                    }
                } catch (Throwable t) {
                    Report.error("glass move", t);
                }
            }
        } catch (java.util.ConcurrentModificationException ignored) {
        } finally {
            checking = false;
        }
    }

    /** New backdrop for root's window (null = every window): redraw its glass. */
    static void backdropChanged(View root) {
        for (View v : new ArrayList<>(ALL.keySet())) {
            if (v != null && (root == null || v.getRootView() == root)) v.invalidate();
        }
    }

    static void lightChanged() {
        for (View v : new ArrayList<>(ALL.keySet())) {
            if (v != null && v.isShown()) v.invalidate();
        }
    }

    /** The most visible glass of root's window (alpha including parents), 0 if none shows. */
    static float maxAlphaIn(View root) {
        float max = 0f;
        for (View v : new ArrayList<>(ALL.keySet())) {
            if (v == null || v.getRootView() != root || !v.isShown()) continue;
            float a = 1f;
            for (Object o = v; o instanceof View && a > 0f; o = ((View) o).getParent()) a *= ((View) o).getAlpha();
            max = Math.max(max, a);
        }
        return max;
    }

    private static final android.graphics.Rect VISIBLE_RECT = new android.graphics.Rect();

    static boolean anyVisible() {
        return anyVisibleIn(null);
    }

    /** Is any glass in root's window (null = any window) really visible, not faded out? */
    static boolean anyVisibleIn(View root) {
        for (View v : new ArrayList<>(ALL.keySet())) {
            if (v == null || (root != null && v.getRootView() != root) || !v.isShown()) continue;
            GlassLayer g = ALL.get(v);
            if (g == null || !g.hasDrawn) continue;
            float alpha = 1f;
            for (Object o = v; o instanceof View; o = ((View) o).getParent()) alpha *= ((View) o).getAlpha();
            if (alpha > 0.02f && v.getWidth() > 0 && v.getGlobalVisibleRect(VISIBLE_RECT)) return true;
        }
        return false;
    }

}
