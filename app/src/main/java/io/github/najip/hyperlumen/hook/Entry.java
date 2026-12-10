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
 * Every feature installs inside its own try/catch: if HyperOS changed something, only that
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
                common(ai);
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
                if (!"com.android.systemui".equals(process)) return;
                safe("control center", () -> CcHook.install(cl, ai != null ? ai.sourceDir : null));
                break;
            case "com.miui.home":
                if (!"com.miui.home".equals(process) || homeDone) return;
                homeDone = true;
                Report.proc = "home";
                Backdrop.wallpaperMode = true;     // behind the dock and folders is the wallpaper
                Tilt.launcher = true;
                common(ai);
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

    /** Settings, framework info, native capability check, touch glow, app context. */
    private void common(ApplicationInfo ai) {
        // The settings first: whether anything is logged at all is one of them.
        Conf.init();
        Report.log("loaded on " + getFrameworkName() + " " + getFrameworkVersion() + ", API " + getApiVersion());
        Report.put("framework", getFrameworkName() + " " + getFrameworkVersion() + " (API " + getApiVersion() + ")");
        // The build this process loaded (constants compiled into this very code). The settings
        // app compares it with the installed one: a process that is behind needs a restart.
        Report.put("build", io.github.najip.hyperlumen.BuildConfig.VERSION_NAME);
        Report.put("build_code", String.valueOf(io.github.najip.hyperlumen.BuildConfig.VERSION_CODE));
        Find.init(ai);
        Report.put("os", Os.describe());
        safe("native", Native::resolve);
        safe("native glass", NativeGlass::install);
        safe("touch", Highlight::installTouch);
        safe("glass", Highlight::installGlass);
        try {
            X.hook(Instrumentation.class.getMethod("callApplicationOnCreate", Application.class), new X.Hook() {
                @Override
                public void after(X.Call c) {
                    Report.attach((Context) c.args[0]);
                    Backdrop.attach((Context) c.args[0], "systemui".equals(Report.proc));
                    if ("systemui".equals(Report.proc)) LockHook.context((Context) c.args[0]);
                }
            });
        } catch (Throwable t) {
            Report.error("context", t);
        }
    }

    private static void safe(String what, Runnable r) {
        try {
            r.run();
        } catch (Throwable t) {
            Report.error(what, t);
        }
    }
}
