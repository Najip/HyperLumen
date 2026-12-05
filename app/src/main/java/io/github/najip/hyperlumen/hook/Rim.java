package io.github.najip.hyperlumen.hook;

import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.RuntimeShader;
import android.graphics.Shader;

/**
 * Our own highlight rim, for places and devices where HyperOS doesn't draw one.
 *
 * Two renderers:
 *  - AGSL (Balanced / Premium): a rounded-rect distance field lit from one direction, with a
 *    soft inner bloom, an optional glossy sheen and a touch glow. It runs on the GPU in the same
 *    pass as the view, never reads the screen behind it, and when there is no sheen or glow it
 *    only shades a thin ring along the edge (not the whole card).
 *  - Paint (Efficient, or if AGSL fails to compile): a plain gradient stroke.
 *
 * One Rim per view. Not thread-safe: only call from that view's UI thread.
 */
final class Rim {
    // Keep uniform names unique: a repeated name breaks the whole shader.
    private static final String AGSL = ""
            + "uniform float4 box;\n"          // left, top, right, bottom (px)
            + "uniform float2 radii;\n"        // top corners, bottom corners (px)
            + "uniform float width;\n"         // rim width (px)
            + "uniform float2 light;\n"        // unit vector pointing away from the light
            + "uniform float rim;\n"           // 0..1
            + "uniform float sheen;\n"         // 0..1
            + "uniform float3 glow;\n"         // touch x, y (px), amount 0..1
            + "half4 main(float2 xy) {\n"
            + "  float2 hs = (box.zw - box.xy) * 0.5;\n"
            + "  float2 p = xy - (box.xy + box.zw) * 0.5;\n"
            + "  float rad = min(p.y < 0.0 ? radii.x : radii.y, min(hs.x, hs.y));\n"
            + "  float2 q = abs(p) - hs + float2(rad);\n"
            + "  float d = length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - rad;\n"
            + "  float inside = 1.0 - smoothstep(-0.75, 0.75, d);\n"
            + "  if (inside <= 0.0) { return half4(0.0); }\n"
            + "  float2 n = float2(0.0);\n"
            + "  if (q.x > 0.0 && q.y > 0.0) { n = normalize(q) * sign(p); }\n"
            + "  else if (q.x > q.y) { n = float2(sign(p.x), 0.0); }\n"
            + "  else { n = float2(0.0, sign(p.y)); }\n"
            + "  float facing = dot(n, -light);\n"
            + "  float lit = 0.10 + 1.05 * pow(max(facing, 0.0), 1.8) + 0.22 * pow(max(-facing, 0.0), 2.2);\n"
            + "  float band = 1.0 - smoothstep(0.0, width, -d);\n"
            + "  float a = rim * band * lit;\n"
            + "  a += rim * 0.18 * (1.0 - smoothstep(0.0, width * 6.0, -d)) * max(facing, 0.0);\n"
            + "  float along = dot(p / max(hs.x, hs.y), -light);\n"
            + "  a += sheen * 0.09 * smoothstep(-0.2, 1.0, along);\n"
            + "  if (glow.z > 0.0) {\n"
            + "    float g = exp(-length(xy - glow.xy) / (width * 30.0));\n"
            + "    a += glow.z * g * (0.10 + 0.9 * band);\n"
            + "  }\n"
            + "  a = clamp(a * inside, 0.0, 1.0);\n"
            + "  return half4(a, a, a, a);\n"
            + "}\n";

    /** Set once AGSL fails anywhere in this process; everyone falls back to Paint. */
    private static volatile boolean agslBroken;

    private RuntimeShader shader;
    private final Paint shaderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF rect = new RectF();
    private final float[] radii = new float[8];

    // Cache key for the path / gradient
    private float cl, ct, cr, cb, crt, crb, cw, cang;
    private boolean cRing, cValid;

    Rim() {
        strokePaint.setStyle(Paint.Style.STROKE);
    }

    /**
     * Draw the rim inside (l,t,r,b).
     *
     * @param rTop    corner radius of the top corners (px)
     * @param rBottom corner radius of the bottom corners (px)
     * @param width   rim width (px)
     * @param rimK    rim strength 0..1 (0 = no rim, e.g. HyperOS already draws one)
     * @param sheenK  glossy sheen 0..1
     * @param glowK   touch glow 0..1 at (gx, gy)
     * @param agsl    allowed to use the shader (tier >= Balanced)
     */
    void draw(Canvas c, float l, float t, float r, float b, float rTop, float rBottom,
              float width, float angleDeg, float rimK, float sheenK, float glowK, float gx, float gy,
              boolean agsl) {
        if (r - l < 2f || b - t < 2f || (rimK <= 0f && sheenK <= 0f && glowK <= 0f)) return;
        if (agsl && !agslBroken && c.isHardwareAccelerated()) {
            try {
                drawShader(c, l, t, r, b, rTop, rBottom, width, angleDeg, rimK, sheenK, glowK, gx, gy);
                return;
            } catch (Throwable e) {
                agslBroken = true;
                Report.error("agsl", e);
            }
        }
        if (rimK > 0f) drawStroke(c, l, t, r, b, rTop, rBottom, width, angleDeg, rimK);
    }

    private void drawShader(Canvas c, float l, float t, float r, float b, float rTop, float rBottom,
                            float width, float angleDeg, float rimK, float sheenK, float glowK,
                            float gx, float gy) {
        if (shader == null) {
            shader = new RuntimeShader(AGSL);
            shaderPaint.setShader(shader);
        }
        double a = Math.toRadians(angleDeg);
        // angle 135 = light at top-left; vector points away from the light (down-right).
        float lx = (float) -Math.cos(a), ly = (float) Math.sin(a);
        shader.setFloatUniform("box", l, t, r, b);
        shader.setFloatUniform("radii", rTop, rBottom);
        shader.setFloatUniform("width", Math.max(0.5f, width));
        shader.setFloatUniform("light", lx, ly);
        shader.setFloatUniform("rim", rimK);
        shader.setFloatUniform("sheen", sheenK);
        shader.setFloatUniform("glow", gx, gy, glowK);
        boolean ring = sheenK <= 0f && glowK <= 0f;
        if (ring) {
            // Only shade the edge band: outer shape minus an inset copy (even-odd fill).
            // The ring's shape doesn't depend on the light: with tilt on, the angle changes every
            // frame and must not rebuild the path.
            buildPath(l, t, r, b, rTop, rBottom, width, 0f, true);
            c.drawPath(path, shaderPaint);
        } else {
            c.drawRect(l, t, r, b, shaderPaint);
        }
    }

    private void drawStroke(Canvas c, float l, float t, float r, float b, float rTop, float rBottom,
                            float width, float angleDeg, float k) {
        buildPath(l, t, r, b, rTop, rBottom, width, angleDeg, false);
        strokePaint.setStrokeWidth(Math.max(0.5f, width));
        strokePaint.setAlpha(Math.round(255 * Math.min(1f, k)));
        c.drawPath(path, strokePaint);
    }

    private void buildPath(float l, float t, float r, float b, float rTop, float rBottom,
                           float width, float angleDeg, boolean ring) {
        if (cValid && cl == l && ct == t && cr == r && cb == b && crt == rTop && crb == rBottom
                && cw == width && cang == angleDeg && cRing == ring) return;
        cl = l; ct = t; cr = r; cb = b; crt = rTop; crb = rBottom; cw = width; cang = angleDeg;
        cRing = ring;
        cValid = true;
        path.reset();
        if (ring) {
            path.setFillType(Path.FillType.EVEN_ODD);
            addRound(l, t, r, b, rTop, rBottom, 0f);
            addRound(l, t, r, b, rTop, rBottom, width * 6f + 2f);
        } else {
            path.setFillType(Path.FillType.WINDING);
            float h = width / 2f;
            addRound(l, t, r, b, rTop, rBottom, h);
            // Gradient: bright on the light side, faint on the far side, a small echo at the end.
            double a = Math.toRadians(angleDeg);
            float cx = (l + r) / 2f, cy = (t + b) / 2f, ext = Math.max(r - l, b - t) / 2f;
            float dx = (float) Math.cos(a) * ext, dy = (float) -Math.sin(a) * ext;
            strokePaint.setShader(new LinearGradient(cx + dx, cy + dy, cx - dx, cy - dy,
                    new int[]{0xF2FFFFFF, 0x33FFFFFF, 0x14FFFFFF, 0x55FFFFFF},
                    new float[]{0f, 0.45f, 0.8f, 1f}, Shader.TileMode.CLAMP));
        }
    }

    private void addRound(float l, float t, float r, float b, float rTop, float rBottom, float inset) {
        rect.set(l + inset, t + inset, r - inset, b - inset);
        if (rect.width() <= 0f || rect.height() <= 0f) return;
        float max = Math.min(rect.width(), rect.height()) / 2f;
        float tr = Math.max(0f, Math.min(max, rTop - inset)), br = Math.max(0f, Math.min(max, rBottom - inset));
        radii[0] = radii[1] = radii[2] = radii[3] = tr;
        radii[4] = radii[5] = radii[6] = radii[7] = br;
        path.addRoundRect(rect, radii, Path.Direction.CW);
    }
}
