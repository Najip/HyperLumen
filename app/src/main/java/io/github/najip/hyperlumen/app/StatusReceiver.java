package io.github.najip.hyperlumen.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import java.util.HashSet;
import java.util.Set;

/**
 * Stores the diagnostics lines that SystemUI and the launcher send us (see hook/Report).
 *
 * They arrive many to a broadcast ("keys" and "values", in order) and are written to the file
 * in one go. A single line ("key" and "value") is how older builds send them: an app that has
 * not been restarted since an update still runs one, so that form stays understood.
 */
public final class StatusReceiver extends BroadcastReceiver {
    static final String FILE = "status";
    /** Any app can send to this receiver: never let the file grow without limit. */
    private static final int MAX_KEYS = 400, MAX_BATCH = 200;

    @Override
    public void onReceive(Context c, Intent i) {
        String[] keys, values;
        try {
            keys = i.getStringArrayExtra("keys");
            values = i.getStringArrayExtra("values");
            if (keys == null || values == null) {
                String k = i.getStringExtra("key");
                if (k == null) return;
                keys = new String[]{k};
                values = new String[]{i.getStringExtra("value")};
            }
        } catch (Throwable t) {
            return;         // not ours: extras of some other shape
        }
        if (keys.length != values.length || keys.length > MAX_BATCH) return;

        SharedPreferences sp = c.getSharedPreferences(FILE, Context.MODE_PRIVATE);
        // What the file will hold once this broadcast is in, to keep count of its keys.
        Set<String> have = new HashSet<>(sp.getAll().keySet());
        SharedPreferences.Editor e = sp.edit();
        boolean changed = false;
        for (int n = 0; n < keys.length; n++) {
            String k = keys[n], v = values[n];
            if (k == null || k.length() > 120) continue;
            if (k.equals("_reset")) {
                // A hooked process just started: forget what its previous run reported.
                if (!"systemui".equals(v) && !"home".equals(v)) continue;
                for (String old : new HashSet<>(have)) {
                    if (!old.startsWith(v + ".")) continue;
                    e.remove(old);
                    have.remove(old);
                    changed = true;
                }
                continue;
            }
            if (k.startsWith("_")) continue;
            if (v != null && v.length() > 400) v = v.substring(0, 400);
            if (!have.contains(k) && have.size() >= MAX_KEYS) continue;
            e.putString(k, v);
            have.add(k);
            changed = true;
        }
        if (changed) e.putLong("_updated", System.currentTimeMillis()).apply();
    }
}
