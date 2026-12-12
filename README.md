# HyperLumen

LSPosed module for **HyperOS**: liquid glass, lit edges and smoother app motion, built to stay
light on the battery.

Made and tested on a Xiaomi 14T Pro with HyperOS 3 (Android 16). It runs on any ROM where liquid
glass can be drawn, and only there: see [Which ROMs it runs on](#which-roms-it-runs-on).

## Features

| Where | What |
| --- | --- |
| Notifications, heads-up, lock screen | Liquid glass cards with a lit rim (keeps grouped cards' corners) |
| Control center | Liquid glass and HyperOS's highlight edge on every tile, card and slider |
| Island | Optional lit edge |
| Lock screen | Notifications rest on the bottom like iOS: a list, or a stack that opens with a tap. Round glass behind the torch and camera buttons |
| Power menu | Liquid glass slider tracks that fade in and out with the menu |
| Notification shade | Glass "clear all" button |
| Not in iOS | Optional switches that hide the recents clear button, the expand arrows on notifications and the carrier name in the shade |
| Launcher | Glass folder icons, an opened folder's panel that grows out of the folder's icon and goes back into it, floating glass dock, glass "clear all" button in recents |
| Launcher motion | Faster / bouncier app open and close (retunes HyperOS's own springs) |

### Quality tiers

- **Efficient**: HyperOS's own native stroke (drawn by the system, free). Where the ROM has none,
  a plain gradient line. No liquid glass.
- **Balanced** (default): liquid glass, a GPU-shaded rim light and a soft sheen (AGSL).
- **Premium**: stronger colour split, a glow that follows your finger on tiles and folders, and
  a dragged folder's glass that shows the icons it passes over.

Liquid glass takes one small, blurred picture of what's behind as a panel opens and reuses it
until the panel closes. Nothing runs while it's closed. "Live glass" (off by default) keeps
retaking it while a panel is open.

## Which ROMs it runs on

One test decides, and it is not a version number: **can liquid glass be drawn on this ROM?**
There are two ways it can be.

- **HyperLumen draws it.** HyperOS 3 and older have no glass of their own, so HyperLumen puts
  its own there. That takes three things from the ROM: its graphics engine builds the glass
  shader, the drawing hook goes in, and its framework has the call System UI itself takes
  screenshots with (that is the picture behind a panel). Android 14 brought that call.
- **HyperOS draws it.** HyperOS 4 has glass of its own. Pieces it draws as glass keep its glass,
  with none of HyperLumen's on top (**Glass → Keep HyperOS's own glass**), and HyperLumen's
  glass goes to whatever HyperOS 4 leaves bare.

System UI and the launcher each ask this as they start, before anything is installed. Where
neither way is possible, HyperLumen installs nothing, both run as stock, and the app says
**Not supported on this ROM** with the reason. Android 13's framework doesn't have the call,
which leaves out MIUI and HyperOS 1 on Android 13.

Where the answer is yes, every class, method and field a feature uses is still looked up on the
ROM it finds itself on. A feature whose target isn't there stays off, and **System → On this
phone** lists, feature by feature, what was found.

Only HyperOS 3 on the phone above has been run. On other phones, tablets and HyperOS 1 or 2,
some pieces are built differently and may not be found. On HyperOS 4 the launcher is reportedly
built another way, so folder and dock glass may not apply there. If something is off on yours,
**System → Diagnostics → Save to Download** is what says why.

## Install

Needs LSPosed with the modern Xposed API (API 101 or newer).

1. Download the APK from **Releases**. The canary release is the newest build of `main`.
2. Install it and enable **HyperLumen** in LSPosed. The scopes (System UI, System UI plugin,
   System launcher) are set by the module.
3. Open HyperLumen, go to **System** and tap **Restart ticked apps** (needs root).
   After that, settings apply live through LSPosed.

### Updating

**System → Updates** gets the newest build of the chosen channel with a progress bar and a
live output: the download is checked against the SHA-256 GitHub publishes for the file, and
against being HyperLumen at all, before root installs it. The app then opens again and asks
to restart System UI and the launcher. Each of them reports which build it loaded, so the
app also notices an update installed any other way and says which ones still need a restart.

## How it stays fast

- HyperOS's own highlight edge is used first (drawn by the system compositor).
- The glass picture is taken at a fraction of the screen size and blurred on the GPU; it never
  goes through the CPU. An open panel that isn't moving isn't redrawn.
- Live glass notices when nothing moves behind the panel: it then stops blurring and redrawing,
  and only looks a few times a second instead of as fast as it can, until something moves again.
- The gyro runs only while glass is on screen.
- Diagnostics are sent in one batch a second from a background thread, and only what changed.
- Hooks use LSPosed's modern API; small HyperOS helpers that ART inlines are deoptimized
  so hooks aren't skipped.
- If Xiaomi moves a class in a ROM update, DexKit finds it by its contents. The result (found
  or not) is cached, so the search only runs once per update.

## If something doesn't work

Open HyperLumen, then **System → Diagnostics → Save to Download**, and include the LSPosed log
(filter `HyperLumen`). **Detailed diagnostics** on the same page collects more while it is on,
and switches itself off after 30 minutes. **Diagnostics logging** can be turned off altogether:
errors and the build each app runs are then the only things still recorded.

Each feature turns itself off if its hook isn't found, and a hook that keeps failing is switched
off for good, so System UI and the launcher keep working as stock. On a ROM that can't draw
liquid glass at all, nothing is installed in the first place.

## Build

Every push to `main` builds with GitHub Actions on my own PC (self-hosted runner), or on a GitHub
runner when the PC is offline or busy, and is published as the rolling **canary** release. A manual
run (**Actions → Build → Run workflow**) makes a pre-release or release, and has a box to untick
for a GitHub runner. See the top of `.github/workflows/build.yml` for secrets.

Versions count up by themselves: after `v0.0.1` is released, the next builds are
`v0.0.2-canary-<commit>`, `v0.0.2-pre.1` and `v0.0.2`. To start a new line (say 0.1.0), change
`baseVersion` in `app/build.gradle.kts`.

Locally: `git submodule update --init`, then `./gradlew assembleRelease` (Android SDK 35, JDK 17).

Third-party source is not copied into this repository: libxposed/service is a git submodule.
A build on GitHub takes its newest commit; if the app doesn't build with it, the build falls
back to the last version that did, and every such version is saved on the **third-party**
release (`third_party/libxposed-service/README.md` has the details).

Updates install over each other: canary builds count up by time, so any newer push shows up in the app.
