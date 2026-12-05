package io.github.najip.hyperlumen.hook;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;

import java.util.LinkedHashMap;
import java.util.Map;

import io.github.najip.hyperlumen.Prefs;

/**
 * Diagnostics: what each hooked process found (classes, native APIs, errors).
 *
 * Everything goes to the LSPosed log with the "HyperLumen" tag, and, once the process has a
 * context, to the settings app's Diagnostics screen. That screen is what to copy into an issue.
 */
final class Report {
    private static final Map<String, String> PENDING = new LinkedHashMap<>();
    /** Last value sent per key: every send is a broadcast that wakes the settings app. */
    private static final Map<String, String> LAST = new java.util.HashMap<>();
    private static Context ctx;
    static String proc = "?";

    static void log(String msg) {
        X.log("[" + proc + "] " + msg);
    }

    /** One diagnostics value, e.g. put("cc_material_hooks", "3"). */
    static synchronized void put(String key, String value) {
        String k = proc + "." + key;
        value = String.valueOf(value);
        if (value.equals(LAST.put(k, value))) return;      // unchanged: nothing to send
        if (ctx == null) {
            PENDING.put(k, value);
            return;
        }
        send(k, value);
    }

    /** Errors are logged once per place so a broken hook can't flood the log every frame. */
    private static final java.util.Set<String> SEEN = new java.util.HashSet<>();

    static synchronized void error(String where, Throwable t) {
        if (!SEEN.add(where)) return;
        X.log("[" + proc + "] error in " + where, t);
        put("err." + where, String.valueOf(t));
    }

    static synchronized void attach(Context c) {
        if (ctx != null || c == null) return;
        ctx = c;
        // A fresh process: drop what the previous one reported, so Diagnostics never shows
        // lines (or errors) left over from an older build.
        send("_reset", proc);
        for (Map.Entry<String, String> e : PENDING.entrySet()) send(e.getKey(), e.getValue());
        PENDING.clear();
    }

    private static void send(String key, String value) {
        try {
            Intent i = new Intent(Prefs.ACTION_STATUS)
                    .setComponent(new ComponentName(Prefs.PKG, Prefs.PKG + ".app.StatusReceiver"))
                    .addFlags(0x20 /* FLAG_INCLUDE_STOPPED_PACKAGES */)
                    .putExtra("key", key)
                    .putExtra("value", value);
            ctx.sendBroadcast(i);
        } catch (Throwable t) {
            X.log("report failed: " + t);
        }
    }

    private Report() {
    }
}
