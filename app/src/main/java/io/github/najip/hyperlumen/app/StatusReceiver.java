package io.github.najip.hyperlumen.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Stores the diagnostics lines that SystemUI and the launcher send us (see hook/Report). */
public final class StatusReceiver extends BroadcastReceiver {
    static final String FILE = "status";

    @Override
    public void onReceive(Context c, Intent i) {
        String k = i.getStringExtra("key"), v = i.getStringExtra("value");
        if (k == null || k.length() > 120) return;
        if (v != null && v.length() > 400) v = v.substring(0, 400);
        c.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
                .putString(k, v)
                .putLong("_updated", System.currentTimeMillis())
                .apply();
    }
}
