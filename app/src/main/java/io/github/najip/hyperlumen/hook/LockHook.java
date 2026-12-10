package io.github.najip.hyperlumen.hook;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;

/**
 * Lock screen, the iOS way.
 *
 * 1. Where the notifications sit. HyperOS lists them under the clock. iOS rests them on the
 *    bottom of the screen, within reach of a thumb, and by default shows only the newest card
 *    with the edges of the others under it; a tap opens the stack into a list, a tap beside the
 *    list (or the screen going off) closes it again.
 *
 *    Nothing is laid out by us. SystemUI works out a target place for every notification
 *    (StackScrollAlgorithm.resetViewStates) and then moves the rows there, animating if it
 *    wants to. We change those targets right after they are worked out, on the lock screen
 *    only: so HyperOS's own animations, touch handling and swipes keep working on the rows
 *    wherever they end up, and the shade is never touched.
 *
 * 2. The two corner buttons (torch, camera) get round glass behind them.
 *
 * Every name used here is looked up at run time and written to Diagnostics (lock.*): if this
 * ROM calls something differently, the layout simply stays HyperOS's own.
 */
final class LockHook {
    private static final String ALGO = "com.android.systemui.statusbar.notification.stack.StackScrollAlgorithm";
    private static final String BOTTOM_AREA = "com.android.keyguard.injector.KeyguardBottomAreaInjector";
    /** Room under the top card for each card edge showing below it (NotifHook draws them). */
    private static final float EDGE_DP = 5f;
    private static final long OPEN_MS = 380;

    private static int depth, fails;
    private static WeakReference<ViewGroup> hostRef;
    private static WeakReference<View> topRef;
    private static int under;
    private static float amount;
    /** The last arrangement was a stack on the lock screen (taps on it are ours). */
    private static boolean live;
    private static boolean touchOk;
    private static float topH, listBottom;

    // 0 = stacked, 1 = opened into a list
    private static float prog, animFrom, animTo;
    private static long animAt;

    static void install(ClassLoader cl, ApplicationInfo ai) {
        layout(cl, ai != null ? ai.sourceDir : null);
        buttons(cl);
    }

    // ------------------------------------------------------------------ for NotifHook

    /** How many card edges show under row's card right now (0 = it is not the stack's top). */
    static int under(View row) {
        return live && amount > 0.01f && row != null && topRef != null && topRef.get() == row ? under : 0;
    }

    /** How far out those edges are, 0..1. */
    static float amount() {
        return amount;
    }

    // ------------------------------------------------------------------ the layout

    private static void layout(ClassLoader cl, String apk) {
        LinkedHashSet<Method> found = new LinkedHashSet<>();
        Class<?> algo = X.cls(ALGO, cl);
        if (algo != null) {
            try {
                for (Method m : algo.getDeclaredMethods()) if (m.getName().equals("resetViewStates")) found.add(m);
            } catch (Throwable t) {
                Report.error("lock algorithm methods", t);
            }
        }
        // A ROM may place the rows once more in a class of its own, after AOSP's: take every
        // resetViewStates there is and act when the outermost one returns.
        for (Method m : Find.methods(cl, apk, null, "resetViewStates", "lock.reset")) found.add(m);
        X.Hook h = new X.Hook() {
            @Override
            public boolean skip(Object self) {
                if (algoRef == null) algoRef = new WeakReference<>(self);     // the way to the lock screen's window
                if (Conf.master && Conf.lockLayout != 0 && fails <= 3) return false;
                live = false;
                return true;
            }

            @Override
            public void before(X.Call c) {
                depth++;
            }

            @Override
            public void after(X.Call c) {
                if (--depth > 0) return;
                depth = 0;
                try {
                    arrange(c.self, c.args);
                } catch (Throwable t) {
                    fails++;
                    live = false;
                    Report.error("lock layout", t);
                } finally {
                    // Only needed while arranging: not a way to keep removed rows alive.
                    ROWS.clear();
                    OTHERS.clear();
                    ROW_STATES.clear();
                    OTHER_STATES.clear();
                }
            }
        };
        StringBuilder how = new StringBuilder();
        for (Method m : found) {
            if (m.getParameterCount() == 0 || !X.hook(m, h)) continue;
            how.append(m.getDeclaringClass().getSimpleName()).append(' ');
        }
        Report.put("lock.layout", how.length() > 0 ? "watching " + how.toString().trim() : "resetViewStates not found");
    }

    private static final ArrayList<View> ROWS = new ArrayList<>(), OTHERS = new ArrayList<>();
    private static final ArrayList<Object> ROW_STATES = new ArrayList<>(), OTHER_STATES = new ArrayList<>();
    private static int lastSig;
    private static long rowsSaidAt;

    private static void arrange(Object algo, Object[] args) throws Exception {
        ViewGroup host = hostOf(algo);
        if (host == null || !isList(host)) return;
        if (hostRef == null || hostRef.get() != host) newHost(host);
        if (!onLockScreen(args.length > 0 ? args[0] : null, host)) {
            live = false;
            return;
        }
        if (buttonsWanted()) checkButtons();     // they may not have existed at the earlier tries
        ROWS.clear();
        OTHERS.clear();
        ROW_STATES.clear();
        OTHER_STATES.clear();
        Api api = null;
        for (int i = 0, count = host.getChildCount(); i < count; i++) {
            View ch = host.getChildAt(i);
            if (ch.getVisibility() == View.GONE) continue;
            Object st = stateOf(ch);
            if (st == null) continue;
            Api a = apiOf(st.getClass());
            if (a == null) {
                live = false;
                return;         // this ROM's row state is something else: said in Diagnostics
            }
            api = a;
            if (flag(a.gone, st) || flag(a.hidden, st)) continue;
            if (isRow(ch)) {
                ROWS.add(ch);
                ROW_STATES.add(st);
            } else {
                OTHERS.add(ch);
                OTHER_STATES.add(st);
            }
        }
        int n = ROWS.size();
        if (n == 0 || api == null) {
            live = false;
            return;
        }
        float dp = host.getResources().getDisplayMetrics().density;
        float screenH = host.getRootView().getHeight();
        int hostTop = topInWindow(host);
        // The line the notifications rest on. Never below the list's own view: rows may be cut there.
        float anchor = Math.min(screenH * (1f - Conf.lockBottom) - hostTop, host.getHeight());

        Object s0 = ROW_STATES.get(0);
        float top0 = api.y.get(s0);
        float h0 = heightOf(api, s0, ROWS.get(0));
        float maxBottom = -1e9f;
        for (int i = 0; i < n; i++) {
            Object st = ROW_STATES.get(i);
            maxBottom = Math.max(maxBottom, api.y.get(st) + heightOf(api, st, ROWS.get(i)));
        }
        // Down only: a list too long for the room keeps HyperOS's own places.
        float shift = Math.max(0f, anchor - maxBottom);

        // The stack's edges are drawn by the notification glass, and it opens by a tap: without
        // either, it would be a pile nobody can look into, so it stays a list.
        // (Nor where HyperOS 4 draws the cards as glass itself: the edges are drawn by ours.)
        boolean stack = Conf.lockLayout == 2 && n >= 2 && touchOk && Conf.glassOn() && Conf.notif && Conf.notifGroup == 0
                && !NotifHook.systemGlassCards();
        float p = stack ? progress() : 1f;
        int edges = stack ? Math.min(2, n - 1) : 0;
        float room = edges * EDGE_DP * dp;
        float closedY = Math.max(top0, anchor - h0 - room);     // stacked: the newest card alone at the bottom
        float fade = Math.max(0f, Math.min(1f, p * 1.7f - 0.2f));
        fade = fade * fade * (3f - 2f * fade);

        for (int i = 0; i < n; i++) {
            Object st = ROW_STATES.get(i);
            float open = api.y.get(st) + shift;
            api.y.set(st, closedY + (open - closedY) * p);
            if (i == 0) {
                if (room > 0f && api.height != null) api.height.setInt(st, Math.round(h0 + room * (1f - p)));
            } else if (fade < 1f) {
                api.alpha.set(st, api.alpha.get(st) * fade);
            }
        }
        for (int i = 0; i < OTHERS.size(); i++) {
            Object st = OTHER_STATES.get(i);
            Api a = apiOf(st.getClass());
            if (a == null) continue;
            a.y.set(st, a.y.get(st) + shift);
            if (fade < 1f) a.alpha.set(st, a.alpha.get(st) * fade);
        }

        View top = ROWS.get(0);
        if (topRef == null || topRef.get() != top) topRef = new WeakReference<>(top);
        live = stack;
        under = edges;
        amount = stack ? 1f - p : 0f;
        topH = h0 + room * (1f - p);
        listBottom = anchor;
        if (stack && animAt != 0) redrawCard(top);       // its edges move every frame of the opening

        // In words when it changed, but not on every frame of one of HyperOS's own animations
        // (the first card's place changes on each of them).
        long now = SystemClock.uptimeMillis();
        if (animAt == 0 && now - rowsSaidAt > 1500 && Report.on()) {
            int sig = n * 131 + Math.round(top0) * 7 + Math.round(anchor) + Conf.lockLayout * 100003 + (p > 0.5f ? 1 : 0);
            if (sig != lastSig) {
                lastSig = sig;
                rowsSaidAt = now;
                Report.put("lock.rows", n + " cards, HyperOS put the first at " + pct(top0 + hostTop, screenH)
                        + "% of the screen; now at " + pct(closedY + (top0 + shift - closedY) * p + hostTop, screenH)
                        + "%, resting on " + pct(anchor + hostTop, screenH) + "%, "
                        + (stack ? (p > 0.5f ? "stack opened" : "stacked") : "list")
                        + ", list view " + pct(hostTop, screenH) + "-" + pct(hostTop + host.getHeight(), screenH) + "%");
            }
        }
    }

    private static int pct(float y, float of) {
        return Math.round(100f * y / Math.max(1f, of));
    }

    private static float heightOf(Api api, Object st, View row) throws IllegalAccessException {
        return api.height != null ? api.height.getInt(st) : row.getHeight();
    }

    private static int topInWindow(View v) {
        int t = 0;
        for (Object o = v; o instanceof View; o = ((View) o).getParent()) t += ((View) o).getTop();
        return t;
    }

    /** The card is drawn by the row's background view: make it draw again. */
    private static void redrawCard(View row) {
        if (!(row instanceof ViewGroup)) return;
        ViewGroup g = (ViewGroup) row;
        for (int i = 0; i < g.getChildCount(); i++) {
            View ch = g.getChildAt(i);
            if (ch.getClass().getName().contains("Background")) ch.invalidate();
        }
    }

    // ------------------------------------------------------------------ opening and closing

    private static float progress() {
        if (animAt == 0) return prog;
        float t = Math.min(1f, (SystemClock.uptimeMillis() - animAt) / (float) OPEN_MS);
        float e = 1f - (1f - t) * (1f - t) * (1f - t);
        prog = animFrom + (animTo - animFrom) * e;
        if (t >= 1f) {
            prog = animTo;
            animAt = 0;
        }
        return prog;
    }

    private static void open(boolean yes) {
        float to = yes ? 1f : 0f;
        if (animAt == 0 && prog == to) return;
        animFrom = prog;
        animTo = to;
        animAt = SystemClock.uptimeMillis();
        Choreographer.getInstance().postFrameCallback(TICK);
    }

    /** Asks SystemUI to work the places out again on every frame while the stack opens. */
    private static final Choreographer.FrameCallback TICK = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            try {
                ViewGroup host = hostRef != null ? hostRef.get() : null;
                // Nothing is drawing (the screen went off mid-way): finish here, or this would run forever.
                if (animAt != 0 && (host == null || SystemClock.uptimeMillis() - animAt > OPEN_MS + 150)) {
                    prog = animTo;
                    animAt = 0;
                }
                if (host == null) return;
                requestUpdate(host);
                if (animAt != 0) Choreographer.getInstance().postFrameCallback(this);
            } catch (Throwable t) {
                // Runs inside System UI's own frame: end the animation rather than risk the frame.
                prog = animTo;
                animAt = 0;
                Report.error("lock stack animation", t);
            }
        }
    };

    private static Method mRequestUpdate;

    private static void requestUpdate(View host) {
        try {
            if (mRequestUpdate != null) {
                mRequestUpdate.invoke(host);
                return;
            }
        } catch (Throwable ignored) {
        }
        host.requestLayout();
    }

    private static boolean listening;

    private static void newHost(final ViewGroup host) {
        hostRef = new WeakReference<>(host);
        mRequestUpdate = X.method(host.getClass(), "requestChildrenUpdate");
        hookTouch(host);
        if (listening) return;
        listening = true;
        // A setting changed: lay out again now, not at SystemUI's next own reason to.
        Conf.onChange(() -> {
            ViewGroup h = hostRef != null ? hostRef.get() : null;
            if (h != null) requestUpdate(h);
        });
        // Locking closes the stack again, like iOS.
        try {
            Context app = host.getContext().getApplicationContext();
            (app != null ? app : host.getContext()).registerReceiver(new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent i) {
                    prog = 0f;
                    animAt = 0;
                }
            }, new IntentFilter(Intent.ACTION_SCREEN_OFF), Context.RECEIVER_NOT_EXPORTED);
        } catch (Throwable t) {
            Report.error("lock screen-off listener", t);
        }
    }

    // ------------------------------------------------------------------ taps

    private static final Map<Class<?>, Boolean> TOUCH_HOOKED = new HashMap<>();
    private static MotionEvent swapped;
    private static int tap;                 // 0 none, 1 on the stack, 2 beside the opened list, 3 mid-flight
    private static float downX, downY;
    private static long downAt;

    private static void hookTouch(ViewGroup host) {
        if (TOUCH_HOOKED.put(host.getClass(), Boolean.TRUE) != null) return;
        X.Hook h = new X.Hook() {
            @Override
            public boolean skip(Object self) {
                return !live || hostRef == null || hostRef.get() != self;
            }

            @Override
            public void before(X.Call c) {
                if (c.args.length != 1 || !(c.args[0] instanceof MotionEvent)) return;
                MotionEvent other = onTouch((View) c.self, (MotionEvent) c.args[0]);
                if (other != null) {
                    c.args[0] = other;
                    swapped = other;
                }
            }

            @Override
            public void after(X.Call c) {
                if (swapped != null) {
                    swapped.recycle();
                    swapped = null;
                }
            }
        };
        int n = X.hookAllUp(host.getClass(), "dispatchTouchEvent", h);
        String how = host.getClass().getSimpleName() + ".dispatchTouchEvent";
        if (n == 0) {
            // The list has no dispatchTouchEvent of its own: the framework's, for this one view.
            try {
                if (X.hook(ViewGroup.class.getMethod("dispatchTouchEvent", MotionEvent.class), h)) {
                    n = 1;
                    how = "ViewGroup.dispatchTouchEvent";
                }
            } catch (Throwable t) {
                Report.error("lock touch hook", t);
            }
        }
        touchOk = n > 0;
        Report.put("lock.touch", touchOk ? how : "not hooked: the stack can't be opened by a tap, so it stays a list");
    }

    /**
     * A tap on the stack opens it; a tap beside the opened list closes it. Swipes pass through
     * untouched (unlock, dismiss): only the lift of a plain tap is turned into a cancel, so the
     * card under the finger doesn't open its app as well.
     */
    private static MotionEvent onTouch(View host, MotionEvent e) {
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN) {
            tap = 0;
            View top = topRef != null ? topRef.get() : null;
            if (top == null || top.getParent() != host) return null;
            float dp = host.getResources().getDisplayMetrics().density;
            float x = e.getX(), y = e.getY();
            if (animAt != 0) {
                tap = 3;
            } else if (prog < 0.5f) {
                if (y >= top.getY() && y <= top.getY() + topH && x >= top.getX() && x <= top.getX() + top.getWidth()) tap = 1;
            } else if (y < top.getY() - 16 * dp || y > listBottom + 16 * dp) {
                tap = 2;
            }
            downX = x;
            downY = y;
            downAt = e.getEventTime();
            return null;
        }
        if (tap == 0) return null;
        if (a == MotionEvent.ACTION_MOVE) {
            float slop = ViewConfiguration.get(host.getContext()).getScaledTouchSlop();
            if (Math.hypot(e.getX() - downX, e.getY() - downY) > slop) tap = 0;
            return null;
        }
        if (a == MotionEvent.ACTION_UP) {
            int t = tap;
            tap = 0;
            if (e.getEventTime() - downAt > 350) return null;      // a long press is HyperOS's
            if (t == 2) {
                Report.event("lock: tap beside the list, stack closes");
                open(false);
                return null;
            }
            if (t == 1) {
                Report.event("lock: tap on the stack, it opens");
                open(true);
            }
            MotionEvent cancel = MotionEvent.obtain(e);
            cancel.setAction(MotionEvent.ACTION_CANCEL);
            return cancel;
        }
        if (a == MotionEvent.ACTION_CANCEL) tap = 0;
        return null;
    }

    // ------------------------------------------------------------------ looking things up

    /** One number of a row's target: getter and setter where the ROM has them (Android 14+), else the field. */
    private static final class Num {
        private Method get, set;
        private Field f;

        static Num of(Class<?> k, String name) {
            Num n = new Num();
            n.get = X.method(k, "get" + name);
            n.set = X.method(k, "set" + name, float.class);
            if (n.get == null || n.set == null || n.get.getReturnType() != float.class) {
                n.get = n.set = null;
                n.f = X.field(k, "m" + name);
                if (n.f == null) n.f = X.field(k, Character.toLowerCase(name.charAt(0)) + name.substring(1));
                if (n.f != null && n.f.getType() != float.class) n.f = null;
            }
            return n;
        }

        boolean ok() {
            return set != null || f != null;
        }

        String how() {
            return set != null ? set.getName() : f != null ? f.getName() : "missing";
        }

        float get(Object o) throws Exception {
            return set != null ? (Float) get.invoke(o) : f.getFloat(o);
        }

        void set(Object o, float v) throws Exception {
            if (set != null) set.invoke(o, v);
            else f.setFloat(o, v);
        }
    }

    /** What we read and write in a row's target state. */
    private static final class Api {
        Num y, alpha;
        Field height, hidden, gone;
    }

    private static final Map<Class<?>, Api> APIS = new HashMap<>();

    private static Api apiOf(Class<?> k) {
        Api a = APIS.get(k);
        if (a != null || APIS.containsKey(k)) return a;
        a = new Api();
        a.y = Num.of(k, "YTranslation");
        a.alpha = Num.of(k, "Alpha");
        a.height = typed(X.field(k, "height"), int.class);
        a.hidden = typed(X.field(k, "hidden"), boolean.class);
        a.gone = typed(X.field(k, "gone"), boolean.class);
        Report.put("lock.state_api", k.getSimpleName() + ": place " + a.y.how() + ", alpha " + a.alpha.how()
                + ", height " + (a.height != null ? "ok" : "missing") + ", hidden " + (a.hidden != null ? "ok" : "missing"));
        if (!a.y.ok() || !a.alpha.ok()) {
            // What this ROM's state does have, so the right names can go in.
            try {
                StringBuilder b = new StringBuilder();
                for (Class<?> c = k; c != null && c != Object.class && b.length() < 360; c = c.getSuperclass()) {
                    for (Field f : c.getDeclaredFields()) {
                        if (f.getType() == float.class || f.getType() == int.class || f.getType() == boolean.class) {
                            b.append(f.getName()).append(' ');
                        }
                    }
                }
                Report.put("lock.state_fields", b.toString());
            } catch (Throwable t) {
                Report.put("lock.state_fields", String.valueOf(t));
            }
            a = null;
        }
        APIS.put(k, a);
        return a;
    }

    private static Field typed(Field f, Class<?> type) {
        return f != null && f.getType() == type ? f : null;
    }

    private static boolean flag(Field f, Object o) throws IllegalAccessException {
        return f != null && f.getBoolean(o);
    }

    private static final Map<Class<?>, Object> STATE_GETTER = new HashMap<>();

    /** A child's target state object (ExpandableView.getViewState), or null when it has none. */
    private static Object stateOf(View ch) {
        Class<?> k = ch.getClass();
        Object g = STATE_GETTER.get(k);
        if (g == null) {
            Method m = X.method(k, "getViewState");
            Field f = m == null ? X.field(k, "mViewState") : null;
            g = m != null ? m : f != null ? f : Boolean.FALSE;
            STATE_GETTER.put(k, g);
        }
        try {
            if (g instanceof Method) return ((Method) g).invoke(ch);
            if (g instanceof Field) return ((Field) g).get(ch);
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static final Map<Class<?>, Boolean> ROW_CLASS = new HashMap<>();

    private static boolean isRow(View v) {
        Class<?> k = v.getClass();
        Boolean is = ROW_CLASS.get(k);
        if (is == null) {
            is = false;
            for (Class<?> c = k; c != null && !is && c != View.class; c = c.getSuperclass()) {
                is = c.getName().endsWith("ExpandableNotificationRow");
            }
            ROW_CLASS.put(k, is);
        }
        return is;
    }

    private static final Map<Class<?>, Boolean> LIST_CLASS = new HashMap<>();

    /** The notification list itself (NotificationStackScrollLayout or a ROM's own subclass). */
    private static boolean isList(View v) {
        Class<?> k = v.getClass();
        Boolean is = LIST_CLASS.get(k);
        if (is == null) {
            is = false;
            for (Class<?> c = k; c != null && !is && c != View.class; c = c.getSuperclass()) {
                is = c.getName().contains("StackScroll");
            }
            LIST_CLASS.put(k, is);
            if (!is) Report.put("lock.layout_host", "not the notification list: " + k.getName());
        }
        return is;
    }

    private static final Map<Class<?>, Field> HOST_FIELD = new HashMap<>();

    /** The list view an algorithm lays out (AOSP: mHostView). */
    private static ViewGroup hostOf(Object algo) throws IllegalAccessException {
        if (algo == null) return null;
        Class<?> k = algo.getClass();
        Field f = HOST_FIELD.get(k);
        if (f == null && !HOST_FIELD.containsKey(k)) {
            f = X.field(k, "mHostView");
            if (f != null && !ViewGroup.class.isAssignableFrom(f.getType())) f = null;
            for (Class<?> c = k; c != null && f == null && c != Object.class; c = c.getSuperclass()) {
                for (Field x : c.getDeclaredFields()) {
                    if (!ViewGroup.class.isAssignableFrom(x.getType())) continue;
                    x.setAccessible(true);
                    f = x;
                    break;
                }
            }
            HOST_FIELD.put(k, f);
            if (f == null) Report.put("lock.layout_host", "no list view in " + k.getName());
        }
        Object o = f != null ? f.get(algo) : null;
        return o instanceof ViewGroup ? (ViewGroup) o : null;
    }

    // Lock screen or shade? (The shade pulled down over the lock screen is not the lock screen.)
    private static Object kgHow;
    private static boolean kgOnHost;

    private static boolean onLockScreen(Object ambient, View host) throws Exception {
        if (kgHow == null) resolveLockState(ambient, host);
        Object target = kgOnHost ? host : ambient;
        if (target == null) return false;
        if (kgHow instanceof Method) return Boolean.TRUE.equals(((Method) kgHow).invoke(target));
        if (kgHow instanceof Field) return ((Field) kgHow).getInt(target) == 1;    // StatusBarState.KEYGUARD
        return false;
    }

    private static void resolveLockState(Object ambient, View host) {
        Object[] targets = {ambient, host};
        for (int i = 0; i < 2 && kgHow == null; i++) {
            Object t = targets[i];
            if (t == null) continue;
            for (String name : new String[]{"isOnKeyguard", "onKeyguard"}) {
                Method m = X.method(t.getClass(), name);
                if (m != null && m.getReturnType() == boolean.class) {
                    kgHow = m;
                    break;
                }
            }
            if (kgHow == null) {
                Field f = typed(X.field(t.getClass(), "mStatusBarState"), int.class);
                if (f != null) kgHow = f;
            }
            if (kgHow != null) kgOnHost = i == 1;
        }
        if (kgHow == null) {
            kgHow = Boolean.FALSE;
            Report.put("lock.state", "can't tell the lock screen from the shade ("
                    + (ambient != null ? ambient.getClass().getName() : "no state") + "): layout left alone");
        } else {
            Report.put("lock.state", (kgOnHost ? "list." : "state.")
                    + (kgHow instanceof Method ? ((Method) kgHow).getName() : ((Field) kgHow).getName()));
        }
    }

    // ------------------------------------------------------------------ corner buttons
    //
    // HyperOS keeps the two buttons in KeyguardBottomAreaInjector (mLeftButton, mRightButton,
    // or just the boxes around them). The methods that refresh them are named differently from
    // ROM to ROM (this HyperOS 3 has no updateLeftIcon), so no one method is relied on: the
    // injector object is caught when it is created, and its fields are read a few times
    // afterwards (they are filled in when the lock screen is built), again whenever the screen
    // turns on, whenever the lock screen lays out, and after whichever known refresh methods
    // this ROM does have. If the fields stay empty, the bottom corners of the lock screen are
    // searched for the buttons themselves, and what is there is written to Diagnostics.

    private static final android.os.Handler MAIN = new android.os.Handler(android.os.Looper.getMainLooper());
    private static WeakReference<Object> areaRef, algoRef;
    private static Field fLeft, fRight, fLeftBox, fRightBox, fAreaView;
    private static boolean contextDone;
    private static WeakReference<View> leftRef, rightRef;
    private static int scans;
    private static long buttonsCheckedAt;
    private static boolean buttonReported;

    // Newer HyperOS (2.0.200 and later, 3) moved the two buttons out of System UI itself, into
    // the plugin of the always-on display (package com.miui.aod, loaded into System UI): its
    // ShortcutViewLayoutController holds them as shortcutViewLeft / shortcutViewRight and
    // refreshes them in updateShortcutView. KeyguardBottomAreaInjector is still there on those
    // builds, with its button fields empty - which is all the earlier builds of HyperLumen saw.
    // (Names as the HyperCeiler project uses them for the same buttons.)
    private static final String SHORTCUTS = "com.miui.keyguard.shortcuts.controller.ShortcutViewLayoutController";
    private static final java.util.Set<Class<?>> SHORTCUT_CLASSES = new java.util.HashSet<>();
    private static WeakReference<Object> shortcutsRef;
    private static Field fShortLeft, fShortRight;

    /** From the class loader watcher: cl is a plugin System UI has just loaded. Any thread. */
    static synchronized void plugin(ClassLoader cl) {
        Class<?> k = X.cls(SHORTCUTS, cl);
        if (k == null || !SHORTCUT_CLASSES.add(k)) return;
        fShortLeft = X.field(k, "shortcutViewLeft");
        fShortRight = X.field(k, "shortcutViewRight");
        X.Hook seen = new X.Hook() {
            @Override
            public boolean skip(Object self) {
                return X.offMain();
            }

            @Override
            public void after(X.Call c) {
                if (c.self == null) return;
                if (shortcutsRef == null || shortcutsRef.get() != c.self) shortcutsRef = new WeakReference<>(c.self);
                if (buttonsWanted()) checkButtons();        // (once a second at most, and only while one is missing)
            }
        };
        int refresh = 0, ctors = 0;
        // Every moment the controller touches its buttons is one to look at them.
        try {
            for (Method m : k.getDeclaredMethods()) {
                String n = m.getName();
                if (n.indexOf('$') >= 0 || !(n.startsWith("update") || n.startsWith("init") || n.startsWith("on"))) continue;
                if (refresh < 12 && X.hook(m, seen)) refresh++;
            }
        } catch (Throwable t) {
            Report.error("lock shortcut methods", t);
        }
        try {
            ctors = X.hookCtors(k, new X.Hook() {
                @Override
                public void after(X.Call c) {
                    shortcutsRef = new WeakReference<>(c.self);
                    for (long delay : new long[]{500, 2000, 6000}) MAIN.postDelayed(LockHook::checkButtons, delay);
                }
            });
        } catch (Throwable t) {
            Report.error("lock shortcut constructors", t);
        }
        Report.put("lock.shortcuts", "in the always-on display's plugin: left " + (fShortLeft != null) + ", right "
                + (fShortRight != null) + "; " + ctors + " constructor and " + refresh + " refresh hook(s)");
    }

    private static void buttons(ClassLoader cl) {
        Class<?> area = X.cls(BOTTOM_AREA, cl);
        if (area == null) {
            Report.put("lock.buttons", "bottom area class not found: will search the lock screen's corners");
            return;
        }
        fLeft = X.field(area, "mLeftButton");
        fRight = X.field(area, "mRightButton");
        // The boxes the buttons sit in, for a ROM that keeps only those.
        fLeftBox = X.field(area, "mLeftAffordanceViewLayout");
        fAreaView = X.field(area, "mKeyguardBottomAreaView");
        fRightBox = X.field(area, "mRightAffordanceViewLayout");
        // What the class is made of on this ROM, for when a name has to change.
        StringBuilder views = new StringBuilder(), methods = new StringBuilder();
        try {
            for (Field f : area.getDeclaredFields()) {
                try {
                    if (View.class.isAssignableFrom(f.getType())) views.append(f.getName()).append(' ');
                } catch (Throwable ignored) {
                    // A field of a type this ROM doesn't ship.
                }
            }
        } catch (Throwable t) {
            views.append(t);
        }
        try {
            for (Method m : area.getDeclaredMethods()) {
                String n = m.getName();
                if (n.indexOf('$') >= 0 || methods.indexOf(" " + n + " ") >= 0) continue;
                methods.append(' ').append(n).append(' ');
            }
        } catch (Throwable t) {
            methods.append(t);
        }
        Report.put("lock.area_views", views.toString().trim());
        String all = methods.toString().replace("  ", " ").trim();
        for (int i = 0, part = 1; i < all.length() && part <= 3; i += 380, part++) {
            Report.put("lock.area_methods" + part, all.substring(i, Math.min(all.length(), i + 380)));
        }
        int ctors = 0;
        try {
            ctors = X.hookCtors(area, new X.Hook() {
                @Override
                public void after(X.Call c) {
                    areaRef = new WeakReference<>(c.self);
                    // The buttons are made a little later, with the lock screen's views.
                    for (long delay : new long[]{1000, 3000, 8000, 20000}) MAIN.postDelayed(LockHook::checkButtons, delay);
                }
            });
        } catch (Throwable t) {
            Report.error("lock bottom area constructors", t);
        }
        // Whichever of the refresh methods this ROM has: each is one more moment to look.
        X.Hook refreshed = new X.Hook() {
            @Override
            public boolean skip(Object self) {
                return !Conf.master || !Conf.lockButtons || X.offMain();
            }

            @Override
            public void after(X.Call c) {
                if (c.self != null && (areaRef == null || areaRef.get() != c.self)) areaRef = new WeakReference<>(c.self);
                if (buttonsWanted()) checkButtons();
            }
        };
        int refresh = 0;
        for (String name : new String[]{"updateIcons", "updateLeftIcon", "updateRightIcon",
                "updateLeftAffordanceViewLayoutVisibility", "updateRightAffordanceViewLayoutVisibility",
                "startButtonLayoutAnimate"}) {
            refresh += X.hookAll(area, name, refreshed);
        }
        Report.put("lock.buttons", "waiting for the lock screen (fields " + (fLeft != null ? "left " : "")
                + (fRight != null ? "right " : "") + (fLeftBox != null ? "left-box " : "") + (fRightBox != null ? "right-box " : "")
                + "; " + ctors + " constructor and " + refresh + " refresh hook(s))");
    }

    /** From Entry, with SystemUI's context: look again each time the screen comes on. */
    static void context(Context ctx) {
        if (contextDone || ctx == null) return;
        contextDone = true;
        try {
            ctx.registerReceiver(new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent i) {
                    MAIN.postDelayed(LockHook::checkButtons, 600);      // (it catches whatever it throws)
                }
            }, new IntentFilter(Intent.ACTION_SCREEN_ON), Context.RECEIVER_NOT_EXPORTED);
        } catch (Throwable t) {
            Report.error("lock screen-on listener", t);
        }
        Conf.onChange(LockHook::checkButtons);
    }

    private static boolean buttonsWanted() {
        if (!Conf.master || !Conf.lockButtons) return false;
        if (alive(leftRef) && alive(rightRef)) return false;
        long now = SystemClock.uptimeMillis();
        if (now - buttonsCheckedAt < 1000) return false;
        buttonsCheckedAt = now;
        return true;
    }

    private static boolean alive(WeakReference<View> r) {
        View v = r != null ? r.get() : null;
        return v != null && v.isAttachedToWindow();
    }

    /** Main thread. Puts glass on whichever of the two buttons exists by now. */
    static void checkButtons() {
        if (!Conf.master || !Conf.lockButtons) return;
        try {
            // Newer HyperOS: the always-on display plugin's controller has them.
            Object shortcuts = shortcutsRef != null ? shortcutsRef.get() : null;
            String from = "the bottom area's fields";
            if (shortcuts != null) {
                View l = glassButton(fShortLeft, null, shortcuts), r = glassButton(fShortRight, null, shortcuts);
                if (l != null) leftRef = new WeakReference<>(l);
                if (r != null) rightRef = new WeakReference<>(r);
                if (l != null || r != null) from = "the always-on display plugin";
            }
            Object area = areaRef != null ? areaRef.get() : null;
            if (area != null && (!alive(leftRef) || !alive(rightRef))) {
                View l = glassButton(fLeft, fLeftBox, area), r = glassButton(fRight, fRightBox, area);
                if (l != null && !alive(leftRef)) leftRef = new WeakReference<>(l);
                if (r != null && !alive(rightRef)) rightRef = new WeakReference<>(r);
            }
            int have = (alive(leftRef) ? 1 : 0) + (alive(rightRef) ? 1 : 0);
            if (have > 0) {
                Report.put("lock.buttons", "glass on " + have + " button(s), from " + from);
                return;
            }
            // Why not: what each field holds right now.
            if (Report.on()) {
                Report.put("lock.button_fields", (area == null ? "no bottom area object caught yet"
                        : "left " + state(fLeft, area) + "; right " + state(fRight, area) + "; left box " + state(fLeftBox, area)
                        + "; area view " + state(fAreaView, area))
                        + (shortcuts == null ? (SHORTCUT_CLASSES.isEmpty() ? "; no shortcut plugin seen" : "; shortcut plugin loaded, no controller made yet")
                        : "; plugin left " + state(fShortLeft, shortcuts) + ", plugin right " + state(fShortRight, shortcuts)));
            }
            corners(area);
        } catch (Throwable t) {
            Report.error("lock buttons", t);
        }
    }

    private static String state(Field f, Object area) {
        try {
            Object o = f != null ? f.get(area) : null;
            if (f == null) return "no field";
            if (!(o instanceof View)) return "empty";
            View v = (View) o;
            float dp = v.getResources().getDisplayMetrics().density;
            return v.getClass().getSimpleName() + " " + Math.round(v.getWidth() / dp) + "x" + Math.round(v.getHeight() / dp)
                    + (v.isAttachedToWindow() ? "" : " detached") + (v.isShown() ? "" : " hidden");
        } catch (Throwable t) {
            return String.valueOf(t);
        }
    }

    private static final java.util.Set<View> WAITING = java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());

    /** A button not laid out yet: look again as soon as it is. */
    private static void whenLaidOut(View v) {
        if (!WAITING.add(v)) return;
        v.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View x, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                if (r - l <= 0) return;
                x.removeOnLayoutChangeListener(this);
                WAITING.remove(x);
                x.post(LockHook::checkButtons);
            }
        });
    }

    private static View glassButton(Field f, Field box, Object area) throws IllegalAccessException {
        Object o = f != null ? f.get(area) : null;
        Object b = box != null ? box.get(area) : null;
        // No button field (or it is empty): the picture inside the button's box.
        if (!(o instanceof View)) o = b instanceof View ? firstImage((View) b, 0) : null;
        if (!(o instanceof View)) return null;
        View v = (View) o;
        if (v.getWidth() <= 0) {                     // not laid out yet: look again when it is
            whenLaidOut(v);
            return null;
        }
        float dp = v.getResources().getDisplayMetrics().density;
        if (Math.min(v.getWidth(), v.getHeight()) < 44 * dp) {
            // An icon smaller than the circle: the glass goes on the box around it.
            View p = b instanceof View ? (View) b : v.getParent() instanceof View ? (View) v.getParent() : null;
            if (p != null && Math.min(p.getWidth(), p.getHeight()) >= 44 * dp
                    && Math.max(p.getWidth(), p.getHeight()) <= 160 * dp) v = p;
        }
        Highlight.attachOnce(v, Highlight.LOCK);
        if (!buttonReported && v.getWidth() > 0) {
            buttonReported = true;
            Report.put("lock.button", describe(v));
            Report.event("lock: glass on the corner buttons");
        }
        return v;
    }

    private static View firstImage(View v, int depth) {
        if (v instanceof android.widget.ImageView) return v;
        if (v instanceof ViewGroup && depth < 3) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View f = firstImage(g.getChildAt(i), depth + 1);
                if (f != null) return f;
            }
        }
        return null;
    }

    private static String describe(View v) {
        float dp = v.getResources().getDisplayMetrics().density;
        String id = Probe.idName(v);
        return v.getClass().getSimpleName() + (id != null ? "#" + id : "") + " " + Math.round(v.getWidth() / dp) + "x"
                + Math.round(v.getHeight() / dp) + "dp, bg "
                + (v.getBackground() != null ? v.getBackground().getClass().getSimpleName() : "none")
                + ", in " + (v.getParent() != null ? v.getParent().getClass().getSimpleName() : "?");
    }

    /**
     * The fields gave nothing: look at the lock screen itself. Small views in its bottom corners
     * are written to Diagnostics, and the ones that are recognisably the buttons get the glass.
     * Only on the lock screen, and only a few times (it walks the whole window).
     */
    private static void corners(Object area) throws IllegalAccessException {
        if (scans >= 4) return;
        // The bottom area's own view first: the whole lock screen window is too big to walk.
        Object av = area != null && fAreaView != null ? fAreaView.get(area) : null;
        if (av instanceof View && ((View) av).isAttachedToWindow() && ((View) av).getWidth() > 0) {
            View root = ((View) av).getRootView();
            scans++;
            float dp = root.getResources().getDisplayMetrics().density;
            StringBuilder seen = new StringBuilder();
            int[] count = {0, 0};
            corner(root, (View) av, null, dp, 0, count, seen);
            Report.put("lock.corner_views", "in the bottom area: " + (seen.length() > 0 ? seen.toString().trim() : "nothing small"));
            if (count[1] > 0) {
                Report.put("lock.buttons", "glass on " + count[1] + " button(s), found in the bottom area's view");
                return;
            }
        }
        Object algo = algoRef != null ? algoRef.get() : null;
        ViewGroup list = hostRef != null ? hostRef.get() : null;
        if (list == null && algo != null) list = hostOf(algo);
        if (list == null || !list.isAttachedToWindow() || !Backdrop.onKeyguard(list)) return;
        View root = list.getRootView();
        if (root.getWidth() <= 0 || !root.isShown()) return;
        scans++;
        float dp = root.getResources().getDisplayMetrics().density;
        StringBuilder seen = new StringBuilder();
        int[] count = {0, 0};
        corner(root, root, list, dp, 0, count, seen);
        Report.put("lock.corner_views", seen.length() > 0 ? seen.toString().trim() : "nothing small in the bottom corners");
        Report.put("lock.buttons", count[1] > 0 ? "glass on " + count[1] + " button(s), found in the lock screen's corners"
                : "not found yet (fields empty; corner search " + scans + "/4, see lock.corner_views)");
    }

    private static final int[] AT = new int[2];

    private static void corner(View root, View v, View list, float dp, int depth, int[] count, StringBuilder seen) {
        if (depth > 24 || ++count[0] > 8000 || v == list || v.getVisibility() != View.VISIBLE) return;
        if (v instanceof ViewGroup && ((ViewGroup) v).getChildCount() > 0) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) corner(root, g.getChildAt(i), list, dp, depth + 1, count, seen);
            return;
        }
        int w = v.getWidth(), h = v.getHeight();
        if (w < 20 * dp || h < 20 * dp || w > 150 * dp || h > 150 * dp) return;
        v.getLocationInWindow(AT);
        float cx = (AT[0] + w / 2f) / root.getWidth(), cy = (AT[1] + h / 2f) / root.getHeight();
        if (cy < 0.84f || (cx > 0.3f && cx < 0.7f)) return;
        String id = Probe.idName(v);
        String what = (v.getClass().getName() + " " + id).toLowerCase(java.util.Locale.ROOT);
        boolean button = v instanceof android.widget.ImageView && (what.contains("affordance") || what.contains("left")
                || what.contains("right") || what.contains("start") || what.contains("end") || what.contains("camera")
                || what.contains("flash") || what.contains("torch") || what.contains("shortcut"));
        if (seen.length() < 360) {
            seen.append(v.getClass().getSimpleName()).append(id != null ? "#" + id : "").append(' ')
                    .append(Math.round(w / dp)).append('x').append(Math.round(h / dp)).append('@')
                    .append(Math.round(cx * 100)).append(',').append(Math.round(cy * 100)).append("% a")
                    .append(Math.round(v.getAlpha() * 100)).append(button ? " *" : "").append("; ");
        }
        if (!button) return;
        // An icon smaller than the circle: the glass goes on the box around it, when that is small too.
        View target = v;
        if (Math.min(w, h) < 44 * dp && v.getParent() instanceof View) {
            View p = (View) v.getParent();
            if (p.getWidth() <= 150 * dp && p.getHeight() <= 150 * dp && Math.min(p.getWidth(), p.getHeight()) >= 44 * dp) target = p;
        }
        Highlight.attachOnce(target, Highlight.LOCK);
        if (cx < 0.5f) leftRef = new WeakReference<>(target);
        else rightRef = new WeakReference<>(target);
        count[1]++;
    }

    private LockHook() {
    }
}
