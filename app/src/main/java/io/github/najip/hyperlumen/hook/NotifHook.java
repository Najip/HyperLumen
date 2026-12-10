package io.github.najip.hyperlumen.hook;

import android.content.pm.ApplicationInfo;
import android.graphics.Canvas;
import android.view.View;

import org.luckypray.dexkit.query.matchers.ClassMatcher;
import org.luckypray.dexkit.query.matchers.MethodMatcher;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Highlight rim on notification cards: notification shade, heads-up and lock screen
 * (they all draw their card in NotificationBackgroundView).
 *
 * We draw right after HyperOS draws the card, using the card's real bounds (it is shorter than
 * the view while it expands or clips) and its own corner radii, so grouped notifications keep
 * their small inner corners. No screen capture: this stays cheap even with a long list.
 */
final class NotifHook {
    private static final String BG = "com.android.systemui.statusbar.notification.row.NotificationBackgroundView";

    private static Field fActualHeight, fActualWidth, fClipTop, fClipBottom, fBackgroundTop, fRadii;
    private static final Map<View, Rim> RIMS = new WeakHashMap<>();
    private static int fails;

    static void install(ClassLoader cl, ApplicationInfo ai) {
        // If the class moved, find it by its fields (they are what we read anyway).
        Class<?> bg = Find.cls(cl, ai != null ? ai.sourceDir : null, BG, "notif.bg", () -> ClassMatcher.create()
                .addFieldForName("mActualHeight")
                .addFieldForName("mBackgroundTop")
                .addFieldForName("mClipTopAmount")
                .addMethod(MethodMatcher.create().name("onDraw")));
        if (bg == null) {
            Report.put("notif", "class not found");
            return;
        }
        fActualHeight = X.field(bg, "mActualHeight");
        fActualWidth = X.field(bg, "mActualWidth");
        fClipTop = X.field(bg, "mClipTopAmount");
        fClipBottom = X.field(bg, "mClipBottomAmount");
        fBackgroundTop = X.field(bg, "mBackgroundTop");
        fRadii = X.field(bg, "mCornerRadii");
        int n = X.hookAll(bg, "onDraw", new X.Hook() {
            @Override
            public boolean skip(Object self) {
                return !Conf.master || !Conf.notif || fails > 5;
            }

            // Separate cards: where our glass replaces HyperOS's own background (the notifications
            // of an opened group, each a card of its own) or nothing is drawn at all (the opened
            // group's own card behind them), HyperOS's background is left out.
            @Override
            public void before(X.Call c) {
                roleView = null;
                if (c.args.length != 1 || !(c.args[0] instanceof Canvas)) return;
                View v = (View) c.self;
                if (systemGlass(v)) return;         // HyperOS 4's own card: left exactly as it is
                if (!cards()) return;
                int role = role(v);
                // Worked out once for this draw: the card's own drawing comes next, then ours
                // (after), which needs the same answer. It is several calls by reflection.
                roleView = v;
                roleNow = role;
                if ((role == CHILD_OPEN || role == GROUP_OPEN || role == GROUP_CLOSED) && Backdrop.ready(v)) c.setResult(null);
                // The top card of the lock screen's stack: its card is ours too (it ends above
                // the edges of the cards under it).
                else if (role == SINGLE && lockEdges(v) > 0 && Backdrop.ready(v)) c.setResult(null);
            }

            @Override
            public void after(X.Call c) {
                if (c.args.length != 1 || !(c.args[0] instanceof Canvas)) return;
                try {
                    draw((View) c.self, (Canvas) c.args[0]);
                    fails = 0;
                } catch (Throwable t) {
                    fails++;
                    Report.error("notif draw", t);
                }
            }
        });
        Report.put("notif", n > 0 ? "hooked " + bg.getName() : "onDraw not found");
        if (n > 0) collapseByDefault(cl);
        Report.put("notif.fields", (fActualHeight != null) + "," + (fBackgroundTop != null) + "," + (fRadii != null));
        hookShadeOpening(cl);
        Conf.onChange(() -> {
            for (View v : RIMS.keySet()) if (v != null) v.invalidate();
        });
    }

    /** A notification card's background seen in v's window (drawn there at least once), or null. */
    static View anyCard(View v) {
        View root = v.getRootView();
        for (View bg : RIMS.keySet()) {
            if (bg != null && bg.isAttachedToWindow() && bg.getRootView() == root) return bg;
        }
        return null;
    }

    private static float lastExpand;

    /**
     * The notification shade starts being pulled down (HyperOS's own controller: expand height
     * leaves 0; AOSP's expansion fraction as a fallback): take the glass picture now, while
     * the shade is still invisible.
     */
    private static void hookShadeOpening(ClassLoader cl) {
        int n = 0;
        Class<?> npec = X.cls("com.android.systemui.shade.NotificationPanelExpandController", cl);
        if (npec != null) {
            for (java.lang.reflect.Method m : npec.getDeclaredMethods()) {
                Class<?>[] pt = m.getParameterTypes();
                if (!m.getName().equals("notifyExpandHeightChanged") || pt.length < 1 || pt[0] != float.class) continue;
                if (X.hook(m, opening(0.5f))) n++;          // height in px
            }
        }
        if (n == 0) {
            Class<?> sesm = X.cls("com.android.systemui.shade.ShadeExpansionStateManager", cl);
            if (sesm != null) {
                for (java.lang.reflect.Method m : sesm.getDeclaredMethods()) {
                    Class<?>[] pt = m.getParameterTypes();
                    if (!m.getName().equals("onPanelExpansionChanged") || pt.length < 1 || pt[0] != float.class) continue;
                    if (X.hook(m, opening(0.001f))) n++;   // fraction 0..1
                }
            }
        }
        Report.put("notif.open_hook", n > 0 ? "ok" : "not found");
    }

    private static X.Hook opening(final float closed) {
        return new X.Hook() {
            @Override
            public void before(X.Call c) {
                float now = (Float) c.args[0];
                if (lastExpand <= closed && now > closed) Backdrop.panelOpening(null);
                boolean wasOpen = Backdrop.shadeOpen;
                Backdrop.shadeOpen = now > closed;
                // Live glass: the shade just finished opening, start refreshing from here.
                if (!wasOpen && Backdrop.shadeOpen) {
                    Backdrop.liveKick();
                    if (!X.offMain()) {
                        ClearHook.shadeOpened();        // its clear button, if not found yet
                        HideHook.shadeOpened();         // its carrier name, if that is to be hidden
                    }
                }
                lastExpand = now;
            }
        };
    }

    /** A card has been found to have HyperOS's own glass (it then holds for all of them). */
    private static boolean systemGlassSeen;

    /** HyperOS 4 draws this card as glass itself (the card's view, its row, or what they sit in). */
    private static boolean systemGlass(View bg) {
        if (!NativeGlass.active() || !NativeGlass.covers(bg)) return false;
        systemGlassSeen = true;
        return true;
    }

    /** For LockHook: notification cards are HyperOS's own glass here, so none of ours is drawn on them. */
    static boolean systemGlassCards() {
        return systemGlassSeen && NativeGlass.active();
    }

    private static void draw(View v, Canvas c) throws Exception {
        if (systemGlass(v)) return;
        float dp = v.getResources().getDisplayMetrics().density;
        int actual = intOf(fActualHeight, v, v.getHeight());
        if (actual <= 0) actual = v.getHeight();
        int top = Math.max(intOf(fBackgroundTop, v, 0), intOf(fClipTop, v, 0));
        int bottom = actual - Math.max(0, intOf(fClipBottom, v, 0));
        int aw = intOf(fActualWidth, v, -1);
        float w = aw > 0 ? Math.min(aw, v.getWidth()) : v.getWidth();
        if (w <= 0 || bottom - top < 24 * dp) return;

        float rt = 16 * dp, rb = 16 * dp;
        if (fRadii != null) {
            float[] rr = (float[]) fRadii.get(v);
            if (rr != null && rr.length >= 8) {
                rt = rr[0];
                rb = rr[4];
            }
        }
        Rim rim = RIMS.get(v);
        if (rim == null) {
            rim = new Rim();
            RIMS.put(v, rim);
        }
        int tier = Conf.tier;
        float k = Conf.notifK;
        // Liquid glass over HyperOS's card (the text is in other views, above this one). It has
        // its own lit edge, so no extra rim then.
        // A group is one glass card: the notifications inside draw plain glass (no edge of their
        // own, which made stacked lines) and a soft separator at their top.
        GlassLayer g = GlassLayer.of(v);
        g.text = true;          // a notification is text on glass: the frosted, adaptive kind
        g.edgeScale = 1f;
        if (cards()) {
            int role = roleView == v ? roleNow : role(v);
            roleView = null;
            // Diagnostics: what the shade is made of. "closed group card" staying 0 while groups
            // are on screen means this ROM keeps groups expanded, so the stack never has a turn.
            // (Counted on every draw, put into words every few seconds at most.)
            ROLES[role + 1]++;
            long now = android.os.SystemClock.uptimeMillis();
            if (now - rolesSaidAt > 4000 && Report.on()) {
                rolesSaidAt = now;
                Report.put("notif.roles", "unknown " + ROLES[0] + ", single " + ROLES[1] + ", in closed group "
                        + ROLES[2] + ", in open group " + ROLES[3] + ", open group card " + ROLES[4]
                        + ", closed group card " + ROLES[5]);
            }
            if (role != GROUP_CLOSED) STACK_AT.remove(v);      // next collapse eases in again
            // A closed group is one card: the lines inside it get nothing of their own. An opened
            // group's own card disappears: its notifications are the cards now.
            if (role == CHILD_CLOSED || role == GROUP_OPEN) return;
            if (role == CHILD_OPEN) {
                // Its own card, like one notification. The edge is softer than a single card's
                // and the air wider: stacked tightly, full-strength rims read as a bright line
                // between rows - the "ugly separator" this mode exists to remove.
                float gap = 5.5f * dp;
                float ct = top + gap, cb = bottom - gap;
                if (cb - ct < 24 * dp) return;
                float cr = Math.min(cardRadius > 0f ? cardRadius : 20 * dp, (cb - ct) / 2f);
                g.style = 0;
                g.edgeScale = 0.4f;     // quiet edges: side by side, bright ones read as lines
                if (g.draw(v, c, 0, ct, w, cb, cr, cr, k * 0.6f)) return;
                float childSheen = tier >= 1 ? k * (tier >= 2 ? 0.8f : 0.5f) : 0f;
                rim.draw(c, 0, ct, w, cb, cr, cr, Conf.strokeWidth * dp, Tilt.angle(Conf.angle),
                        k, childSheen, 0f, 0f, 0f, tier >= 1);
                return;
            }
            if (role == SINGLE && rt > 0f) cardRadius = rt;      // what a card's corners are on this ROM
            if (role == GROUP_CLOSED && Backdrop.ready(v) && stack(v, c, g, dp, top, bottom, w, rt, rb, k, 2, -1f)) return;
            // The lock screen's stack (LockHook): the newest card with the others' edges under it.
            int lock = role == SINGLE ? lockEdges(v) : 0;
            if (lock > 0 && Backdrop.ready(v) && stack(v, c, g, dp, top, bottom, w, rt, rb, k, lock, LockHook.amount())) return;
        }
        boolean child = inGroup(v);
        g.style = child ? 1 : 0;
        boolean glass = g.draw(v, c, 0, top, w, bottom, rt, rb, k);
        if (child) {
            // The group stays one glass card either way; only the line between them is optional.
            if (Conf.notifSeparator) separator(v, c, dp, top, w);
            return;
        }
        if (glass) return;
        float sheen = tier >= 1 ? k * (tier >= 2 ? 0.8f : 0.5f) : 0f;
        rim.draw(c, 0, top, w, bottom, rt, rb, Conf.strokeWidth * dp, Tilt.angle(Conf.angle),
                k, sheen, 0f, 0f, 0f, tier >= 1);
    }

    private static final android.graphics.Paint SEP = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
    private static float sepW;
    private static int sepColor;

    /** Thin line that fades out towards both ends, inset from the card's sides. */
    private static void separator(View v, Canvas c, float dp, float y, float w) {
        boolean night = (v.getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        int color = night ? 0x40FFFFFF : 0x26000000;
        float inset = 16 * dp;
        if (sepW != w || sepColor != color) {
            sepW = w;
            sepColor = color;
            SEP.setShader(new android.graphics.LinearGradient(inset, 0, w - inset, 0,
                    new int[]{color & 0x00FFFFFF, color, color, color & 0x00FFFFFF},
                    new float[]{0f, 0.2f, 0.8f, 1f}, android.graphics.Shader.TileMode.CLAMP));
            SEP.setStrokeWidth(Math.max(1f, 0.6f * dp));
        }
        float ly = y + SEP.getStrokeWidth() / 2f;
        c.drawLine(inset, ly, w - inset, ly, SEP);
    }

    // ------------------------------------------------------------------ groups as separate cards
    //
    // What a background view is: a single notification, one inside a group (closed or opened),
    // or an opened group's own card. HyperOS 3 on Android 16 doesn't have all of AOSP's row
    // methods, so each of the three questions has two ways to be answered:
    //   inside a group?   row.isChildInGroup(), else: an ancestor is a NotificationChildrenContainer
    //   a group itself?   row.isSummaryWithChildren(), else: row's field mIsSummaryWithChildren
    //   opened?           row.isGroupExpanded(), else: the children container's field mChildrenExpanded
    // UNKNOWN when one of them can't be answered on this ROM: then groups are drawn as one card.
    private static final int UNKNOWN = -1, SINGLE = 0, CHILD_CLOSED = 1, CHILD_OPEN = 2, GROUP_OPEN = 3, GROUP_CLOSED = 4;
    private static final Map<Class<?>, Object[]> ROW_API = new java.util.HashMap<>();
    private static final Map<Class<?>, Field> OPEN_FIELD = new java.util.HashMap<>();
    private static float cardRadius;
    private static boolean apiReported;
    private static final int[] ROLES = new int[6];
    private static long rolesSaidAt;
    /** The role worked out before the card's own drawing, for the same view's turn after it. */
    private static View roleView;
    private static int roleNow;
    /** When each closed group's stack started showing, for the ease-in (uptime ms). */
    private static final Map<View, Long> STACK_AT = new WeakHashMap<>();

    /**
     * iOS style: a group starts collapsed (the stack) until it is tapped open. SystemUI expands
     * some groups by itself (setSystemExpanded, e.g. the one at the top of the shade); with
     * separate cards on, that call is turned off for group tops, so only the user opens them.
     */
    private static void collapseByDefault(ClassLoader cl) {
        Class<?> row = X.cls("com.android.systemui.statusbar.notification.row.ExpandableNotificationRow", cl);
        if (row == null) {
            Report.put("notif.collapse", "row class not found");
            return;
        }
        int n = X.hookAllUp(row, "setSystemExpanded", new X.Hook() {
            @Override
            public void before(X.Call c) {
                if (!cards() || c.args.length == 0 || !(c.args[0] instanceof Boolean) || !(Boolean) c.args[0]) return;
                try {
                    if (isSummary(c.self)) c.args[0] = false;
                } catch (Throwable ignored) {
                }
            }
        });
        // Blocking setSystemExpanded was not enough on HyperOS 3: groups still opened by
        // themselves, so the expanding happens in the group expansion manager. There, everything
        // that is not the user's tap is turned away: a tap goes through toggleGroupExpansion (or
        // arrives marked as a user action), anything else asking to expand is refused and its
        // caller written to Diagnostics (notif.expand_path), so the exact door can be closed
        // (or a tap path let through) by name in the next build.
        // The tap on this ROM: row.toggleExpansionState (from the row's own click listener), which
        // calls the manager's setGroupExpanded directly - notif.expand_path showed it. Anything
        // that starts there is the user.
        X.hookAllUp(row, "toggleExpansionState", new X.Hook() {
            @Override
            public void before(X.Call c) {
                userToggle = android.os.SystemClock.uptimeMillis();
            }
        });
        int doors = 0;
        for (String name : new String[]{
                "com.android.systemui.statusbar.notification.collection.render.GroupExpansionManagerImpl",
                "com.android.systemui.statusbar.phone.NotificationGroupManagerLegacy",
                "com.android.systemui.statusbar.notification.NotificationGroupManagerLegacy"}) {
            Class<?> mgr = X.cls(name, cl);
            if (mgr == null) continue;
            X.hookAll(mgr, "toggleGroupExpansion", new X.Hook() {
                @Override
                public void before(X.Call c) {
                    userToggle = android.os.SystemClock.uptimeMillis();
                }
            });
            doors += X.hookAll(mgr, "setGroupExpanded", new X.Hook() {
                @Override
                public void before(X.Call c) {
                    if (!cards()) return;
                    // Only "expand" is filtered; collapsing is always fine.
                    int at = c.args.length - 1;
                    if (at < 0 || !(c.args[at] instanceof Boolean) || !(Boolean) c.args[at]) return;
                    if (android.os.SystemClock.uptimeMillis() - userToggle < 500) return;   // a tap
                    expandPath();
                    c.setResult(null);
                }
            });
        }
        Report.put("notif.collapse", (n > 0 ? "row on" : "row off") + ", manager doors " + doors);
    }

    private static volatile long userToggle = -10_000;
    private static boolean pathReported;

    /** Diagnostics, once: who tried to expand a group without a tap. */
    private static void expandPath() {
        if (pathReported) return;
        pathReported = true;
        StringBuilder b = new StringBuilder();
        StackTraceElement[] st = Thread.currentThread().getStackTrace();
        for (StackTraceElement e : st) {
            String cn = e.getClassName();
            if (cn.contains("hyperlumen") || cn.startsWith("java.lang") || cn.startsWith("de.robv")
                    || cn.startsWith("LSPHooker") || cn.contains("lsposed")) continue;
            b.append(cn.substring(cn.lastIndexOf('.') + 1)).append('.').append(e.getMethodName()).append("; ");
            if (b.length() > 320) break;
        }
        Report.put("notif.expand_path", b.toString());
    }

    /** Is this row a group's top (summary with children)? The same two ways as role(). */
    private static boolean isSummary(Object row) throws Exception {
        Class<?> k = row.getClass();
        Object[] api = ROW_API.get(k);
        if (api == null) {
            api = new Object[]{X.method(k, "isChildInGroup"), X.method(k, "isSummaryWithChildren"),
                    X.method(k, "isGroupExpanded"), X.field(k, "mIsSummaryWithChildren"), X.field(k, "mChildrenContainer")};
            ROW_API.put(k, api);
        }
        if (api[1] != null) return Boolean.TRUE.equals(((java.lang.reflect.Method) api[1]).invoke(row));
        if (api[3] != null) return ((Field) api[3]).getBoolean(row);
        return false;
    }

    /**
     * A closed group as a stack, like iOS: the group's card with the bottom edges of two more
     * cards showing under it, each a little narrower and fainter. Everything stays inside the
     * view (the card gives up 6 dp at the bottom for the two edges), so nothing depends on
     * whether HyperOS lets a notification draw outside its own bounds.
     */
    private static boolean stack(View v, Canvas c, GlassLayer g, float dp, float top, float bottom, float w,
                                 float rt, float rb, float k, int count, float amount) {
        // The first try used 3 dp steps and faint, rimless glass: it drew, but was invisible
        // over the dark shade. These edges are real cards - lit edge, shadow - like iOS's.
        if (bottom - top < 58 * dp || w < 120 * dp) return false;
        float p = 1f, eased = amount;
        if (amount < 0f) {
            // A group: the edges ease out over 200 ms when it collapses, instead of snapping in.
            // (The lock screen's stack says how far out they are itself, frame by frame.)
            long now = android.os.SystemClock.uptimeMillis();
            Long at = STACK_AT.get(v);
            if (at == null) {
                at = now;
                STACK_AT.put(v, at);
            }
            p = Math.min(1f, (now - at) / 200f);
            eased = 1f - (1f - p) * (1f - p);
        }
        float step = 5f * dp * eased;
        float cardBottom = bottom - count * step;
        if (step > 0.5f) {
            GlassLayer[] under = GlassLayer.extras(v);
            // Back to front. Only the bottom of each shows; it starts high enough to have its corners.
            float from = Math.max(top, cardBottom - 2f * rb - step);
            for (int i = count - 1; i >= 0; i--) {
                float inset = (i + 1) * 10f * dp;
                under[i].style = 0;             // a card of its own: lit edge and shadow included
                under[i].text = true;
                under[i].alpha = (i == 1 ? 0.55f : 0.8f) * eased;
                under[i].draw(v, c, inset, from, w - inset, cardBottom + (i + 1) * step, rb, rb, k * 0.8f);
            }
        }
        if (p < 1f) v.postInvalidateOnAnimation();
        g.style = 0;
        return g.draw(v, c, 0, top, w, cardBottom, rt, rb, k);
    }

    /** Card edges under this background's row on the lock screen (0 = not the stack's top). */
    private static int lockEdges(View bg) {
        Object row = bg.getParent();
        return row instanceof View ? LockHook.under((View) row) : 0;
    }

    /** Groups are drawn as separate cards (the setting, and glass is on: the cards are glass). */
    private static boolean cards() {
        return Conf.notifGroup == 0 && Conf.glassOn();
    }

    private static int role(View bg) {
        Object parent = bg.getParent();
        if (!(parent instanceof View)) return UNKNOWN;
        View row = (View) parent;
        Class<?> k = row.getClass();
        Object[] api = ROW_API.get(k);
        if (api == null) {
            // [0] isChildInGroup, [1] isSummaryWithChildren, [2] isGroupExpanded (methods, may be null),
            // [3] mIsSummaryWithChildren, [4] mChildrenContainer (fields, may be null)
            api = new Object[]{X.method(k, "isChildInGroup"), X.method(k, "isSummaryWithChildren"),
                    X.method(k, "isGroupExpanded"), X.field(k, "mIsSummaryWithChildren"), X.field(k, "mChildrenContainer")};
            ROW_API.put(k, api);
        }
        try {
            View container = childrenContainerAbove(row);
            boolean child = container != null
                    || (api[0] != null && Boolean.TRUE.equals(((java.lang.reflect.Method) api[0]).invoke(row)));
            Boolean summary = null;
            if (!child) {
                if (api[1] != null) summary = Boolean.TRUE.equals(((java.lang.reflect.Method) api[1]).invoke(row));
                else if (api[3] != null) summary = ((Field) api[3]).getBoolean(row);
                if (summary == null) {
                    report(k, "can't tell a group from a single notification");
                    return UNKNOWN;
                }
                if (!summary) return SINGLE;
                if (api[4] != null) {
                    Object cc = ((Field) api[4]).get(row);
                    if (cc instanceof View) container = (View) cc;
                }
            }
            Boolean open = null;
            if (api[2] != null) open = Boolean.TRUE.equals(((java.lang.reflect.Method) api[2]).invoke(row));
            else if (container != null) open = childrenExpanded(container);
            if (open == null) {
                report(k, "can't tell whether a group is opened");
                return UNKNOWN;
            }
            report(k, "ok");
            if (child) return open ? CHILD_OPEN : CHILD_CLOSED;
            return open ? GROUP_OPEN : GROUP_CLOSED;
        } catch (Throwable t) {
            Report.error("notif group state", t);
            return UNKNOWN;
        }
    }

    /** The NotificationChildrenContainer a row sits in (a notification inside a group), or null. */
    private static View childrenContainerAbove(View row) {
        int depth = 0;
        for (Object o = row.getParent(); o instanceof View && depth < 4; o = ((View) o).getParent(), depth++) {
            if (isChildrenContainer(o.getClass())) return (View) o;
        }
        return null;
    }

    /** The children container's own "opened" flag, or null when this ROM's class has none. */
    private static Boolean childrenExpanded(View container) throws IllegalAccessException {
        Class<?> k = container.getClass();
        Field f = OPEN_FIELD.get(k);
        if (f == null && !OPEN_FIELD.containsKey(k)) {
            f = X.field(k, "mChildrenExpanded");
            if (f != null && f.getType() != boolean.class) f = null;
            OPEN_FIELD.put(k, f);
        }
        return f != null ? (Boolean) f.getBoolean(container) : null;
    }

    private static boolean okReported;

    private static void report(Class<?> row, String what) {
        boolean ok = "ok".equals(what);
        if (ok ? okReported : apiReported) return;      // called on every draw: say it once
        if (ok) okReported = true;
        apiReported = true;
        Report.put("notif.group_api", what + " (" + row.getSimpleName() + ")");
        if ("ok".equals(what)) return;
        // What this ROM's row does have, so the right name can be added.
        try {
            StringBuilder b = new StringBuilder();
            for (Class<?> c = row; c != null && c != View.class && b.length() < 360; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    String n = f.getName();
                    if (f.getType() == boolean.class && (n.contains("Group") || n.contains("Summary")
                            || n.contains("Expand") || n.contains("Child"))) b.append(n).append(' ');
                }
            }
            Report.put("notif.group_fields", b.toString());
        } catch (Throwable t) {
            Report.put("notif.group_fields", String.valueOf(t));
        }
    }

    private static boolean isChildrenContainer(Class<?> k) {
        Boolean is = GROUP_CLASS.get(k);
        if (is == null) {
            is = false;
            for (Class<?> c = k; c != null && !is; c = c.getSuperclass()) {
                is = c.getName().endsWith("NotificationChildrenContainer");
            }
            GROUP_CLASS.put(k, is);
        }
        return is;
    }

    private static final Map<Class<?>, Boolean> GROUP_CLASS = new java.util.HashMap<>();

    /**
     * A notification inside a group (its row sits in the group's NotificationChildrenContainer).
     * The group's own background covers the whole group, so the children draw plain glass with
     * no edge and the lines between them disappear.
     *
     * Looked up on every draw: a row joins or leaves a group while its background view stays the
     * same object, so a remembered answer went stale. Only the class-name test is remembered.
     */
    private static boolean inGroup(View bg) {
        int depth = 0;
        for (Object o = bg.getParent(); o instanceof View && depth < 8; o = ((View) o).getParent(), depth++) {
            if (isChildrenContainer(o.getClass())) return true;
        }
        return false;
    }

    private static int intOf(Field f, Object o, int def) {
        if (f == null) return def;
        try {
            return f.getInt(o);
        } catch (Throwable t) {
            return def;
        }
    }

    private NotifHook() {
    }
}
