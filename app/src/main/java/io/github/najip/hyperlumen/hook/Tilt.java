package io.github.najip.hyperlumen.hook;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

/**
 * The light on the glass follows how the phone is tilted, like Liquid Glass.
 *
 * Uses the game rotation sensor (gyro + accelerometer, no compass), which phones run in a
 * low-power sensor hub. It is switched on only while glass is being drawn and off again 1.5 s
 * after the last glass frame, so it never runs with the panel closed or the screen off.
 * SystemUI uses it on Balanced and Premium; the launcher (always on screen) only on Premium.
 */
final class Tilt implements SensorEventListener {
    private static final Tilt INSTANCE = new Tilt();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final long IDLE_MS = 1500;

    private static SensorManager sm;
    private static Sensor sensor;
    private static boolean running, unavailable;
    private static long lastUse;
    /** Light direction offset in degrees, smoothed. */
    private static volatile float offset;
    private static float drawnOffset, strokeOffset;
    private static long strokeTime;
    static volatile boolean launcher;

    /** Tilt for 3D glass, -1..1 each: x = left/right, y = towards/away from you. 0 when off. */
    static volatile float tx, ty;
    private static float drawnTx, drawnTy, drawnPx, drawnPy, baseRoll = Float.NaN, basePitch = Float.NaN;

    private static volatile float px, py;

    static float parX() {
        return enabled() ? px : 0f;
    }

    static float parY() {
        return enabled() ? py : 0f;
    }

    static float tiltX() {
        return enabled() ? tx : 0f;
    }

    static float tiltY() {
        return enabled() ? ty : 0f;
    }

    private final float[] rot = new float[9];
    private final float[] ori = new float[3];

    /** Light angle to use now: the user's angle plus the tilt (when enabled). */
    static float angle(float base) {
        return enabled() ? base + offset : base;
    }

    static boolean enabled() {
        return Conf.tilt && Conf.glassOn() && (!launcher || Conf.tier >= 2) && !unavailable;
    }

    /** Glass was drawn just now: make sure the sensor runs. Main thread. */
    static void use(Context ctx) {
        if (!enabled()) return;
        lastUse = SystemClock.uptimeMillis();
        if (running) return;
        try {
            if (sm == null) {
                // Control center's plugin context has no application context on HyperOS.
                app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
                sm = app.getSystemService(SensorManager.class);
                sensor = sm != null ? sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) : null;
                if (sensor == null) {
                    unavailable = true;
                    Report.put("glass.tilt", "no rotation sensor");
                    return;
                }
                Report.put("glass.tilt", "on");
            }
            // ~30 updates a second, batched by the sensor hub when the CPU sleeps.
            // ~60 updates a second while glass is on screen (batched by the sensor hub otherwise).
            running = sm.registerListener(INSTANCE, sensor, 16_000, 50_000, MAIN);
            if (running) {
                MAIN.postDelayed(Tilt::checkIdle, IDLE_MS);
            } else {
                // Refused: don't ask the sensor service again on every glass draw.
                unavailable = true;
                Report.put("glass.tilt", "sensor refused");
            }
        } catch (Throwable t) {
            unavailable = true;
            Report.error("tilt", t);
        }
    }

    private static void checkIdle() {
        if (!running) return;
        try {
            long idle = SystemClock.uptimeMillis() - lastUse;
            // Still drawn recently, or glass still on screen (a static open panel draws nothing).
            if (idle >= IDLE_MS && screenOn() && GlassLayer.anyVisible()) {
                lastUse = SystemClock.uptimeMillis();
                idle = 0;
            }
            if (idle >= IDLE_MS || !enabled()) {
                stop();
                return;
            }
            MAIN.postDelayed(Tilt::checkIdle, IDLE_MS - idle + 50);
        } catch (Throwable t) {
            // Whatever it was, a sensor must never be left running because of it.
            stop();
            Report.error("tilt idle check", t);
        }
    }

    private static void stop() {
        running = false;
        try {
            sm.unregisterListener(INSTANCE);
        } catch (Throwable ignored) {
        }
    }

    private static Context app;

    private static boolean screenOn() {
        try {
            android.os.PowerManager pm = app != null ? app.getSystemService(android.os.PowerManager.class) : null;
            return pm == null || pm.isInteractive();
        } catch (Throwable t) {
            return true;
        }
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        // Called by the system some 60 times a second, on the app's main thread: an exception
        // here would take the whole app down, so the sensor is given up instead.
        try {
            sensed(e);
        } catch (Throwable t) {
            unavailable = true;
            stop();
            Report.error("tilt sensor", t);
        }
    }

    private void sensed(SensorEvent e) {
        SensorManager.getRotationMatrixFromVector(rot, e.values);
        SensorManager.getOrientation(rot, ori);
        // roll: left/right tilt, pitch: towards/away from you.
        float roll = (float) Math.toDegrees(ori[2]), pitch = (float) Math.toDegrees(ori[1]);
        // Sensitivity: full effect at 30 degrees of tilt (0) down to 5 degrees (100); more
        // sensitive also means less smoothing, so it follows the hand with no lag.
        float full = 30f - 25f * Conf.gyroSens;
        float follow = 0.3f + 0.6f * Conf.gyroSens;
        float nx, ny, target;
        if (Conf.gyroGravity) {
            // Follow gravity: the light comes from the real "up" (sky), the depth follows how the
            // phone is actually held. Nothing settles back: it is the phone's real attitude.
            // World up seen in the phone's own axes = third row of the rotation matrix.
            float upX = rot[6], upY = rot[7], upZ = rot[8];
            float g = (float) Math.toDegrees(Math.atan2(upY, upX));     // 90 = up the screen
            target = g - 90f;
            float k = (float) Math.sin(Math.toRadians(full));
            nx = clamp(upX / k, -1f, 1f);
            ny = clamp((upZ - 0.64f) / k, -1f, 1f);                       // 0.64: usual holding angle
        } else {
            // Relative to how you've been holding it: the resting position follows over ~5 s,
            // so held still it settles back to the centre (like iOS's parallax wallpaper).
            if (Float.isNaN(baseRoll)) {
                baseRoll = roll;
                basePitch = pitch;
            }
            baseRoll += (roll - baseRoll) * 0.006f;
            basePitch += (pitch - basePitch) * 0.006f;
            target = clamp((roll - baseRoll) * 3f + (pitch - basePitch) * 1.5f, -70f, 70f);
            nx = clamp((roll - baseRoll) / full, -1f, 1f);
            ny = clamp((pitch - basePitch) / full, -1f, 1f);
        }
        // Smooth the light as a direction, not an angle: an angle jumps where it wraps round
        // (+180 to -180), which made the light flip instead of gliding round the edge.
        double ta = Math.toRadians(target);
        lvx += ((float) Math.cos(ta) - lvx) * follow;
        lvy += ((float) Math.sin(ta) - lvy) * follow;
        if (lvx * lvx + lvy * lvy > 1e-4f) offset = (float) Math.toDegrees(Math.atan2(lvy, lvx));
        tx += (nx - tx) * follow;
        ty += (ny - ty) * follow;
        // Parallax has its own smoothness: 0 = follows instantly, 100 = floats behind slowly.
        float pf = 1f - 0.95f * Conf.parallaxSmooth;
        px += (tx - px) * pf;
        py += (ty - py) * pf;
        boolean moved3d = Math.abs(tx - drawnTx) > 0.01f || Math.abs(ty - drawnTy) > 0.01f
                || Math.abs(px - drawnPx) > 0.01f || Math.abs(py - drawnPy) > 0.01f;
        if (moved3d) {
            drawnTx = tx;
            drawnTy = ty;
            drawnPx = px;
            drawnPy = py;
        }
        if (angleDiff(offset, drawnOffset) > 0.5f || moved3d) {
            drawnOffset = offset;
            GlassLayer.lightChanged();
            Highlight.lightChanged(false);
        }
        long now = SystemClock.uptimeMillis();
        if (Conf.debug && now - reportTime > 3000) {   // Diagnostics: is the sensor feeding the glass?
            reportTime = now;
            Report.put("glass.tilt_now", String.format(java.util.Locale.ROOT, "x %.2f y %.2f light %+.0f deg (%s)",
                    tx, ty, offset, Conf.gyroGravity ? "gravity" : "relative"));
        }
        // HyperOS's native edge needs a call per view: only a few times a second, on real change.
        if (angleDiff(offset, strokeOffset) > 4f && now - strokeTime > 250) {
            strokeOffset = offset;
            strokeTime = now;
            Highlight.lightChanged(true);
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }

    private static float lvx = 1f, lvy;
    private static long reportTime;

    /** Shortest difference between two angles in degrees (0..180). */
    private static float angleDiff(float a, float b) {
        float d = Math.abs(a - b) % 360f;
        return d > 180f ? 360f - d : d;
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
