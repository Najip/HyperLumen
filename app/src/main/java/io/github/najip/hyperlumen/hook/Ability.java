package io.github.najip.hyperlumen.hook;

/**
 * The one test that decides whether HyperLumen runs on a ROM: can liquid glass be drawn here?
 *
 * Not which HyperOS it calls itself, and not which phone it is. Liquid glass gets on screen
 * in one of two ways:
 *
 *  - HyperLumen puts it there. A shader of ours over a blurred picture of what is behind the
 *    panel, drawn behind each piece's own background. That takes three things from the ROM:
 *    its graphics engine builds our shader, the hook on View.drawBackground goes in, and its
 *    framework has the screenshot call System UI itself uses (the picture behind a panel).
 *    This is the way on HyperOS 3, which has no glass of its own, and on any older HyperOS
 *    whose framework has all three.
 *  - HyperOS draws it itself (HyperOS 4, see NativeGlass). HyperLumen leaves those pieces to
 *    HyperOS and gives its own glass to the ones HyperOS leaves bare.
 *
 * A ROM where neither is possible is not supported, whatever it is called: nothing else of
 * HyperLumen is installed in this process, which then runs as stock, and the settings app
 * says why. Nothing is tried anyway. A ROM that can't draw the glass is also one this module
 * was never run on, and half of it inside System UI is worse than none of it.
 *
 * The answer is the same in System UI and in the launcher, so a ROM is in or out as a whole:
 * the launcher asks about the screenshot call too, though its own glass sits on the wallpaper
 * and never needs one. (It is only looked up by name here. Whether a picture then really comes
 * is found out when the first panel opens, and reported as glass.capture.)
 */
final class Ability {
    private static volatile boolean yes;

    /** May HyperLumen's features go in? False until check() has said so. */
    static boolean yes() {
        return yes;
    }

    /**
     * Once per process, before any feature is installed (NativeGlass has looked by then).
     * Installs the glass hook itself when everything else is there: it is the last of the
     * three things our own glass needs, and the first thing every feature draws through.
     */
    static boolean check() {
        String ours = GlassLayer.shaderProblem();
        if (ours == null) ours = Backdrop.captureProblem();
        if (ours == null && !Highlight.installGlass()) {
            ours = "the hook that draws glass behind a piece's own background didn't go in (see the LSPosed log)";
        }
        boolean own = NativeGlass.supported();
        yes = ours == null || own;
        String said = ours == null
                ? (own ? "yes: HyperOS draws its own, and HyperLumen adds glass where HyperOS has none"
                        : "yes: drawn by HyperLumen (this ROM has none of its own)")
                : own ? "yes, HyperOS's own only: HyperLumen can't add its glass here, " + ours
                : "no: " + ours + ", and this ROM has no glass of its own";
        // Always reported, whatever the logging switch says: the settings app shows it.
        Report.put("ability", said);
        if (!yes) X.log("[" + Report.proc + "] liquid glass can't be drawn on this ROM, HyperLumen stays off here. " + said);
        return yes;
    }

    private Ability() {
    }
}
