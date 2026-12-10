package io.github.najip.hyperlumen.hook;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import io.github.najip.hyperlumen.Prefs;

/**
 * Diagnostics: what each hooked process found (classes, native APIs, errors).
 *
 * Everything goes to the LSPosed log with the "HyperLumen" tag, and, once the process has a
 * context, to the settings app's Diagnostics screen. That screen is what to copy into an issue.
 *
 * What it costs the app we run in is kept as close to nothing as it can be:
 *
 *  - Reporting a value is a map entry. The values are sent together, about once a second, as
 *    one broadcast from a background thread: a broadcast is a call into the system that wakes
 *    the settings app and makes it rewrite its file, and it used to be made on the main thread
 *    for every single value.
 *  - A value that didn't change is never sent again.
 *  - With the "Diagnostics logging" switch off, nothing is sent or logged except errors, the
 *    build this process loaded (the settings app's "restart needed" check needs that one) and
 *    whether this ROM can draw liquid glass at all (its "not supported" notice needs that). The
 *    values are still remembered, a few kilobytes of them, so switching logging on shows a full
 *    report at once instead of after a restart. Code that reports from a path that runs often
 *    asks on() first and skips building its text altogether.
 */
final class Report {
    /** Everything reported so far, by full key (process prefix included). */
    private static final Map<String, String> VALUES = new HashMap<>();
    /** Keys whose present value has not been sent yet, oldest first. */
    private static final LinkedHashSet<String> UNSENT = new LinkedHashSet<>();
    /** At most this many values in one broadcast (they are capped at 400 characters each). */
    private static final int BATCH = 40;
    private static Context ctx;
    private static Handler worker;
    private static boolean resetDue, flushPosted, wasOn = true;
    static String proc = "?";

    /** Is anything being reported at all? Ask before building a report's text on a busy path. */
    static boolean on() {
        return Conf.log;
    }

    static void log(String msg) {
        if (Conf.log) X.log("[" + proc + "] " + msg);
    }

    /** One diagnostics value, e.g. put("cc_material_hooks", "3"). */
    static synchronized void put(String key, String value) {
        if (store(key, value)) schedule();
    }

    /** Remembers one value. True when it is new and has to be sent. Callers hold the lock. */
    private static boolean store(String key, String value) {
        String k = proc + "." + key;
        value = String.valueOf(value);
        if (value.length() > 400) value = value.substring(0, 400);     // what the settings app keeps of it
        if (value.equals(VALUES.put(k, value))) return false;           // unchanged: nothing to send
        if (!Conf.log && !always(key)) return false;                    // remembered; sent if logging is switched on
        UNSENT.add(k);
        return true;
    }

    /** Sent whatever the logging switch says: what the settings app itself depends on, and errors. */
    private static boolean always(String key) {
        return key.equals("build") || key.equals("build_code") || key.equals("ability") || key.startsWith("err.");
    }

    /** Errors are logged once per place so a broken hook can't flood the log every frame. */
    private static final Set<String> SEEN = new HashSet<>();

    static synchronized void error(String where, Throwable t) {
        if (!SEEN.add(where)) return;
        X.log("[" + proc + "] error in " + where, t);
        put("err." + where, String.valueOf(t));
    }

    // ------------------------------------------------------------------ timeline
    //
    // The last things that happened, with the time of day to the millisecond: a menu opened, its
    // glass was first drawn 70 ms later, a stack was tapped open. Settings alone say what was
    // found; timing problems ("it appears late") need to know when. Only rare events are logged
    // (never something per frame), and they travel with the other values.
    private static final ArrayDeque<String> EVENTS = new ArrayDeque<>();
    private static boolean eventsChanged;
    private static final int EVENT_LINES = 36, EVENT_PARTS = 6;

    static synchronized void event(String what) {
        if (!Conf.log) return;
        long now = System.currentTimeMillis();
        EVENTS.addLast(String.format(Locale.ROOT, "%tT.%tL %s", now, now, what));
        while (EVENTS.size() > EVENT_LINES) EVENTS.removeFirst();
        eventsChanged = true;
        schedule();
    }

    /** The timeline as the values log1..log6 (a value is short: it is cut into pieces). */
    private static void packEvents() {
        StringBuilder b = new StringBuilder();
        // Newest last; when it doesn't fit, the oldest lines are the ones left out.
        Iterator<String> it = EVENTS.descendingIterator();
        ArrayList<String> fit = new ArrayList<>();
        int room = EVENT_PARTS * 380;
        while (it.hasNext()) {
            String line = it.next();
            if (room < line.length() + 3) break;
            room -= line.length() + 3;
            fit.add(line);
        }
        for (int i = fit.size() - 1; i >= 0; i--) b.append(fit.get(i)).append(" | ");
        for (int part = 1, i = 0; part <= EVENT_PARTS; part++, i += 380) {
            store("log" + part, i < b.length() ? b.substring(i, Math.min(b.length(), i + 380)) : "");
        }
    }

    // ------------------------------------------------------------------ sending

    static synchronized void attach(Context c) {
        if (ctx != null || c == null) return;
        ctx = c;
        // A fresh process: the settings app drops what the previous one reported, so
        // Diagnostics never shows lines (or errors) left over from an older build.
        resetDue = true;
        wasOn = Conf.log;
        if (wasOn) UNSENT.addAll(VALUES.keySet());
        Conf.onChange(Report::settingsChanged);
        schedule();
    }

    /** Logging was switched on: everything remembered while it was off is sent now. */
    private static synchronized void settingsChanged() {
        boolean on = Conf.log;
        if (on && !wasOn) {
            UNSENT.addAll(VALUES.keySet());
            schedule();
        }
        wasOn = on;
    }

    /** Callers hold the lock. Nothing can be sent before the process has a context. */
    private static void schedule() {
        if (ctx == null || flushPosted) return;
        flushPosted = true;
        if (worker == null) {
            HandlerThread t = new HandlerThread("HyperLumen-report", Process.THREAD_PRIORITY_BACKGROUND);
            t.start();
            worker = new Handler(t.getLooper());
        }
        worker.postDelayed(FLUSH, 1000);
    }

    private static final Runnable FLUSH = X.guard("report", Report::flush);

    /** Background thread: everything that is waiting, in as few broadcasts as it fits in. */
    private static void flush() {
        final String[] keys, values;
        final Context c;
        synchronized (Report.class) {
            flushPosted = false;
            c = ctx;
            if (c == null) return;
            if (eventsChanged) {
                eventsChanged = false;
                packEvents();
            }
            boolean reset = resetDue;
            resetDue = false;
            int n = UNSENT.size() + (reset ? 1 : 0);
            if (n == 0) return;
            keys = new String[n];
            values = new String[n];
            int i = 0;
            if (reset) {
                keys[i] = "_reset";
                values[i++] = proc;
            }
            for (String k : UNSENT) {
                keys[i] = k;
                values[i++] = VALUES.get(k);
            }
            UNSENT.clear();
        }
        for (int from = 0; from < keys.length; from += BATCH) {
            int to = Math.min(keys.length, from + BATCH);
            try {
                Intent i = new Intent(Prefs.ACTION_STATUS)
                        .setComponent(new ComponentName(Prefs.PKG, Prefs.PKG + ".app.StatusReceiver"))
                        .addFlags(0x20 /* FLAG_INCLUDE_STOPPED_PACKAGES */)
                        .putExtra("keys", java.util.Arrays.copyOfRange(keys, from, to))
                        .putExtra("values", java.util.Arrays.copyOfRange(values, from, to));
                c.sendBroadcast(i);
            } catch (Throwable t) {
                X.log("report failed: " + t);
                return;
            }
        }
    }

    private Report() {
    }
}
