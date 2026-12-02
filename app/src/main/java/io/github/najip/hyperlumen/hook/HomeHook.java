package io.github.najip.hyperlumen.hook;

import android.content.pm.ApplicationInfo;
import android.view.View;

import org.luckypray.dexkit.query.matchers.ClassMatcher;
import org.luckypray.dexkit.query.matchers.MethodMatcher;

import java.lang.reflect.Method;

/**
 * Launcher (com.miui.home): highlight on folder icons and, optionally, on the dock background.
 */
final class HomeHook {

    static void install(ClassLoader cl, ApplicationInfo ai) {
        String apk = ai != null ? ai.sourceDir : null;
        folders(cl, apk);
        dock(cl);
    }

    private static void folders(ClassLoader cl, String apk) {
        Class<?> folderIcon = Find.cls(cl, apk, "com.miui.home.folder.FolderIcon", "home.folder",
                () -> ClassMatcher.create().addMethod(MethodMatcher.create().name("isFolderBlurSupported")));
        if (folderIcon == null) {
            Report.put("home.folder", "FolderIcon not found");
            return;
        }
        final Method iconView = X.method(folderIcon, "getIconImageView");
        Method attached = X.method(folderIcon, "onAttachedToWindow");
        if (iconView == null || attached == null || attached.getDeclaringClass() == View.class) {
            Report.put("home.folder", "methods not found");
            return;
        }
        boolean ok = X.hook(attached, new X.Hook() {
            @Override
            public boolean skip(Object self) {
                return !folderIcon.isInstance(self);   // the method may be shared with other icons
            }

            @Override
            public void after(X.Call c) throws Throwable {
                Object iv = iconView.invoke(c.self);
                if (iv instanceof View) Highlight.attach((View) iv, Highlight.FOLDER);
            }
        });
        Report.put("home.folder", ok ? "hooked " + folderIcon.getName() : "hook failed");
    }

    /** The dock class name has moved between launcher versions; try the known ones. */
    private static void dock(ClassLoader cl) {
        String[] names = {
                "com.miui.home.launcher.hotseats.HotSeats",
                "com.miui.home.launcher.Hotseat",
                "com.miui.home.launcher.hotseats.HotSeatsListContent",
        };
        for (String n : names) {
            Class<?> c = X.cls(n, cl);
            if (c == null) continue;
            try {
                Method m = c.getDeclaredMethod("onAttachedToWindow");
                boolean ok = X.hook(m, new X.Hook() {
                    @Override
                    public void after(X.Call call) {
                        View v = (View) call.self;
                        // Only when the dock actually has a background (the "dock background" option).
                        if (v.getBackground() != null) Highlight.attach(v, Highlight.DOCK);
                    }
                });
                if (ok) {
                    Report.put("home.dock", "hooked " + n);
                    return;
                }
            } catch (Throwable ignored) {
                // onAttachedToWindow not declared there; try the next name.
            }
        }
        Report.put("home.dock", "not found");
    }

    private HomeHook() {
    }
}
