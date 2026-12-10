package io.github.najip.hyperlumen.hook;

import android.app.Application;
import android.app.Instrumentation;
import android.content.Context;
import android.content.pm.ApplicationInfo;

import io.github.libxposed.api.XposedModule;

/**
 * Entry point for the modern Xposed API (listed in META-INF/xposed/java_init.list).
 *
 * LSPosed creates one Entry per hooked process. onPackageReady is called for every package
 * loaded there (SystemUI, then its control center plugin; or the launcher).
 *
 * First comes one question about the ROM: can liquid glass be drawn here (see Ability)? If
 * not, nothing is installed and the process runs as stock. Not asked by version: a ROM that
 * can draw the glass is supported, whatever it is called.
 *
 * Then every feature installs inside its own try/catch: if HyperOS changed something, only that
 * feature is skipped (and reported in Diagnostics); SystemUI keeps working as stock.
 */
public class Entry extends XposedModule {
    private String process;
    private boolean sysuiDone, homeDone;

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        X.x = this;
        process = param.getProcessName();
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        try {
            ready(param);
        } catch (Throwable t) {
            // Whatever went wrong while setting up: the app itself starts as if we weren't here.
            Report.error("setup", t);
        }
    }

    private void ready(PackageReadyParam param) {
        String pkg = param.getPackageName();
        ClassLoader cl = param.getClassLoader();
        ApplicationInfo ai = param.getApplicationInfo();
        // libxposed also reports packages loaded only for their resources (empty class loader).
        if (!param.isFirstPackage() && String.valueOf(cl).contains("DexPathList[[]")) return;

        switch (pkg) {
            case "com.android.systemui":
                if (!"com.android.systemui".equals(process) || sysuiDone) return;
                sysuiDone = true;
                Report.proc = "systemui";
                if (!common(ai)) break;
                safe("notifications", () -> NotifHook.install(cl, ai));
                safe("panel frost", () -> PanelFrost.install(cl));
                safe("lock screen", () -> LockHook.install(cl, ai));
                safe("power menu", PowerHook::install);
                safe("hide", () -> HideHook.installSystemUi(cl));
                safe("control center blend", CcHook::installFramework);
                safe("plugin watcher", CcHook::watchPluginLoader);
                safe("island", IslandHook::install);
                break;
            case "miui.systemui.plugin":
                // The plugin is also loaded in helper processes (e.g. :flashlight); only the main one.
                // And only where System UI itself was let in (see Ability).
                if (!"com.android.systemui".equals(process) || !Ability.yes()) return;
                safe("control center", () -> CcHook.install(cl, ai != null ? ai.sourceDir : null));
                break;
            case "com.miui.home":
                if (!"com.miui.home".equals(process) || homeDone) return;
                homeDone = true;
                Report.proc = "home";
                Backdrop.wallpaperMode = true;     // behind the dock and folders is the wallpaper
                Tilt.launcher = true;
                if (!common(ai)) break;
                safe("launcher", () -> HomeHook.install(cl, ai));
                safe("motion", () -> MotionHook.install(cl, ai));
                safe("recents", () -> RecentsHook.install(cl));
                safe("hide", () -> HideHook.installHome(cl));
                break;
            default:
                break;
        }
        Find.closeAll();   // free DexKit's memory once hooks are in place
    }

    /**
     * Settings, what this ROM is and what it can do, the glass itself, the app's context.
     * False when liquid glass can't be drawn on this ROM: nothing more is installed then.
     */
    private boolean common(ApplicationInfo ai) {
        // The settings first: whether anything is logged at all is one of them.
        Conf.init();
        Report.log("loaded on " + getFrameworkName() + " " + getFrameworkVersion() + ", API " + getApiVersion());
        Report.put("framework", getFrameworkName() + " " + getFrameworkVersion() + " (API " + getApiVersion() + ")");
        // The build this process loaded (constants compiled into this very code). The settings
        // app compares it with the installed one: a process that is behind needs a restart.
        Report.put("build", io.github.najip.hyperlumen.BuildConfig.VERSION_NAME);
        Report.put("build_code", String.valueOf(io.github.najip.hyperlumen.BuildConfig.VERSION_CODE));
        Report.put("os", Os.describe());
        safe("native", Native::resolve);
        safe("native glass", NativeGlass::install);
        boolean can = false;
        try {
            can = Ability.check();
        } catch (Throwable t) {
            // Not found out is not "yes": nothing goes in, and the settings app is told why.
            Report.error("ability", t);
            Report.put("ability", "no: the check itself failed (" + t + ")");
        }
        final boolean able = can;
        try {
            X.hook(Instrumentation.class.getMethod("callApplicationOnCreate", Application.class), new X.Hook() {
                @Override
                public void after(X.Call c) {
                    // Reported either way: "not supported here" has to reach the settings app too.
                    Report.attach((Context) c.args[0]);
                    if (!able) return;
                    Backdrop.attach((Context) c.args[0], "systemui".equals(Report.proc));
                    if ("systemui".equals(Report.proc)) LockHook.context((Context) c.args[0]);
                }
            });
        } catch (Throwable t) {
            Report.error("context", t);
        }
        if (!able) return false;
        Find.init(ai);
        safe("touch", Highlight::installTouch);
        return true;
    }

    private static void safe(String what, Runnable r) {
        try {
            r.run();
        } catch (Throwable t) {
            Report.error(what, t);
        }
    }
}
