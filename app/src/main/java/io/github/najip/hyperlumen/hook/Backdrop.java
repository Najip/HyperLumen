package io.github.najip.hyperlumen.hook;

import android.app.WallpaperManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.ColorSpace;
import android.graphics.HardwareRenderer;
import android.graphics.PixelFormat;
import android.graphics.RecordingCanvas;
import android.graphics.Rect;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.hardware.HardwareBuffer;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.SurfaceControl;
import android.view.View;
import android.view.ViewParent;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * What is behind the glass, as a small GPU texture.
 *
 * SystemUI (control center, notification shade, lock screen): one screenshot of the display
 * taken as the panel opens. The app or wallpaper behind it doesn't move while the panel is
 * open, so one picture serves every frame of the session.
 *
 * Never retaken while the panel shows: on HyperOS 3 control center and the shade share the
 * NotificationShade window, which screenshots don't leave out (not by surface, not by name).
 * A picture taken then contains the panel, and tiles showing copies of themselves follow every
 * move. That is also why there is no live refresh behind playing video.
 *
 * Launcher: the wallpaper (that is what is behind the dock and folders), loaded once and again
 * only when the wallpaper changes.
 *
 * Cost: the screenshot is taken at a fraction of the screen size (frameScale) and blurred on the
 * GPU (RenderEffect into an ImageReader), so no pixel ever goes through the CPU. The result stays
 * a hardware bitmap that the glass shader samples directly.
 */
final class Backdrop {
    static final class Tex {
        /** Lightly blurred (the Clarity setting): clear glass for buttons, the dock, folders. */
        final BitmapShader shader;
        /** Heavily blurred (the Frost setting): glass with text on it. The same as shader if that failed. */
        final BitmapShader frost;
        final float scale;          // texture px per screen px
        final WeakReference<View> root;
        final int width, height;
        final long time = SystemClock.uptimeMillis();

        Tex(Bitmap b, Bitmap frosted, float scale, View root) {
            this.shader = new BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            this.shader.setFilterMode(BitmapShader.FILTER_MODE_LINEAR);
            if (frosted != null && frosted != b) {
                this.frost = new BitmapShader(frosted, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                this.frost.setFilterMode(BitmapShader.FILTER_MODE_LINEAR);
            } else {
                this.frost = this.shader;
            }
            this.scale = scale;
            this.root = new WeakReference<>(root);
            this.width = b.getWidth();
            this.height = b.getHeight();
        }
    }

    /** The launcher draws over its wallpaper, so it never needs a screenshot. */
    static volatile boolean wallpaperMode;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static Handler worker;

    // SystemUI state (main thread only)
    /** One picture per window (control center, shade, island): they don't overwrite each other. */
    private static final Map<View, Tex> TEX = new WeakHashMap<>();
    private static final Map<View, Boolean> STALE = new WeakHashMap<>();
    private static boolean inFlight;
    private static WeakReference<View> flightRoot;
    private static final java.util.ArrayList<WeakReference<View>> PENDING = new java.util.ArrayList<>();
    private static int fails;
    private static boolean broken, reported;
    private static long brokenAt;
    /** Goes up whenever a window's picture is dropped: the worker's comparisons start afresh. */
    private static volatile int epoch;

    private static boolean wallListening;

    private static int reopens;

    /** Backdrop for host's window, or null (not ready yet / not available). Main thread. */
    static Tex get(View host) {
        if (wallpaperMode) return wallpaper(host);
        // Lock screen: what's behind is the lock wallpaper, already loaded. No screenshot, no wait.
        if (onKeyguard(host)) {
            Tex lock = slot(LOCK, host.getContext());
            if (lock != null) return lock;
        }
        if (off()) return null;
        View root = host.getRootView();
        if (root == null) return null;
        Tex t = TEX.get(root);
        if (STALE.remove(root) != null) {
            // The window was hidden and shown again: whatever we had may be another app.
            drop(root);
            request(root, false);
            return null;
        }
        if (isShade(root) && (lastPanel == null || lastPanel.get() != root)) lastPanel = new WeakReference<>(root);
        if (t == null) {
            request(root, false);   // very first time only; afterwards pictures come from panelOpening
            return null;
        }
        return t;
    }

    /** Is there a picture for host's window right now? Never asks for one. Main thread. */
    static boolean ready(View host) {
        if (wallpaperMode) return HOME.tex != null;
        if (onKeyguard(host) && LOCK.tex != null) return true;
        if (broken) return false;
        View root = host.getRootView();
        return root != null && TEX.get(root) != null && !STALE.containsKey(root);
    }

    /** Window visibility changed (see GlassLayer): a hidden window's picture is stale. */
    static void windowHidden(View root) {
        STALE.put(root, Boolean.TRUE);
        drop(root);                       // free it; the panel is gone
    }

    private static void drop(View root) {
        TEX.remove(root);
        epoch++;
    }

    /**
     * Taking pictures failed five times in a row and was switched off. It may have been a
     * passing state (the first seconds after boot, a locked-down screen), so a minute later one
     * more try is allowed; if that fails too, it is off for another minute.
     */
    private static boolean off() {
        // (Only where HyperOS's own glass alone let us in: nothing to ask for, ever.)
        if (captureMissing != null) return true;
        if (!broken) return false;
        if (SystemClock.uptimeMillis() - brokenAt < 60_000) return true;
        broken = false;
        // No picture ever came in this process: a whole round again, which is one run through
        // the ways of asking for one (see screenshot()).
        fails = reported ? 4 : 0;
        return false;
    }

    /**
     * Take a picture for root's window. again = wanted even when one for this window is already
     * being taken (a panel starts to open: that moment's picture is the right one).
     *
     * Without it, a draw that finds no picture yet doesn't queue a second one behind the picture
     * the panel's opening already asked for: that second one was taken a moment later, with the
     * panel already on screen, and replaced the good one.
     */
    private static void request(View root, boolean again) {
        request(root, again, null, false);
    }

    /**
     * A window that is about to be shown (it is not on screen yet): take its picture now, so its
     * glass is there within its first frames. Asked at the window's first draw instead, the
     * picture arrives about 100 ms into its opening animation and the glass pops in.
     */
    static void prepare(View root, String title) {
        if (wallpaperMode || root == null || !Conf.glassOn() || off()) return;
        if (onKeyguard(root)) return;          // the lock wallpaper is already there
        STALE.remove(root);
        drop(root);                            // whatever it showed last time is another screen
        stillRun = 0;
        request(root, true, title != null ? title : "", false);
    }

    /**
     * early = the window's title when it is not on screen yet (see prepare), else null.
     * live = one of live glass's repeated pictures (see "a still background" below).
     */
    private static void request(View root, boolean again, String early, boolean live) {
        if (inFlight) {
            if (!again && flightRoot != null && flightRoot.get() == root) return;
            for (WeakReference<View> r : PENDING) if (r.get() == root) return;
            PENDING.add(new WeakReference<>(root));
            return;
        }
        final SurfaceControl own = surfaceOf(root);
        // Without leaving ourselves out we'd capture the glass itself - unless we aren't there yet.
        if (own == null && early == null) return;
        inFlight = true;
        if (!live) {
            // A picture for a window that had none (it has just opened, or come back): whatever
            // was learnt about the last scene - "nothing moves" - is not about this one. Live
            // glass starts at full rate, and gets its few seconds to find the glass showing.
            stillRun = 0;
            liveWaits = 0;
        }
        final WeakReference<View> rootRef = new WeakReference<>(root);
        flightRoot = rootRef;
        String[] skip = skipNames(root);
        if (early != null && early.length() > 0) {
            skip = java.util.Arrays.copyOf(skip, skip.length + 1);
            skip[skip.length - 1] = early + "#";
        }
        final String[] names = skip;
        // Only troubleshooting writes a file (asking for the folder looks at the disk).
        final java.io.File cacheDir = Conf.debug || Conf.glassTest ? root.getContext().getCacheDir() : null;
        final int display = root.getDisplay() != null ? root.getDisplay().getDisplayId() : 0;
        final DisplayMetrics dm = root.getResources().getDisplayMetrics();
        final float frame = Conf.resolution;
        final float blurPx = blurDp() * dm.density * frame;
        final float frostPx = frostDp() * dm.density * frame;
        // Still background: every live picture is compared. Otherwise every fourth one is, to
        // notice when it goes still (comparing reads the picture back from the GPU).
        final boolean compare = live && !stillOff && (atRest() || liveSeq++ % 4 == 0);
        worker().post(() -> {
            long t0 = SystemClock.uptimeMillis();
            Bitmap tex = null, frosted = null;
            Throwable err = null;
            int still = Still.NOT_COMPARED;
            try {
                Bitmap shot = screenshot(display, own, frame, names);
                if (shot != null) {
                    still = Still.compare(shot, rootRef.get(), compare);
                    if (still == Still.SAME) {
                        // The picture the glass already shows: nothing to blur, nothing to redraw.
                        shot.recycle();
                    } else {
                        tex = LIVE_CLEAR.run(shot, blurPx);
                        frosted = LIVE_FROST.run(shot, frostPx);
                        // Troubleshooting only: it copies the picture back from the GPU and writes a
                        // PNG of what's on screen to disk.
                        long nowMs = SystemClock.uptimeMillis();
                        if (cacheDir != null && nowMs - lastDebug > 2000) {
                            lastDebug = nowMs;
                            saveDebug(shot, cacheDir);
                        }
                        // The blurred copy is what the glass uses: free the screenshot's buffer now
                        // instead of whenever the garbage collector gets to it (live glass takes
                        // many a second).
                        if (tex != shot && frosted != shot) shot.recycle();
                    }
                }
            } catch (Throwable t) {
                err = t;
                Still.forget();     // what the glass shows now is anyone's guess
            } finally {
                // Whatever happened, the main thread must hear of it: until it does, no other
                // picture is ever asked for.
                final Bitmap result = tex, resultFrost = frosted;
                final Throwable error = err;
                final int stillResult = still;
                final long ms = SystemClock.uptimeMillis() - t0;
                MAIN.post(X.guard("glass picture", () -> done(rootRef, result, resultFrost, frame, error, ms, stillResult)));
            }
        });
    }

    private static void done(WeakReference<View> rootRef, Bitmap tex, Bitmap frosted, float frame, Throwable err, long ms, int still) {
        inFlight = false;
        View root = rootRef.get();
        if (still == Still.SAME || still == Still.SAME_USED) stillRun++;
        else if (still == Still.DIFFERENT) stillRun = 0;
        if (still == Still.SAME) {
            stillSkipped++;
            if (root != null && !TEX.containsKey(root)) {
                // Its picture was dropped while this one was being compared with it: take a real one.
                epoch++;
                request(root, false);
                return;
            }
        } else if (tex == null) {
            if (err != null) Report.error("glass capture", err);
            if (++fails >= 5) {
                broken = true;
                brokenAt = SystemClock.uptimeMillis();
                Report.put("glass.capture", "off after 5 failures (see err.glass capture); tried again a minute later");
            }
        } else {
            fails = 0;
            if (root != null) {
                TEX.put(root, new Tex(tex, frosted, frame, root));
                GlassLayer.backdropChanged(root);
            }
            if (!reported) {
                reported = true;
                Report.put("glass.capture", "ok " + tex.getWidth() + "x" + tex.getHeight() + " in " + ms + " ms");
            }
        }
        View next = null;
        while (next == null && !PENDING.isEmpty()) next = PENDING.remove(0).get();
        if (next != null) {
            request(next, false);
            return;
        }
        if (root != null) scheduleLive(root);
    }

    // ---------------------------------------------------------------- live glass: a still background
    //
    // Most of the time nothing moves behind an open panel: a home screen, a page being read.
    // Live glass then took the very same picture again and again, as fast as it could, blurred
    // each one twice and had the whole panel redrawn for it. So live pictures are compared with
    // the one the glass is showing. While they come out the same, the new one is thrown away (no
    // blur, no redraw: the panel is at rest) and the next is taken after a pause instead of at
    // once: 100 ms at first, so a video's quiet moment costs next to nothing when it moves
    // again, growing to 250 ms while the screen really stays as it is. The first picture that
    // differs is used right away and the full rate is back.
    //
    // (Compared with what the glass shows, not with the picture before: something changing
    // slowly - a fade, a slow pan - is the same as a moment ago every time, and would never be
    // let through while it drifted further and further from what the glass still showed.)
    //
    // Comparing means reading the small picture back from the GPU, a few milliseconds. While
    // things move, only every fourth picture pays that; if this phone turns out to be slow at
    // it, or can't do it, comparing switches itself off and live glass works as it always did.
    private static final int STILL_AFTER = 2;
    private static final long STILL_MS = 100, STILL_MAX_MS = 250;
    /** Main thread: comparisons in a row that came out the same; STILL_AFTER of them = at rest. */
    private static int stillRun;
    private static int liveSeq, stillSkipped;
    private static long stillSaidAt;
    private static volatile boolean stillOff;

    /** Main thread: the last live pictures were all the same (and comparing works here). */
    private static boolean atRest() {
        return !stillOff && stillRun >= STILL_AFTER;
    }

    /** Worker thread only. */
    private static final class Still {
        static final int NOT_COMPARED = -1, DIFFERENT = 0, SAME_USED = 1, SAME = 2;
        /** Comparing is for small pictures (the default size on a 1220x2712 screen is 300,000 pixels). */
        private static final int MAX_PIXELS = 600_000;

        /** prev = the last compared picture that went to the glass; cur = the one being looked at. */
        private static int[] prev, cur;
        private static WeakReference<View> window;
        private static int seenEpoch = -1;
        /** The picture prev was read from is the one the glass shows now (none was shown after it uncompared). */
        private static boolean current;
        private static long costMs;
        private static int costN;

        /** A picture may have reached the glass that was never compared: nothing can be skipped next. */
        static void forget() {
            current = false;
        }

        /**
         * SAME: shot equals the picture the glass shows, and can be thrown away. SAME_USED: it
         * equals the last picture compared, but others have been shown since, so it is used.
         */
        static int compare(Bitmap shot, View root, boolean wanted) {
            if (!wanted || stillOff || root == null) {
                current = false;        // a picture goes to the glass that prev knows nothing of
                return NOT_COMPARED;
            }
            try {
                int w = shot.getWidth(), h = shot.getHeight(), n = w * h;
                if (n > MAX_PIXELS) {
                    current = false;
                    return NOT_COMPARED;
                }
                long t0 = SystemClock.uptimeMillis();
                Bitmap soft = shot.copy(Bitmap.Config.ARGB_8888, false);
                if (soft == null || soft.getByteCount() != n * 4) {
                    throw new IllegalStateException("the picture can't be read back");
                }
                if (cur == null || cur.length != n) cur = new int[n];
                soft.copyPixelsToBuffer(java.nio.IntBuffer.wrap(cur));      // as stored: no conversion
                soft.recycle();
                boolean known = window != null && window.get() == root && seenEpoch == epoch
                        && prev != null && prev.length == n;
                boolean same = known && alike(prev, cur);
                int result = !same ? DIFFERENT : current ? SAME : SAME_USED;
                if (result != SAME) {
                    // This picture goes to the glass: it is what the next ones are held against.
                    // (A picture that is thrown away leaves that as it is.)
                    int[] old = prev;
                    prev = cur;
                    cur = old;          // the next one is read into the older buffer
                }
                if (window == null || window.get() != root) window = new WeakReference<>(root);
                seenEpoch = epoch;
                current = true;
                costMs += SystemClock.uptimeMillis() - t0;
                if (++costN == 8 && costMs > 8 * 15) {
                    stillOff = true;
                    prev = cur = null;
                    Report.put("glass.live_still", "off: comparing two pictures takes " + costMs / 8 + " ms on this phone");
                }
                return result;
            } catch (Throwable t) {
                stillOff = true;
                prev = cur = null;
                current = false;
                Report.error("glass still background", t);
                return NOT_COMPARED;
            }
        }

        /**
         * Equal, give or take the level or two a pixel can flicker by with nothing moving.
         * (A pixel is four bytes, one a channel: compared one by one, whatever their order.)
         */
        private static boolean alike(int[] a, int[] b) {
            if (java.util.Arrays.equals(a, b)) return true;
            for (int i = 0; i < a.length; i++) {
                int x = a[i], y = b[i];
                if (x == y) continue;
                if (Math.abs((x >>> 24) - (y >>> 24)) > 3 || Math.abs((x >>> 16 & 255) - (y >>> 16 & 255)) > 3
                        || Math.abs((x >>> 8 & 255) - (y >>> 8 & 255)) > 3 || Math.abs((x & 255) - (y & 255)) > 3) return false;
            }
            return true;
        }
    }

    // ---------------------------------------------------------------- live glass
    //
    // Optional (Live glass setting): while a panel is fully open, keep retaking the picture so
    // video and apps behind it keep moving in the glass. Only while it's open (HyperOS's own
    // signals below) and the screen is on, at the rate set in the app, and slower while nothing
    // moves behind the panel (see "a still background" above). If HyperOS puts the panel
    // itself in these pictures, tiles show copies of themselves: the saved debug picture
    // (taken now and then while live) shows whether it does.
    static volatile float ccRatio;           // control center's blur ratio, 1 = fully open
    static volatile boolean shadeOpen;       // notification shade pulled down
    private static long lastDebug;

    private static int liveCount;
    private static long liveSince;

    /** How often in a row the loop found a popup's glass not showing (yet), and whether it runs. */
    private static int liveWaits;
    private static boolean liveRunning;

    /**
     * Decides what live glass does next for root's window: take the next picture after the
     * right pause, look again shortly, or stop. Called when a picture has arrived, when HyperOS
     * says a panel is open, and when a finger lands on a glass window.
     */
    private static void scheduleLive(final View root) {
        if (!Conf.glassLive || !Conf.glassOn() || small(root)) {
            liveStopped();
            return;
        }
        if (LIVE_NEXT.containsKey(root)) return;        // this window's next step is already on its way
        if (!liveOpen(root)) {
            // The shade and control center are announced by HyperOS (liveKick). A popup like the
            // volume panel is not: this is asked the moment its first picture arrives, which is
            // before its glass has been drawn with it, and again whenever the popup is fading
            // out - and may come straight back with another press of the key. Stopping here
            // left the popup's glass frozen on one picture for as long as it stayed on screen.
            // So while its window is showing, look again shortly; for three seconds at most.
            if (isShade(root) || !showing(root) || !screenOn(root)) {
                liveStopped();
                return;
            }
            if (liveWaits >= 40) {
                // Worth a line whatever the settings: its glass stays on one picture from here.
                if (liveWaits++ == 40) Report.event("live glass: gave up waiting for the glass to show in " + title(root));
                liveStopped();
                return;
            }
            if (liveWaits++ == 0 && Conf.debug) Report.event("live glass: waiting for the glass to show in " + title(root));
            LIVE_NEXT.put(root, Boolean.TRUE);
            final WeakReference<View> waiting = new WeakReference<>(root);
            MAIN.postDelayed(X.guard("glass live wait", () -> {
                View r = waiting.get();
                if (r == null) return;
                LIVE_NEXT.remove(r);
                scheduleLive(r);
            }), 75);
            return;
        }
        liveWaits = 0;
        if (!liveRunning) {
            liveRunning = true;
            if (Conf.debug) Report.event("live glass: running in " + title(root));
        }
        // Rate from the setting; 60 = "as fast as possible": the next picture right after this one.
        // The display's current refresh rate: HyperOS changes it (LTPO: 1-144 Hz) and the
        // Display object always holds the current one, so reading it each time follows it.
        float hz = 60f;
        try {
            if (root.getDisplay() != null) hz = root.getDisplay().getRefreshRate();
        } catch (Throwable ignored) {
        }
        int fps = Conf.liveMatch ? Math.max(1, Math.round(hz)) : Math.min(Conf.liveFps, Math.max(1, Math.round(maxHz(root))));
        long interval = 1000L / Math.max(1, fps);
        boolean still = atRest();
        // Nothing moves behind: no hurry, and less of one the longer it stays that way.
        if (still) interval = Math.max(interval, Math.min(STILL_MAX_MS, STILL_MS + (stillRun - STILL_AFTER) * 10L));
        long now = SystemClock.uptimeMillis();
        if (liveSince == 0) {
            liveSince = now;
            liveCount = 0;
        }
        if (++liveCount % 50 == 0 && Conf.debug) {
            float got = liveCount * 1000f / Math.max(1, now - liveSince);
            Report.put("glass.live_rate", String.format(java.util.Locale.ROOT,
                    "%.1f pictures/s (asked %d%s; display now %.0f Hz, max %.0f Hz%s)", got, fps,
                    Conf.liveMatch ? ", matching display" : "", hz, maxHz(root), still ? "; background still" : ""));
        }
        if (still && now - stillSaidAt > 10_000 && Report.on()) {
            stillSaidAt = now;
            Report.put("glass.live_still", "works: with nothing moving behind the panel, a picture every " + STILL_MS
                    + " to " + STILL_MAX_MS + " ms until something does (" + stillSkipped + " identical pictures skipped so far)");
        }
        LIVE_NEXT.put(root, Boolean.TRUE);
        final WeakReference<View> ref = new WeakReference<>(root);
        MAIN.postDelayed(X.guard("glass live", () -> {
            View r = ref.get();
            if (r != null) LIVE_NEXT.remove(r);
            if (r == null || !Conf.glassLive || !screenOn(r) || onKeyguard(r)) {    // (the lock screen uses the wallpaper)
                liveStopped();
                return;
            }
            if (!liveOpen(r)) {
                scheduleLive(r);        // looks again shortly, or stops
                return;
            }
            request(r, false, null, true);
        }), interval);
    }

    private static void liveStopped() {
        liveSince = 0;
        if (!liveRunning) return;
        liveRunning = false;
        if (Conf.debug) Report.event("live glass: stopped");
    }

    /** root's window is on screen, whatever its glass is doing. */
    private static boolean showing(View root) {
        return root.isAttachedToWindow() && root.getWindowVisibility() == View.VISIBLE && root.isShown();
    }

    private static volatile long touchUntil;
    /** Windows whose next live step (a picture, or another look) is already posted. Main thread. */
    private static final Map<View, Boolean> LIVE_NEXT = new WeakHashMap<>();

    /** A finger on a glass window: keep live going until a moment after it lifts. Main thread. */
    static void touched(View root) {
        touchUntil = SystemClock.uptimeMillis() + 900;
        if (Conf.glassLive && !inFlight && !LIVE_NEXT.containsKey(root) && TEX.containsKey(root)) {
            liveWaits = 0;          // a finger: worth looking for its glass afresh
            scheduleLive(root);
        }
    }

    /** A panel became open: if live, start the refresh loop (it then keeps itself going). */
    static void liveKick() {
        View root = lastPanel != null ? lastPanel.get() : null;
        if (root == null || inFlight) return;
        final WeakReference<View> ref = new WeakReference<>(root);
        MAIN.postDelayed(X.guard("glass live start", () -> {
            View r = ref.get();
            if (r != null) scheduleLive(r);
        }), 300);
    }

    private static float maxHz;

    /** The panel's highest refresh rate (from its display modes). */
    static float maxHz(View root) {
        if (maxHz > 0f) return maxHz;
        float m = 60f;
        try {
            for (android.view.Display.Mode mode : root.getDisplay().getSupportedModes()) m = Math.max(m, mode.getRefreshRate());
        } catch (Throwable ignored) {
        }
        maxHz = m;
        return m;
    }

    private static boolean screenOn(View root) {
        try {
            PowerManager pm = root.getContext().getSystemService(PowerManager.class);
            return pm == null || pm.isInteractive();
        } catch (Throwable t) {
            return true;
        }
    }

    private static WeakReference<View> lastPanel;

    /** The shade / control center window's root view, once glass has been drawn in it; else null. */
    static View panelRoot() {
        return lastPanel != null ? lastPanel.get() : null;
    }

    /**
     * HyperOS says a panel is starting to open (control center's blur ratio leaves 0, or the
     * notification shade starts to be pulled). The panel is still invisible: the one moment a
     * screenshot of the display shows only what's behind it. root = null: the last panel window.
     */
    static void panelOpening(View root) {
        if (wallpaperMode || off()) return;
        if (root == null) root = lastPanel != null ? lastPanel.get() : null;
        if (root == null) return;
        lastPanel = new WeakReference<>(root);
        stillRun = 0;               // a new scene behind the panel: live glass starts at full rate
        reopens++;
        if (reopens == 1 || reopens == 20 || reopens == 100) Report.put("glass.reopen", String.valueOf(reopens));
        request(root, true);
    }

    /**
     * Troubleshooting: keep the last picture the glass uses as a PNG in SystemUI's cache, so it
     * can be pulled with root and looked at. Small (about 370x810), written once per opening.
     */
    private static void saveDebug(Bitmap shot, java.io.File dir) {
        try {
            Bitmap soft = shot.copy(Bitmap.Config.ARGB_8888, false);
            java.io.File f = new java.io.File(dir, "hyperlumen-backdrop.png");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
                soft.compress(Bitmap.CompressFormat.PNG, 100, out);
            }
            f.setReadable(true, false);
            String when = new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT).format(new java.util.Date());
            Report.put("glass.debug_picture", f.getAbsolutePath() + " (" + when + ")");
        } catch (Throwable t) {
            Report.error("debug picture", t);
        }
    }

    /**
     * Blur of the picture behind the glass. Clarity 100 = 2 dp (almost clear), 0 = 22 dp (as
     * frosted as HyperOS). Liquid glass is mostly clear: with heavy blur, a colourful icon becomes
     * a big blob that stays in a tile for a long stretch of scrolling and seems to travel with it.
     */
    private static float blurDp() {
        return 2f + 20f * (1f - Conf.clarity);
    }

    /**
     * Blur of the second picture, for glass with text on it (notifications, control center's
     * cards): iOS's "regular" glass next to its "clear" one. Frost 0 = 6 dp, 100 = 32 dp; never
     * less than the clear picture's own blur.
     */
    private static float frostDp() {
        return Math.max(blurDp(), 6f + 26f * Conf.frost);
    }

    /** A small window like the island (not a panel covering a good part of the screen). */
    private static boolean small(View root) {
        // The island: always on screen, never refreshed live (it would capture all day).
        String t = title(root);
        if (t != null) return t.toLowerCase(java.util.Locale.ROOT).contains("island");
        return root.getHeight() < root.getResources().getDisplayMetrics().heightPixels * 0.12f;
    }

    static String title(View root) {
        try {
            android.view.ViewGroup.LayoutParams lp = root.getLayoutParams();
            if (lp instanceof android.view.WindowManager.LayoutParams) {
                CharSequence t = ((android.view.WindowManager.LayoutParams) lp).getTitle();
                if (t != null && t.length() > 0) return t.toString();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** Control center and the notification shade share this window; HyperOS says when it opens. */
    private static boolean isShade(View root) {
        String t = title(root);
        return t != null && t.startsWith("NotificationShade");
    }

    /**
     * Live may run for root now: the shade window while control center or the shade is fully
     * open; any other glass window (volume / brightness popup) while some glass in it shows.
     */
    private static boolean liveOpen(View root) {
        // Or a finger is on it: dragging brightness fades the panel out except the slider.
        if (isShade(root)) return ccRatio > 0.98f || shadeOpen || SystemClock.uptimeMillis() < touchUntil;
        return showing(root) && GlassLayer.anyVisibleIn(root);
    }

    // ------------------------------------------------------------------ launcher: wallpaper

    /** A wallpaper as a backdrop: the launcher's home wallpaper, or the lock screen's. */
    private static final class Slot {
        final int which;
        final String name;
        Tex tex;
        boolean loading;
        int fails;
        long retryAt;       // after a failure: not before this time (uptime ms)

        Slot(int which, String name) {
            this.which = which;
            this.name = name;
        }
    }

    private static final Slot HOME = new Slot(WallpaperManager.FLAG_SYSTEM, "glass.wallpaper");
    private static final Slot LOCK = new Slot(WallpaperManager.FLAG_LOCK, "glass.lock_wallpaper");
    private static boolean keyguard;
    private static long keyguardChecked;

    private static Tex wallpaper(View host) {
        return slot(HOME, host.getContext());
    }

    private static Context appCtx;
    private static boolean attached;
    private static float bakedClarity = -1f, bakedResolution = -1f, bakedFrost = -1f;

    /**
     * Once per process, with the application context. lock: also load the lock screen wallpaper
     * ahead of time (SystemUI), so lock screen glass is there from the first frame instead of
     * waiting for a screenshot.
     */
    static void attach(Context ctx, boolean lock) {
        if (ctx == null) return;
        if (appCtx == null) appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        if (!attached) {
            attached = true;
            bakedClarity = Conf.clarity;
            bakedResolution = Conf.resolution;
            bakedFrost = Conf.frost;
            // The blur and the size are baked into the pictures: drop them when those
            // settings change. (Any other setting used to drop them too, and the launcher never
            // did, so its glass kept the old blur until it restarted.)
            Conf.onChange(() -> {
                if (bakedClarity == Conf.clarity && bakedResolution == Conf.resolution && bakedFrost == Conf.frost) return;
                bakedClarity = Conf.clarity;
                bakedResolution = Conf.resolution;
                bakedFrost = Conf.frost;
                dropWallpapers();
                TEX.clear();
                epoch++;
                GlassLayer.backdropChanged(null);
            });
            // Started before the first unlock after boot, the wallpaper can't be read yet (it is
            // encrypted until then): load it again once the phone is unlocked.
            try {
                appCtx.registerReceiver(new android.content.BroadcastReceiver() {
                    @Override
                    public void onReceive(Context c, android.content.Intent i) {
                        try {
                            dropWallpapers();
                            GlassLayer.backdropChanged(null);
                        } catch (Throwable t) {
                            Report.error("unlock listener", t);
                        }
                    }
                }, new android.content.IntentFilter(android.content.Intent.ACTION_USER_UNLOCKED),
                        Context.RECEIVER_NOT_EXPORTED);
            } catch (Throwable t) {
                Report.error("unlock listener", t);
            }
        }
        if (lock) slot(LOCK, appCtx);
    }

    /** Forget both wallpaper pictures (and any earlier failure); the next draw loads them again. */
    private static void dropWallpapers() {
        HOME.tex = null;
        LOCK.tex = null;
        HOME.fails = LOCK.fails = 0;
        HOME.retryAt = LOCK.retryAt = 0;
    }

    /** On the lock screen? Asked at most 4 times a second (it's a call into the system). */
    static boolean onKeyguard(View host) {
        long now = SystemClock.uptimeMillis();
        if (now - keyguardChecked > 250) {
            keyguardChecked = now;
            try {
                android.app.KeyguardManager km = host.getContext().getSystemService(android.app.KeyguardManager.class);
                keyguard = km != null && km.isKeyguardLocked();
            } catch (Throwable t) {
                keyguard = false;
            }
        }
        return keyguard;
    }

    private static Tex slot(final Slot slot, Context any) {
        if (slot.tex != null) return slot.tex;
        if (slot.loading || SystemClock.uptimeMillis() < slot.retryAt) return null;
        // Control center's plugin context has no application context on HyperOS: that made this
        // throw, and the wallpaper was never loaded again after it changed.
        Context app = any != null ? any.getApplicationContext() : null;
        if (app == null) app = appCtx != null ? appCtx : any;
        if (app == null) return null;
        final Context ctx = app;
        slot.loading = true;
        if (!wallListening) {
            wallListening = true;
            try {
                WallpaperManager.getInstance(ctx).addOnColorsChangedListener((colors, which) -> {
                    try {
                        dropWallpapers();         // reloaded on the next draw
                        GlassLayer.backdropChanged(null);
                    } catch (Throwable t) {
                        Report.error("wallpaper listener", t);
                    }
                }, MAIN);
            } catch (Throwable t) {
                Report.error("wallpaper listener", t);
            }
        }
        final DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        final float frame = Conf.resolution;
        final float blurPx = blurDp() * dm.density * frame;
        final float frostPx = frostDp() * dm.density * frame;
        worker().post(() -> {
            Bitmap tex = null, frosted = null;
            Throwable err = null;
            try {
                WallpaperManager wm = WallpaperManager.getInstance(ctx);
                Drawable d = null;
                try {
                    d = wm.getDrawable(slot.which);
                } catch (Throwable ignored) {
                }
                // No separate lock wallpaper: the lock screen shows the home one.
                if (d == null) d = wm.getDrawable();
                if (d != null) {
                    // Same size as a screenshot would be, wallpaper centre-cropped to the screen.
                    int sw = dm.widthPixels, sh = dm.heightPixels;
                    int w = Math.max(8, Math.round(sw * frame)), h = Math.max(8, Math.round(sh * frame));
                    Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                    Canvas c = new Canvas(b);
                    int iw = Math.max(1, d.getIntrinsicWidth()), ih = Math.max(1, d.getIntrinsicHeight());
                    float sc = Math.max(w / (float) iw, h / (float) ih);
                    int dw = Math.round(iw * sc), dh = Math.round(ih * sc);
                    d.setBounds((w - dw) / 2, (h - dh) / 2, (w - dw) / 2 + dw, (h - dh) / 2 + dh);
                    d.draw(c);
                    tex = blur(b, blurPx);
                    frosted = blur(b, frostPx);
                    // WallpaperManager keeps the full-size wallpaper bitmap in this process
                    // after getDrawable; we only need our small copy.
                    try {
                        wm.forgetLoadedWallpaper();
                    } catch (Throwable ignored) {
                    }
                }
            } catch (Throwable t) {
                err = t;
            }
            final Bitmap result = tex, resultFrost = frosted;
            final Throwable error = err;
            MAIN.post(X.guard(slot.name, () -> {
                slot.loading = false;
                if (result == null) {
                    if (error != null) Report.error(slot.name, error);
                    // No permission, no wallpaper, or too early after boot. Rim only for now;
                    // tried again later, less and less often (15 s, 30 s ... up to 10 min).
                    slot.fails = Math.min(slot.fails + 1, 6);
                    slot.retryAt = SystemClock.uptimeMillis() + Math.min(600_000L, 7_500L << slot.fails);
                    Report.put(slot.name, "unavailable");
                    return;
                }
                slot.fails = 0;
                slot.tex = new Tex(result, resultFrost, frame, null);
                Report.put(slot.name, "ok " + result.getWidth() + "x" + result.getHeight());
                GlassLayer.backdropChanged(null);
            }));
        });
        return null;
    }

    // ------------------------------------------------------------------ GPU work

    private static synchronized Handler worker() {
        if (worker == null) {
            HandlerThread t = new HandlerThread("HyperLumen-glass");
            t.start();
            worker = new Handler(t.getLooper());
        }
        return worker;
    }

    // A GPU blur pipeline kept for the screenshots (live glass can ask many times a second;
    // building one each time was most of the cost). Its output buffers are reused, so each
    // picture's buffer stays held until two newer ones exist: the glass may still be showing it.
    // One pipeline per picture (clear, frosted). Worker thread only.
    private static final class Pipe {
        private final String name;
        private ImageReader reader;
        private HardwareRenderer renderer;
        private RenderNode node;
        private final java.util.ArrayDeque<Image> held = new java.util.ArrayDeque<>();

        Pipe(String name) {
            this.name = name;
        }

        Bitmap run(Bitmap src, float radius) {
            // A light blur on a small picture: the downscale already softens it. Skip the GPU pass.
            if (radius < 1.2f) return src;
            try {
                int w = src.getWidth(), h = src.getHeight();
                if (reader == null || reader.getWidth() != w || reader.getHeight() != h) {
                    release();
                    reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 4,
                            HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE | HardwareBuffer.USAGE_GPU_COLOR_OUTPUT);
                    node = new RenderNode(name);
                    node.setPosition(0, 0, w, h);
                    renderer = new HardwareRenderer();
                    renderer.setSurface(reader.getSurface());
                    renderer.setContentRoot(node);
                }
                node.setRenderEffect(RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP));
                RecordingCanvas rc = node.beginRecording();
                rc.drawBitmap(src, 0f, 0f, null);
                node.endRecording();
                renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw();
                node.discardDisplayList();          // it held the source picture until the next one
                Image img = reader.acquireNextImage();
                if (img == null) return src;
                HardwareBuffer hb = img.getHardwareBuffer();
                Bitmap out = hb != null ? Bitmap.wrapHardwareBuffer(hb, ColorSpace.get(ColorSpace.Named.SRGB)) : null;
                if (hb != null) hb.close();
                held.addLast(img);
                while (held.size() > 3) held.removeFirst().close();
                return out != null ? out : src;
            } catch (Throwable t) {
                Report.error("glass blur", t);
                release();
                return src;
            }
        }

        private void release() {
            while (!held.isEmpty()) {
                try {
                    held.removeFirst().close();
                } catch (Throwable ignored) {
                }
            }
            if (renderer != null) renderer.destroy();
            if (node != null) node.discardDisplayList();
            if (reader != null) reader.close();
            renderer = null;
            node = null;
            reader = null;
        }
    }

    private static final Pipe LIVE_CLEAR = new Pipe("HyperLumen-live-blur");
    private static final Pipe LIVE_FROST = new Pipe("HyperLumen-live-frost");

    /**
     * Blur on the GPU: draw the picture into a RenderNode with a blur RenderEffect and render it
     * into an ImageReader. The result is a hardware bitmap (it never comes back to the CPU).
     * If this fails on some ROM, the unblurred small picture is used; it is already soft.
     */
    private static Bitmap blur(Bitmap src, float radius) {
        if (radius < 0.5f) return src;
        ImageReader reader = null;
        HardwareRenderer renderer = null;
        RenderNode node = null;
        try {
            int w = src.getWidth(), h = src.getHeight();
            reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 1,
                    HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE | HardwareBuffer.USAGE_GPU_COLOR_OUTPUT);
            node = new RenderNode("HyperLumen-blur");
            node.setPosition(0, 0, w, h);
            node.setRenderEffect(RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP));
            RecordingCanvas rc = node.beginRecording();
            rc.drawBitmap(src, 0f, 0f, null);
            node.endRecording();
            renderer = new HardwareRenderer();
            renderer.setSurface(reader.getSurface());
            renderer.setContentRoot(node);
            renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw();
            Image img = reader.acquireNextImage();
            if (img == null) return src;
            HardwareBuffer hb = img.getHardwareBuffer();
            Bitmap out = hb != null ? Bitmap.wrapHardwareBuffer(hb, ColorSpace.get(ColorSpace.Named.SRGB)) : null;
            if (hb != null) hb.close();
            img.close();
            return out != null ? out : src;
        } catch (Throwable t) {
            Report.error("glass blur", t);
            return src;
        } finally {
            if (renderer != null) renderer.destroy();
            if (node != null) node.discardDisplayList();
            if (reader != null) reader.close();
        }
    }

    private static Method mViewRoot, mSurfaceControl;

    /** The surface of root's window, so the screenshot can leave it out. */
    static SurfaceControl surfaceOf(View root) {
        try {
            if (mViewRoot == null) mViewRoot = View.class.getMethod("getViewRootImpl");
            Object vri = mViewRoot.invoke(root);
            if (vri == null) {
                ViewParent p = root.getParent();
                vri = p;
            }
            if (vri == null) return null;
            if (mSurfaceControl == null || !mSurfaceControl.getDeclaringClass().isInstance(vri)) {
                mSurfaceControl = vri.getClass().getMethod("getSurfaceControl");
            }
            return (SurfaceControl) mSurfaceControl.invoke(vri);
        } catch (Throwable t) {
            Report.error("glass surface", t);
            return null;
        }
    }

    // Xiaomi's own layers that must never appear behind the glass (shade, bars, island). The
    // same list HyperLight and HyperSpring use; ignored on ROMs without this Xiaomi extra.
    private static final String[] SKIP_LAYERS = {"NotificationShade#", "StatusBar#", "StatusBar1#",
            "NavigationBar0#", "DynamicIslandWindow#", "VolumePanelDialogController#", "ShellDropTarget#",
            "MiuiShellDropTarget#", "NotificationModalWindowManager#", "SecondaryHomeHandle0#"};

    private static Method capture;

    /**
     * Layers to leave out by name: Xiaomi's shade/bar layers, plus our own window's layer (named
     * after the window title). Excluding our surface object alone didn't keep the control center
     * out of the picture on HyperOS 3.
     */
    private static String[] skipNames(View root) {
        String title = null;
        try {
            android.view.ViewGroup.LayoutParams lp = root.getLayoutParams();
            if (lp instanceof android.view.WindowManager.LayoutParams) {
                CharSequence t = ((android.view.WindowManager.LayoutParams) lp).getTitle();
                if (t != null && t.length() > 0) title = t.toString();
            }
        } catch (Throwable ignored) {
        }
        if (title == null) return SKIP_LAYERS;
        if (!titled) {
            titled = true;
            Report.put("glass.own_window", title);
        }
        String[] out = java.util.Arrays.copyOf(SKIP_LAYERS, SKIP_LAYERS.length + 1);
        out[SKIP_LAYERS.length] = title + "#";
        return out;
    }

    private static boolean titled;

    // ---------------------------------------------------------------- the screenshot call
    //
    // IWindowManager.captureDisplay: what System UI itself takes screenshots with, since Android
    // 14. Everything needed to use it is looked up once, by name: the class its arguments are
    // built with moved in Android 17 (ScreenCapture became ScreenCaptureInternal), and the call's
    // own parameters say which one this ROM has. Nothing here names an Android or HyperOS
    // version: a framework that has the call and its options can give us the picture, and one
    // that hasn't can't (see Ability, which asks captureProblem() before anything is installed).
    private static Object wms;
    private static java.lang.reflect.Constructor<?> builderNew;
    private static Method bFrameScale, bExclude, bNames, bMode, bBuild, newListener, getBuffer, asBitmap, getHardwareBuffer;
    private static volatile String captureMissing;

    /**
     * Null when this ROM's framework has the screenshot call and all we need of it, else what
     * is missing, in words. It only looks names up (no call into the system, no permission
     * needed), so it gives the same answer in System UI and in the launcher, at any time.
     */
    static synchronized String captureProblem() {
        if (bBuild != null) return null;
        if (captureMissing == null) {
            try {
                resolveCapture();
                return null;
            } catch (Throwable t) {
                captureMissing = t instanceof NoCapture ? t.getMessage()
                        : "its framework's screenshot call can't be used (" + t + ")";
            }
        }
        return captureMissing;
    }

    private static final class NoCapture extends Exception {
        NoCapture(String what) {
            super(what);
        }
    }

    private static void resolveCapture() throws Exception {
        // captureDisplay(display id, arguments, listener). The arguments' class has moved
        // between Android versions; the call itself says which one this ROM has.
        Method cap = null;
        Class<?> argsClass = null, builderClass = null;
        for (Method m : Class.forName("android.view.IWindowManager").getMethods()) {
            if (!m.getName().equals("captureDisplay")) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p.length != 3 || p[0] != int.class) continue;
            try {
                builderClass = Class.forName(p[1].getName() + "$Builder");
            } catch (ClassNotFoundException e) {
                continue;       // some other captureDisplay, not the one built from options
            }
            cap = m;
            argsClass = p[1];
            break;
        }
        Class<?> outer = argsClass != null ? argsClass.getDeclaringClass() : null;
        if (cap == null || outer == null) {
            throw new NoCapture("its framework has no call for the picture behind a panel (IWindowManager.captureDisplay, which Android 14 brought)");
        }
        java.util.TreeSet<String> opts = new java.util.TreeSet<>();
        for (Method m : builderClass.getMethods()) {
            if (m.getDeclaringClass() != Object.class) opts.add(m.getName() + "(" + m.getParameterTypes().length + ")");
        }
        // Which screenshot options this ROM has: what to look at first when the picture comes
        // out wrong on a ROM this wasn't made on. (The launcher never takes one.)
        if (!wallpaperMode) {
            Report.put("glass.capture_args", argsClass.getName());
            Report.put("glass.capture_options", opts.toString());
        }
        builderNew = builderClass.getDeclaredConstructor();
        bFrameScale = builderClass.getMethod("setFrameScale", float.class);
        bExclude = builderClass.getMethod("setExcludeLayers", SurfaceControl[].class);
        try {
            bNames = builderClass.getMethod("setExcludeOrIncludeLayerNames", String[].class);
        } catch (NoSuchMethodException ignored) {
        }
        try {
            bMode = builderClass.getMethod("setCaptureMode", int.class);
        } catch (NoSuchMethodException ignored) {
        }
        newListener = outer.getMethod("createSyncCaptureListener");
        // Xiaomi's two extras go together: layers left out by name, in capture mode 1. Android 17
        // has a setCaptureMode of its own, where 1 means "the fast path or nothing": there the
        // names go in without a mode.
        best = bNames != null && bMode != null && !frameworkCaptureMode() ? NAMES_MODE : bNames != null ? NAMES : PLAIN;
        recipe = best;
        capture = cap;
        bBuild = builderClass.getMethod("build");     // last: marks everything above as resolved
    }

    /** Android's own capture modes (17 and later): then a mode of 1 is not Xiaomi's any more. */
    private static boolean frameworkCaptureMode() {
        try {
            Class.forName("android.window.ScreenCapture$ScreenCaptureParams").getField("CAPTURE_MODE_REQUIRE_OPTIMIZED");
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // What a screenshot is asked with besides its size and our own window left out. The fullest
    // recipe this ROM seems to have comes first. While it has never produced a picture, failing
    // moves on to the next simpler one (the first gets three tries, the others one), and from
    // the last back to the first: an option that means something else on this ROM must not
    // cost it its glass, and a bad moment must not cost a ROM its best recipe. Five failures
    // in a row is also when taking pictures pauses for a minute (see off()): one such round
    // is enough to run through every recipe. A recipe that has worked once is kept for good:
    // a failure after that is the moment's, not the recipe's.
    private static final int NAMES_MODE = 0, NAMES = 1, PLAIN = 2;
    private static final String[] RECIPES = {"layers left out by name, capture mode 1", "layers left out by name", "plain"};
    private static int best = PLAIN, recipe = PLAIN, recipeFails;      // worker thread, once resolved
    private static boolean recipeWorked;

    /** Worker thread. Null or an exception = no picture this time. */
    private static Bitmap screenshot(int display, SurfaceControl exclude, float frameScale, String[] names) throws Exception {
        String missing = captureProblem();
        if (missing != null) throw new NoCapture(missing);
        Bitmap b = null;
        Exception failed = null;
        try {
            b = take(display, exclude, frameScale, names, recipe);
        } catch (java.lang.reflect.InvocationTargetException e) {
            failed = e.getCause() instanceof Exception ? (Exception) e.getCause() : e;
        } catch (Exception e) {
            failed = e;
        }
        if (b != null) {
            if (!recipeWorked) {
                recipeWorked = true;
                Report.put("glass.capture_recipe", RECIPES[recipe]);
            }
            return b;
        }
        if (!recipeWorked && ++recipeFails >= (recipe == best ? 3 : 1)) {
            recipeFails = 0;
            int was = recipe;
            recipe = was == NAMES_MODE ? NAMES : was == NAMES ? PLAIN : best;
            if (recipe != was) {
                Report.event("glass picture: none with \"" + RECIPES[was] + "\" (" + (failed != null ? failed : "empty")
                        + "), next try with \"" + RECIPES[recipe] + "\"");
            }
        }
        if (failed != null) throw failed;
        return null;
    }

    private static Bitmap take(int display, SurfaceControl exclude, float frameScale, String[] names, int how) throws Exception {
        if (wms == null) {
            wms = Class.forName("android.view.WindowManagerGlobal").getMethod("getWindowManagerService").invoke(null);
            if (wms == null) return null;
        }
        Object builder = builderNew.newInstance();
        bFrameScale.invoke(builder, frameScale);
        bExclude.invoke(builder, (Object) (exclude != null ? new SurfaceControl[]{exclude} : new SurfaceControl[0]));
        if (how <= NAMES) bNames.invoke(builder, (Object) names);
        if (how == NAMES_MODE) bMode.invoke(builder, 1);
        Object args = bBuild.invoke(builder);
        Object listener = newListener.invoke(null);
        capture.invoke(wms, display, args, listener);
        if (getBuffer == null) getBuffer = listener.getClass().getMethod("getBuffer");
        Object buffer = getBuffer.invoke(listener);
        if (buffer == null) return null;
        if (asBitmap == null) {
            asBitmap = buffer.getClass().getMethod("asBitmap");
            try {
                getHardwareBuffer = buffer.getClass().getMethod("getHardwareBuffer");
            } catch (NoSuchMethodException ignored) {
            }
        }
        Bitmap b = (Bitmap) asBitmap.invoke(buffer);
        // The bitmap keeps its own hold on the picture; close the screenshot's handle now rather
        // than leaving it for the garbage collector.
        if (b != null && getHardwareBuffer != null) {
            try {
                Object hb = getHardwareBuffer.invoke(buffer);
                if (hb instanceof HardwareBuffer) ((HardwareBuffer) hb).close();
            } catch (Throwable ignored) {
            }
        }
        return b;
    }

    private Backdrop() {
    }
}
