package io.github.najip.hyperlumen.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.MotionEvent;
import android.view.View;

/**
 * The sample glass tile at the top of the Look tab.
 *
 * It shows what the look settings do before you open control center: where the light comes
 * from, how wide the lit edge is, how frosted the glass is and how thick it looks. Dragging
 * anywhere on it moves the light (the same value as the "Light direction" slider).
 *
 * Plain Canvas drawing (gradients, no shaders, nothing behind it is read), redrawn only when a
 * value changes. It is a sketch of the effect, not the real shader that runs in System UI.
 */
final class LumenPreview extends View {

    interface OnLight {
        /** angle 0-359 (135 = from the top-left); done = the finger lifted. */
        void onLight(int angle, boolean done);
    }

    private final float dp;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path clip = new Path();
    private final Path tileClip = new Path();
    private final RectF frame = new RectF();
    private final RectF tile = new RectF();
    private final RectF inner = new RectF();

    // Scene colours: backdrop start / end, two soft blobs.
    private int c0 = 0xFF24406E, c1 = 0xFF0E1830, blobA = 0xFF6E9BFF, blobB = 0xFFFF9E6B;

    private int angle = 135;          // degrees, 135 = light from the top-left
    private float edge = 1f;          // multiplier of 1 dp
    private float clarity = 0.85f;    // 0 frosted .. 1 clear
    private float bevel = 0.5f;       // 0 flat .. 1 thick
    private float strength = 0.8f;    // 0..1
    private boolean glass = true;     // liquid glass drawn (off: a plain frosted tile)
    private boolean sheen = true;     // Balanced / Premium
    private boolean active = true;    // module enabled
    private OnLight listener;

    LumenPreview(Context c) {
        super(c);
        dp = c.getResources().getDisplayMetrics().density;
        stroke.setStyle(Paint.Style.STROKE);
        text.setTextSize(12.5f * dp);
        text.setColor(0xB3FFFFFF);
        setContentDescription("Preview of the glass. Drag to move the light.");
    }

    void setColors(int start, int end, int blob1, int blob2) {
        c0 = start;
        c1 = end;
        blobA = blob1;
        blobB = blob2;
        invalidate();
    }

    void setOnLight(OnLight l) {
        listener = l;
    }

    /** All the values the picture depends on, in one call. */
    void set(int angleDeg, float edgeWidth, float clarity01, float bevel01, float strength01,
             boolean glassOn, boolean sheenOn, boolean enabled) {
        angle = ((angleDeg % 360) + 360) % 360;
        edge = edgeWidth;
        clarity = clarity01;
        bevel = bevel01;
        strength = strength01;
        glass = glassOn;
        sheen = sheenOn;
        active = enabled;
        invalidate();
    }

    void setAngle(int angleDeg) {
        angle = ((angleDeg % 360) + 360) % 360;
        invalidate();
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec);
        setMeasuredDimension(w, Math.round(176 * dp));
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        frame.set(0, 0, w, h);
        float fr = 26 * dp;

        // ---- what is "behind" the glass: a dim scene with two soft lights
        clip.rewind();
        clip.addRoundRect(frame, fr, fr, Path.Direction.CW);
        int save = c.save();
        c.clipPath(clip);
        paint.setStyle(Paint.Style.FILL);
        paint.setShader(new LinearGradient(0, 0, w, h, c0, c1, Shader.TileMode.CLAMP));
        c.drawRect(frame, paint);
        paint.setShader(new RadialGradient(w * 0.22f, h * 0.30f, h * 0.75f,
                withAlpha(blobA, 0.85f), withAlpha(blobA, 0f), Shader.TileMode.CLAMP));
        c.drawRect(frame, paint);
        paint.setShader(new RadialGradient(w * 0.80f, h * 0.78f, h * 0.70f,
                withAlpha(blobB, 0.75f), withAlpha(blobB, 0f), Shader.TileMode.CLAMP));
        c.drawRect(frame, paint);
        paint.setShader(null);

        // ---- the tile
        float tw = Math.min(w * 0.56f, 220 * dp), th = h * 0.54f;
        float cx = w / 2f, cy = h / 2f - 4 * dp;
        tile.set(cx - tw / 2f, cy - th / 2f, cx + tw / 2f, cy + th / 2f);
        float tr = 24 * dp;
        // Light direction as a vector pointing at the light (135 degrees = up and to the left).
        double a = Math.toRadians(angle);
        float lx = (float) Math.cos(a), ly = (float) -Math.sin(a);
        float ext = Math.max(tw, th) / 2f;

        // Body: frosted when clarity is low, nearly clear when it is high.
        float body = glass ? 0.34f - 0.24f * clarity : 0.26f;
        paint.setColor(withAlpha(0xFFFFFFFF, body));
        c.drawRoundRect(tile, tr, tr, paint);

        if (active) {
            tileClip.rewind();
            tileClip.addRoundRect(tile, tr, tr, Path.Direction.CW);
            int s2 = c.save();
            c.clipPath(tileClip);
            if (sheen) {
                // A soft wash of light across the face, from the lit side.
                paint.setShader(new LinearGradient(cx + lx * ext, cy + ly * ext, cx - lx * ext * 0.2f, cy - ly * ext * 0.2f,
                        withAlpha(0xFFFFFFFF, 0.20f * strength), 0x00FFFFFF, Shader.TileMode.CLAMP));
                c.drawRect(tile, paint);
                paint.setShader(null);
            }
            if (glass && bevel > 0f) {
                // Thickness: a wide band inside the edge, lit on one side and shaded on the other.
                float bw = 9 * dp;
                inner.set(tile);
                inner.inset(bw / 2f, bw / 2f);
                stroke.setStrokeWidth(bw);
                stroke.setShader(new LinearGradient(cx + lx * ext, cy + ly * ext, cx - lx * ext, cy - ly * ext,
                        new int[]{withAlpha(0xFFFFFFFF, 0.34f * bevel), 0x00FFFFFF, 0x00000000, withAlpha(0xFF000000, 0.30f * bevel)},
                        new float[]{0f, 0.42f, 0.58f, 1f}, Shader.TileMode.CLAMP));
                c.drawRoundRect(inner, tr - bw / 2f, tr - bw / 2f, stroke);
            }
            c.restoreToCount(s2);

            // The lit edge: bright facing the light, faint on the far side, a small echo at the end.
            float sw = Math.max(1f, edge * dp);
            inner.set(tile);
            inner.inset(sw / 2f, sw / 2f);
            stroke.setStrokeWidth(sw);
            float k = 0.35f + 0.65f * strength;
            stroke.setShader(new LinearGradient(cx + lx * ext, cy + ly * ext, cx - lx * ext, cy - ly * ext,
                    new int[]{withAlpha(0xFFFFFFFF, 0.95f * k), withAlpha(0xFFFFFFFF, 0.20f * k),
                            withAlpha(0xFFFFFFFF, 0.08f * k), withAlpha(0xFFFFFFFF, 0.33f * k)},
                    new float[]{0f, 0.45f, 0.8f, 1f}, Shader.TileMode.CLAMP));
            c.drawRoundRect(inner, tr - sw / 2f, tr - sw / 2f, stroke);
            stroke.setShader(null);
        }

        // ---- the light itself, on an oval around the tile
        float rx = w / 2f - 22 * dp, ry = h / 2f - 20 * dp;
        float sx = w / 2f + lx * rx, sy = h / 2f + ly * ry;
        paint.setShader(new RadialGradient(sx, sy, 20 * dp, 0x66FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP));
        c.drawCircle(sx, sy, 20 * dp, paint);
        paint.setShader(null);
        paint.setColor(0xFFFFFFFF);
        c.drawCircle(sx, sy, 5 * dp, paint);

        if (!active) {
            paint.setColor(0x66000000);
            c.drawRect(frame, paint);
        }
        c.drawText(active ? "Drag to move the light" : "HyperLumen is switched off", 16 * dp, h - 14 * dp, text);
        c.restoreToCount(save);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (!isEnabled() || listener == null) return false;
        int action = e.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN && getParent() != null) {
            // The page scrolls vertically; while a finger is on the preview it is ours.
            getParent().requestDisallowInterceptTouchEvent(true);
        }
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE
                || action == MotionEvent.ACTION_UP) {
            float dx = e.getX() - getWidth() / 2f, dy = e.getY() - getHeight() / 2f;
            if (dx * dx + dy * dy > 16 * dp * dp) {      // too close to the centre: no clear direction
                int deg = (int) Math.round(Math.toDegrees(Math.atan2(-dy, dx)));
                angle = ((deg % 360) + 360) % 360;
                invalidate();
            }
            listener.onLight(angle, action == MotionEvent.ACTION_UP);
            return true;
        }
        if (action == MotionEvent.ACTION_CANCEL) {
            listener.onLight(angle, true);
            return true;
        }
        return false;
    }

    private static int withAlpha(int color, float alpha) {
        int a = Math.round(255 * Math.max(0f, Math.min(1f, alpha)));
        return (a << 24) | (color & 0x00FFFFFF);
    }
}
