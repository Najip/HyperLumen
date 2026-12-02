package io.github.najip.hyperlumen.app;

import android.app.Application;
import android.content.SharedPreferences;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;
import io.github.najip.hyperlumen.Prefs;

/**
 * Connects to LSPosed's module service when the app starts.
 *
 * Settings are LSPosed "remote preferences": we write them through the service and LSPosed
 * delivers each change to SystemUI and the launcher straight away.
 * The service only binds while HyperLumen is enabled in LSPosed.
 */
public final class App extends Application {
    private static volatile XposedService service;
    private static volatile SharedPreferences prefs;
    private static final List<Runnable> WAITING = new CopyOnWriteArrayList<>();

    @Override
    public void onCreate() {
        super.onCreate();
        XposedServiceHelper.registerListener(new XposedServiceHelper.OnServiceListener() {
            @Override
            public void onServiceBind(XposedService s) {
                service = s;
                try {
                    prefs = s.getRemotePreferences(Prefs.FILE);
                } catch (Throwable t) {
                    prefs = null;
                }
                for (Runnable r : WAITING) r.run();
            }

            @Override
            public void onServiceDied(XposedService s) {
                if (service == s) {
                    service = null;
                    prefs = null;
                }
                for (Runnable r : WAITING) r.run();
            }
        });
    }

    /** Remote preferences, or null while LSPosed isn't connected. */
    static SharedPreferences prefs() {
        return prefs;
    }

    static String framework() {
        XposedService s = service;
        if (s == null) return "not connected";
        try {
            return s.getFrameworkName() + " " + s.getFrameworkVersion() + " (API " + s.getApiVersion() + ")";
        } catch (Throwable t) {
            return "connected (" + t.getClass().getSimpleName() + ")";
        }
    }

    /** r runs (on a binder thread) whenever the connection to LSPosed changes. */
    static void onConnectionChange(Runnable r) {
        WAITING.add(r);
    }

    static void removeListener(Runnable r) {
        WAITING.remove(r);
    }
}
