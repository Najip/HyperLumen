package io.github.najip.hyperlumen.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/** Stores the diagnostics lines that SystemUI and the launcher send us (see hook/Report). */
public final class StatusReceiver extends BroadcastReceiver {
    static final String FILE = "status";
    /** Any app can send to this receiver: never let the file grow without limit. */
    private static final int MAX_KEYS = 400;

    @Override
    public void onReceive(Context c, Intent i) {
        String k = i.getStringExtra("key"), v = i.getStringExtra("value");
        if (k == null || k.length() > 120) return;
        SharedPreferences sp = c.getSharedPreferences(FILE, Context.MODE_PRIVATE);
        if (k.equals("_reset")) {
            // A hooked process just started: forget what its previous run reported.
            if (!"systemui".equals(v) && !"home".equals(v)) return;
            SharedPreferences.Editor e = sp.edit();
            for (String old : sp.getAll().keySet()) {
                if (old.startsWith(v + ".")) e.remove(old);
            }
            e.apply();
            return;
        }
        if (k.startsWith("_")) return;
        if (v != null && v.length() > 400) v = v.substring(0, 400);
        if (!sp.contains(k) && sp.getAll().size() >= MAX_KEYS) return;
        sp.edit()
                .putString(k, v)
                .putLong("_updated", System.currentTimeMillis())
                .apply();
    }
}
