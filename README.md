# SessionHub (personal use)

Runs 1-8 parallel clones of one installed app (for example a game), each on its own virtual display,
and shows them as live tiles in one screen. Personal use only. No analytics, ads, license server or remote code.

## What works in this version
- Dashboard / Sessions / About, dark UI, built with plain Android views (no extra UI libraries).
- Per-session Start / Stop / Restart, Start all / Stop all.
- Live tiles: each clone renders to its own VirtualDisplay; frames are copied to a bitmap a few times per second.
- Status line: sessions, CPU cores, CPU % (app + engine + clones), updates per second.
- Per-session quality: Low 360x640 (213 dpi), Medium 540x960 (280 dpi), High 720x1280 (320 dpi).
- Mini home screen per session: lists apps installed in that clone, launches them, installs an APK file
  into the clone, or clones another installed app.
- Fullscreen view with volume buttons (phone volume). Keep-screen-on option.
- Diagnostics: shows engine log lines to find out why a tile is black.

## Not in this version
- Touch input and touch sync (needs Wireless debugging via adb: `input -d <displayId>`).
- In-app pairing, floating window, shared clipboard.

## How it builds
`.github/workflows/build.yml` clones the open-source engine, lowers its Java level to 17, patches one line in
`ActivityStack.java` (clone's first activity starts on the display given by the Intent extra `sessionhub.display_id`),
adds the `sessionhub` module and builds `:sessionhub:assembleDebug`. The build fails loudly if the patched line is not found.
No Gradle wrapper is stored here on purpose.

## Engine and license
BlackBox virtual engine, community fork ALEX5402/NewBlackbox, Apache-2.0, built from source (no prebuilt binaries).
Pinned to commit `89b59836c66f173756a4ae258cf379a957649820` via `BLACKBOX_REF`. The fork is unaudited.

## Permissions
- INTERNET: so apps inside the clones can connect (clones share this app's permissions).
  To block it, edit `sessionhub/src/main/AndroidManifest.xml` as the comment there says.
- File selection for "Install APK" uses the system file picker, so no storage permission is needed.
- Anything else in the final APK comes from the engine's manifest; check the merged manifest in the build output.
Later versions will add: POST_NOTIFICATIONS (pairing notification), SYSTEM_ALERT_WINDOW (floating windows).

## Known limits
- Engine officially supports Android 5-12; Android 13+ is unverified.
- A clone on a virtual display may be refused by Android on some phones (black tile).
- All clones share the phone's IP, hardware and device ID. No Play Store or Play Services inside clones.
- Split APKs (possibly Chrome) can fail to clone.
