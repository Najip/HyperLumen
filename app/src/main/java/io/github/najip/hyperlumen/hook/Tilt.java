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
    private static float drawnTx, drawnTy, baseRoll = Float.NaN, basePitch = Float.NaN;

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
                app = ctx.getApplicationContext();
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
            running = sm.registerListener(INSTANCE, sensor, 33_000, 100_000, MAIN);
            if (running) MAIN.postDelayed(Tilt::checkIdle, IDLE_MS);
        } catch (Throwable t) {
            unavailable = true;
            Report.error("tilt", t);
        }
    }

    private static void checkIdle() {
        if (!running) return;
        long idle = SystemClock.uptimeMillis() - lastUse;
        // Still drawn recently, or glass still on screen (a static open panel draws nothing).
        if (idle >= IDLE_MS && screenOn() && GlassLayer.anyVisible()) {
            lastUse = SystemClock.uptimeMillis();
            idle = 0;
        }
        if (idle >= IDLE_MS || !enabled()) {
            sm.unregisterListener(INSTANCE);
            running = false;
            return;
        }
        MAIN.postDelayed(Tilt::checkIdle, IDLE_MS - idle + 50);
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
        SensorManager.getRotationMatrixFromVector(rot, e.values);
        SensorManager.getOrientation(rot, ori);
        // roll: left/right tilt, pitch: towards/away from you. Both move the light, up to ~40°.
        float roll = (float) Math.toDegrees(ori[2]), pitch = (float) Math.toDegrees(ori[1]);
        float target = clamp(roll * 0.9f, -40f, 40f) + clamp((pitch + 45f) * 0.4f, -15f, 15f);
        if (!Float.isNaN(baseRoll)) target = clamp((roll - baseRoll) * 3f + (pitch - basePitch) * 1.5f, -70f, 70f);
        offset += (target - offset) * 0.25f;       // smoothing: no jitter from the sensor
        // 3D glass: how far the phone is tilted from the way you've been holding it. The resting
        // position follows slowly, so held still it settles back to the centre (like iOS's
        // parallax wallpaper), and only movement shows.
        if (Float.isNaN(baseRoll)) {
            baseRoll = roll;
            basePitch = pitch;
        }
        // ~5 s to settle; full effect at 15 degrees of tilt.
        baseRoll += (roll - baseRoll) * 0.006f;
        basePitch += (pitch - basePitch) * 0.006f;
        float nx = clamp((roll - baseRoll) / 15f, -1f, 1f), ny = clamp((pitch - basePitch) / 15f, -1f, 1f);
        tx += (nx - tx) * 0.3f;
        ty += (ny - ty) * 0.3f;
        boolean moved3d = Math.abs(tx - drawnTx) > 0.02f || Math.abs(ty - drawnTy) > 0.02f;
        if (moved3d) {
            drawnTx = tx;
            drawnTy = ty;
        }
        if (Math.abs(offset - drawnOffset) > 0.8f || moved3d) {
            drawnOffset = offset;
            GlassLayer.lightChanged();
            Highlight.lightChanged(false);
        }
        long now = SystemClock.uptimeMillis();
        // HyperOS's native edge needs a call per view: only a few times a second, on real change.
        if (Math.abs(offset - strokeOffset) > 4f && now - strokeTime > 250) {
            strokeOffset = offset;
            strokeTime = now;
            Highlight.lightChanged(true);
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
