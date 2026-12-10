package io.github.najip.hyperlumen.hook;

import android.graphics.Rect;
import android.view.View;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Things HyperOS shows that iOS doesn't. Each has its own switch, all off by default, and each
 * only hides: nothing is removed, and switching it off brings the piece straight back.
 *
 *  - Recents: the "clear all" button (iOS's app switcher has none; apps are swiped away).
 *  - Notifications: the round expand arrow on every card (iOS cards are plain). The arrow is
 *    only made invisible: tapping where it was, or swiping down on the card, still expands,
 *    so a closed group can still be opened.
 *  - Shade header: the carrier name beside the date (on iOS it lives in the status bar only).
 */
final class HideHook {
    // ------------------------------------------------------------------ launcher: recents clear

    private static WeakReference<View> clearBox;
    private static boolean clearHidden;

    static void installHome(ClassLoader cl) {
        // HyperOS asks itself whether the clear button's box should show: answer no. Phones
        // keep that question in RecentsContainer, tablets in RecentsDecorations.
        StringBuilder where = new StringBuilder();
        for (String name : RecentsHook.HOLDERS) {
            Class<?> rc = X.cls(name, cl);
            Method m = rc != null ? X.method(rc, "isClearContainerVisible") : null;
            if (m == null || m.getReturnType() != boolean.class || !X.hook(m, new X.Hook() {
                @Override
                public boolean skip(Object self) {
                    return !Conf.master || !Conf.hideRecentsClear;
                }

                @Override
                public void before(X.Call c) {
                    c.setResult(false);
                }
            })) continue;
            where.append(rc.getSimpleName()).append(' ');
        }
        Report.put("hide.recents_clear", where.length() > 0
                ? "through isClearContainerVisible (" + where.toString().trim() + "), and the view itself" : "through the view itself");
        Conf.onChange(HideHook::recentsLayout);
    }

    /** From RecentsHook: the box around the clear button (or the button), found at inflate. */
    static void recentsClearView(View v) {
        clearBox = v != null ? new WeakReference<>(v) : null;
        recentsLayout();
    }

    /** Main thread, whenever recents lays out: keep the box hidden while the switch is on. */
    static void recentsLayout() {
        View v = clearBox != null ? clearBox.get() : null;
        if (v == null) return;
        boolean hide = Conf.master && Conf.hideRecentsClear;
        if (hide && v.getVisibility() == View.VISIBLE) {
            v.setVisibility(View.INVISIBLE);
            clearHidden = true;
        } else if (!hide && clearHidden) {
            clearHidden = false;
            if (v.getVisibility() == View.INVISIBLE) v.setVisibility(View.VISIBLE);
        }
    }

    // ------------------------------------------------------------------ SystemUI

    static void installSystemUi(ClassLoader cl) {
        arrows();
        carrier(cl);
    }

    // Android's own expand button (every notification template has one). Seen as they are
    // built; hidden with clip bounds, which nothing in SystemUI touches - its alpha, scale and
    // visibility are all animated or reset when a notification expands, so those don't stick.
    private static final Map<View, Boolean> ARROWS = new WeakHashMap<>();
    private static final Rect NOTHING = new Rect(-2, -2, -1, -1);
    private static int arrowsSeen;

    private static void arrows() {
        final Class<?> button;
        try {
            button = Class.forName("com.android.internal.widget.NotificationExpandButton");
        } catch (Throwable t) {
            Report.put("hide.arrows", "expand button class not found");
            return;
        }
        Method built = X.method(button, "onFinishInflate");
        boolean ok = built != null && X.hook(built, new X.Hook() {
            @Override
            public boolean skip(Object self) {
                return !button.isInstance(self);        // the method may be View's own
            }

            @Override
            public void after(X.Call c) {
                final View v = (View) c.self;
                // Notifications are built on background threads: look at it once it is in a
                // window (post() on an unattached view waits for that, and runs on its UI thread).
                v.post(X.guard("hide arrow", () -> arrow(v)));
            }
        });
        Conf.onChange(() -> {
            for (View v : new ArrayList<>(ARROWS.keySet())) if (v != null) hideArrow(v);
        });
        Report.put("hide.arrows", ok ? "watching" : "not hooked");
    }

    private static void arrow(View v) {
        if (X.offMain()) return;
        ARROWS.put(v, Boolean.TRUE);
        arrowsSeen++;
        if (arrowsSeen == 1 || arrowsSeen == 20) Report.put("hide.arrows_seen", String.valueOf(arrowsSeen));
        hideArrow(v);
    }

    private static void hideArrow(View v) {
        boolean hide = Conf.master && Conf.hideExpand;
        Rect now = v.getClipBounds();
        if (hide && now == null) v.setClipBounds(NOTHING);
        else if (!hide && NOTHING.equals(now)) v.setClipBounds(null);
    }

    // The header shared by the shade and control center keeps the carrier in "carrierLayout" and
    // decides its visibility in updateCarrierAndPrivacyVisible: ours is applied right after.
    private static WeakReference<Object> headerRef;
    private static Field carrierField;
    private static boolean carrierHidden;

    private static void carrier(ClassLoader cl) {
        Class<?> header = X.cls("com.android.systemui.controlcenter.shade.ControlCenterHeaderController", cl);
        if (header == null) {
            Report.put("hide.carrier", "header controller not found");
            return;
        }
        Field f = X.field(header, "carrierLayout");
        if (f != null && !View.class.isAssignableFrom(f.getType())) f = null;
        carrierField = f;
        X.Hook h = new X.Hook() {
            @Override
            public void after(X.Call c) {
                if (c.self != null) headerRef = new WeakReference<>(c.self);
                applyCarrier();
            }
        };
        int n = X.hookAll(header, "updateCarrierAndPrivacyVisible", h);
        try {
            X.hookCtors(header, new X.Hook() {
                @Override
                public void after(X.Call c) {
                    headerRef = new WeakReference<>(c.self);
                }
            });
        } catch (Throwable t) {
            Report.error("hide carrier constructors", t);
        }
        Conf.onChange(HideHook::applyCarrier);
        if (f != null && n > 0) {
            Report.put("hide.carrier", "watching");
            return;
        }
        // Named differently on this ROM: what there is with "carrier" in its name.
        StringBuilder b = new StringBuilder("not found (field " + (f != null) + ", method x" + n + "); has: ");
        try {
            for (Field x : header.getDeclaredFields()) {
                if (x.getName().toLowerCase(java.util.Locale.ROOT).contains("carrier")) b.append(x.getName()).append(' ');
            }
            for (Method x : header.getDeclaredMethods()) {
                if (x.getName().toLowerCase(java.util.Locale.ROOT).contains("carrier") && b.length() < 360) {
                    b.append(x.getName()).append("() ");
                }
            }
        } catch (Throwable t) {
            b.append(t);
        }
        Report.put("hide.carrier", b.toString().trim());
    }

    // The same again without names: what calls itself a carrier text and is on screen at the top
    // of the opened notification shade. (The header controller above is the control center's
    // on some builds; the shade then has a carrier view of its own.) Clip bounds again: HyperOS
    // sets these views' visibility itself whenever the SIM state changes.
    private static final Map<View, Boolean> CARRIERS = new WeakHashMap<>();
    private static final android.os.Handler MAIN = new android.os.Handler(android.os.Looper.getMainLooper());
    private static boolean carrierPending;
    private static int carrierScans;
    private static final int[] AT = new int[2];

    /** From NotifHook (main thread): the notification shade has just been pulled open. */
    static void shadeOpened() {
        if (!Conf.master || !Conf.hideCarrier || carrierPending || carrierScans >= 20) return;
        // One that is still on screen is already hidden: nothing new to find.
        for (View v : new ArrayList<>(CARRIERS.keySet())) if (v != null && v.isAttachedToWindow()) return;
        carrierPending = true;
        MAIN.postDelayed(() -> {
            carrierPending = false;
            try {
                View root = Backdrop.panelRoot();
                if (root == null || !root.isAttachedToWindow() || root.getWidth() <= 0 || Backdrop.onKeyguard(root)) return;
                carrierScans++;
                StringBuilder seen = new StringBuilder();
                carriers(root, root, 0, new int[]{0}, seen);
                if (seen.length() > 0) Report.put("hide.carrier_views", seen.toString().trim());
                else if (CARRIERS.isEmpty()) Report.put("hide.carrier_views", "none on screen at the top of the shade");
            } catch (Throwable t) {
                Report.error("hide carrier scan", t);
            }
        }, 350);
    }

    private static void carriers(View root, View v, int depth, int[] count, StringBuilder seen) {
        if (depth > 16 || ++count[0] > 3000 || v.getVisibility() != View.VISIBLE || v.getAlpha() < 0.5f) return;
        String n = v.getClass().getSimpleName();
        if (n.contains("CarrierText") && v.getWidth() > 0) {
            v.getLocationInWindow(AT);
            if (AT[1] + v.getHeight() / 2f < root.getHeight() * 0.3f && !CARRIERS.containsKey(v)) {
                CARRIERS.put(v, Boolean.TRUE);
                v.setClipBounds(NOTHING);
                float dp = v.getResources().getDisplayMetrics().density;
                String id = Probe.idName(v);
                if (seen.length() < 300) {
                    seen.append(n).append(id != null ? "#" + id : "").append(' ').append(Math.round(v.getWidth() / dp))
                            .append('x').append(Math.round(v.getHeight() / dp)).append("; ");
                }
            }
            return;
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) carriers(root, g.getChildAt(i), depth + 1, count, seen);
        }
    }

    private static void applyCarrier() {
        if (X.offMain()) return;
        // The ones found by look: back when the switch goes off.
        if (!(Conf.master && Conf.hideCarrier)) {
            for (View v : new ArrayList<>(CARRIERS.keySet())) {
                if (v != null && NOTHING.equals(v.getClipBounds())) v.setClipBounds(null);
            }
            CARRIERS.clear();
        }
        try {
            Object header = headerRef != null ? headerRef.get() : null;
            Object o = header != null && carrierField != null ? carrierField.get(header) : null;
            if (!(o instanceof View)) return;
            View v = (View) o;
            boolean hide = Conf.master && Conf.hideCarrier;
            if (hide && v.getVisibility() == View.VISIBLE) {
                v.setVisibility(View.INVISIBLE);
                carrierHidden = true;
            } else if (!hide && carrierHidden) {
                carrierHidden = false;
                if (v.getVisibility() == View.INVISIBLE) v.setVisibility(View.VISIBLE);
            }
        } catch (Throwable t) {
            Report.error("hide carrier", t);
        }
    }

    private HideHook() {
    }
}
