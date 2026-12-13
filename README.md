# SessionHub (personal use)

Runs parallel clones of one installed app, each on its own virtual display, and controls them from one screen.
Current step: Phase 2 spike - check that a clone can render on its own VirtualDisplay inside a tile.

## How it builds
`.github/workflows/build.yml` clones the open-source engine, drops the `sessionhub` module into it,
and builds `:sessionhub:assembleDebug` with the engine's own Gradle wrapper (JDK 17, NDK 29.0.13846066).
The engine asks for Java 21, so CI lowers its Java level to 17 first (step "Lower engine Java level to 17").
CI also patches one line in the engine's `ActivityStack.java` (step "Patch engine to launch a clone on a chosen display"):
the clone's first activity is started with `ActivityOptions.setLaunchDisplayId(id)` when the Intent has the extra `sessionhub.display_id`.
The build fails loudly if that line is not found.
The Gradle build is tried twice in case of a transient repository failure.
No Gradle wrapper is stored here on purpose.

## Engine and license
BlackBox virtual engine, community fork ALEX5402/NewBlackbox, Apache-2.0, built from source (no prebuilt binaries).
Pinned to commit `89b59836c66f173756a4ae258cf379a957649820` via `BLACKBOX_REF` in the workflow.
The fork is unaudited - skim its source before trusting it.

## Permissions
- INTERNET: needed so games in the clones can connect (clones share this app's permissions).
  No analytics, ads or remote code. To block it, edit `sessionhub/src/main/AndroidManifest.xml` as the comment there says.
- Anything else in the final APK comes from the engine's manifest; look at the merged manifest in the build output.
Later phases will add: POST_NOTIFICATIONS (pairing notification), SYSTEM_ALERT_WINDOW (floating windows).

## Not proven yet
- Whether Android 13+ lets a clone's activity run on a VirtualDisplay owned by this app.
- Tapping a clone on a virtual display needs wireless debugging (`input -d <displayId>`), planned for Phase 3/4.
