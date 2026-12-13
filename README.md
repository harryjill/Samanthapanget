# SessionHub (personal use)

1-8 sessions that act like small phones: each has its own virtual screen, its own home screen and its own apps
(install an APK inside, for example a browser or a game). Network is the host phone's. Live tiles, touch over
Wireless debugging, touch sync. Personal use only. No analytics, ads, license server or remote code.

## How it works
- Each session = one VirtualDisplay owned by this app. `HomeActivity` (our own mini launcher) runs on it.
- Apps inside a session are run by the open-source BlackBox engine (a virtual space). They are started on the
  session's display through a one-line CI patch in the engine's `ActivityStack.java` (Intent extra `sessionhub.display_id`).
- Touch: `input -d <displayId> tap|swipe|keyevent` through Wireless debugging (libadb-android), no Accessibility Service.

## Permissions
- INTERNET: apps inside the sessions need it (clones share this app's permissions). To block it see the manifest comment.
- POST_NOTIFICATIONS: the pairing notification with the 6-digit code field.
- ACCESS_WIFI_STATE, CHANGE_WIFI_MULTICAST_STATE: find the Wireless debugging service (mDNS) on this phone.
- APK files are picked with the system file picker (no storage permission). More permissions may come from the engine's manifest.

## Libraries (pinned)
- BlackBox fork ALEX5402/NewBlackbox @ 89b59836c66f173756a4ae258cf379a957649820, Apache-2.0 (built from source).
- libadb-android 3.1.1, GPL-3.0-or-later OR Apache-2.0 (Apache-2.0 chosen). Pulls spake2-java (LGPL-3.0).
- conscrypt-android 2.5.3, Apache-2.0.
- sun-security-android 1.1 (certificate generation). License not verified by the author: check its repository.

## Build
`.github/workflows/build.yml` fetches the engine, lowers its Java level to 17, patches one line, adds this module and the
JitPack repository, and builds `:sessionhub:assembleDebug` (debug-signed). No Gradle wrapper is stored here.

## Known limits
- Not a real separate device. Shared IP, hardware and device ID. No Play Store/Play Services.
- Engine officially supports Android 5-12; Android 13+ unverified. A display launch may be refused on some phones.
- Wireless debugging needs Wi-Fi. Split APKs may fail to install.
- Many games ban multi-boxing or mirrored input.
- The author could not compile this in the chat sandbox; fix build errors from the CI log.
