# HyperLumen

LSPosed module for **HyperOS**: liquid glass, lit edges and smoother app motion, built to stay
light on the battery.

Made and tested on a Xiaomi 14T Pro with HyperOS 3 (Android 16). Nothing in it is tied to that
phone: see [Other phones and HyperOS versions](#other-phones-and-hyperos-versions).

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
| Launcher | Glass folder icons and opened-folder panel, floating glass dock, glass "clear all" button in recents |
| Launcher motion | Faster / bouncier app open and close (retunes HyperOS's own springs) |

### Quality tiers

- **Efficient**: HyperOS's own native stroke (drawn by the system, free). Where the ROM has none,
  a plain gradient line. No liquid glass.
- **Balanced** (default): liquid glass, a GPU-shaded rim light and a soft sheen (AGSL).
- **Premium**: stronger colour split and a glow that follows your finger on tiles and folders.

Liquid glass takes one small, blurred picture of what's behind as a panel opens and reuses it
until the panel closes. Nothing runs while it's closed. "Live glass" (off by default) keeps
retaking it while a panel is open.

## Other phones and HyperOS versions

Every class, method and field HyperLumen uses is looked up on the ROM it finds itself on. A
feature whose target isn't there stays off, System UI and the launcher run as stock, and
**System → On this phone** lists, feature by feature, what was found.

| | What to expect |
| --- | --- |
| HyperOS 3, Android 15/16 | What it is made on. Other phones and tablets differ in details: check **On this phone**. |
| HyperOS 2, Android 15 | Not run on one. HyperOS 2 builds some things differently; what isn't found stays off. The lock screen's corner buttons are looked for in both places HyperOS has kept them (System UI itself, and the always-on display's plugin from 2.0.200 on). |
| HyperOS 1, Android 14 | Not run on one. Pieces an older HyperOS doesn't have are simply not found. |
| HyperOS 1, Android 13 | As above, and the picture behind the glass is taken an older way that can't leave the panel out of it, so Live glass stays off. |
| HyperOS 4, Android 17 | HyperOS 4 draws glass of its own. Pieces it draws as glass keep its glass, with none of HyperLumen's on top (**Glass → Keep HyperOS's own glass**); HyperLumen's glass and its other features stay for whatever HyperOS 4 doesn't have. Its launcher is reportedly built another way, so folder and dock glass may not apply there. Not run on a HyperOS 4 phone yet. |
| MIUI | Not supported. |

Apart from the first row, none of this has been run on a device. If something is off on yours,
**System → Diagnostics → Save to Download** is what says why.

## Install

Needs LSPosed with the modern Xposed API (API 101 or newer).

1. Download the APK from **Releases**. The canary release is the newest build of `main`.
   Android 13 or newer.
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
off for good, so System UI and the launcher keep working as stock.

## Build

Every push to `main` builds with GitHub Actions on my own PC (self-hosted runner), or on a GitHub
runner when the PC is offline or busy, and is published as the rolling **canary** release. A manual
run (**Actions → Build → Run workflow**) makes a pre-release or release, and has a box to untick
for a GitHub runner. See the top of `.github/workflows/build.yml` for secrets.

Versions count up by themselves: after `v0.0.1` is released, the next builds are
`v0.0.2-canary-<commit>`, `v0.0.2-pre.1` and `v0.0.2`. To start a new line (say 0.1.0), change
`baseVersion` in `app/build.gradle.kts`.

Locally: `./gradlew assembleRelease` (Android SDK 35, JDK 17).

Updates install over each other: canary builds count up by time, so any newer push shows up in the app.
