package io.github.najip.hyperlumen.hook;

import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Locale;

/**
 * Recents (it lives in the launcher): the round "clear all" button becomes liquid glass.
 *
 * This class only finds the button (RecentsContainer keeps it in a field); turning a button
 * that paints its own solid disc into glass is DiscButton's job, shared with the notification
 * shade's clear button.
 */
final class RecentsHook {
    /** The views that hold recents' clear button: on phones, and on tablets (HyperOS Pad). */
    static final String[] HOLDERS = {"com.miui.home.recents.views.RecentsContainer",
            "com.miui.home.recents.views.RecentsDecorations"};

    private static WeakReference<View> clearRef;

    static void install(ClassLoader cl) {
        StringBuilder how = new StringBuilder();
        boolean any = false;
        for (String name : HOLDERS) {
            final Class<?> rc = X.cls(name, cl);
            if (rc == null || !View.class.isAssignableFrom(rc)) continue;
            any = true;
            Method built = X.method(rc, "onFinishInflate");
            if (built != null && X.hook(built, new X.Hook() {
                @Override
                public boolean skip(Object self) {
                    return !rc.isInstance(self);        // the method may be View's own
                }

                @Override
                public void after(X.Call c) {
                    container((View) c.self);
                }
            })) how.append(rc.getSimpleName()).append(' ');
        }
        Report.put("home.recents", how.length() > 0 ? "watching " + how.toString().trim()
                : any ? "onFinishInflate not hooked" : "RecentsContainer not found");
    }

    private static void container(final View root) {
        find(root);
        root.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
            @Override
            public void onGlobalLayout() {
                // Every layout pass of the launcher's window comes through here.
                try {
                    // Set after inflate on some builds: looked for again, a limited number of
                    // times (a ROM without the button must not pay for the search on every pass).
                    if ((clearRef == null || clearRef.get() == null) && finds < 24) find(root);
                    HideHook.recentsLayout();
                } catch (Throwable t) {
                    Report.error("recents layout", t);
                }
            }
        });
    }

    /** The clear button: the container's own field for it, else its usual id. */
    private static int finds;

    private static void find(View root) {
        finds++;
        try {
            View clear = null, box = null;
            int best = 0;
            StringBuilder names = new StringBuilder();
            for (Class<?> k = root.getClass(); k != null && !k.getName().startsWith("android."); k = k.getSuperclass()) {
                Field[] fields;
                try {
                    fields = k.getDeclaredFields();
                } catch (Throwable t) {
                    continue;
                }
                for (Field f : fields) {
                    try {
                        String n = f.getName();
                        if (!n.toLowerCase(Locale.ROOT).contains("clear") || !View.class.isAssignableFrom(f.getType())) continue;
                        f.setAccessible(true);
                        Object o = f.get(root);
                        names.append(n).append(':').append(o != null ? o.getClass().getSimpleName() : "null").append(' ');
                        if (!(o instanceof View)) continue;
                        // The button itself rather than a box around it. (The box is what the
                        // "hide the clear button" switch hides: it may hold a memory line too.)
                        if (o instanceof ViewGroup && box == null) box = (View) o;
                        int rank = n.equals("mClearAnimView") ? 3 : o instanceof ViewGroup ? 1 : 2;
                        if (rank > best) {
                            best = rank;
                            clear = (View) o;
                        }
                    } catch (Throwable ignored) {
                        // A field whose type this ROM doesn't ship: not the one we want.
                    }
                }
            }
            if (clear == null) {
                for (String id : new String[]{"clearAnimView", "clear_all_button", "clear_button"}) {
                    int res = root.getResources().getIdentifier(id, "id", root.getContext().getPackageName());
                    View v = res != 0 ? root.findViewById(res) : null;
                    if (v != null) {
                        clear = v;
                        names.append('#').append(id);
                        break;
                    }
                }
            }
            if (clear == null) {
                // (Not over what another holder found: a tablet has two, one of them without it.)
                if (clearRef == null) {
                    Report.put("home.recents_clear", "button not found in " + root.getClass().getSimpleName()
                            + "; fields: " + names.toString().trim());
                }
                return;
            }
            clearRef = new WeakReference<>(clear);
            HideHook.recentsClearView(box != null ? box : clear);
            DiscButton.attach(clear, Highlight.RECENT, "home.recents_button");
            Report.put("home.recents_clear", clear.getClass().getSimpleName() + " (" + names.toString().trim() + ")");
        } catch (Throwable t) {
            Report.error("recents clear button", t);
        }
    }

    private RecentsHook() {
    }
}
