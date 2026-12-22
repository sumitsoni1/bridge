# Bridge — developer notes

Two-way file transfer between one Android phone and one desktop (Mac **or** Windows) on the local network
(same Wi-Fi or the phone's hotspot). No internet, no cloud, no third-party servers. User docs: README.md.
Wire format: PROTOCOL.md (keep it in sync with any protocol change). Not a git repo.

Internal name is "Connector" (package `com.sumit.connector`, bundle id `com.sumit.connector`, config dir
`~/Library/Application Support/Connector` on Mac / `%APPDATA%\Connector` on Windows, protocol magic `CNCT`,
Bonjour `_connector._tcp`). Product name is "Bridge". Don't rename the internals: it would break pairing and
updates for the installed apps.

**Peers:** `mac/` (Swift, menu bar) and `windows/` (Python, system tray) implement the same protocol. The
Android APK is unaware of which it is paired with — the QR's `key` is the only thing that decides. One phone
holds **one** pairing at a time; re-scanning switches which desktop it's connected to.

## Layout
```
windows/                 Python system-tray app. Same protocol as the Mac. Entry point bridge.py; launcher
  serve.bat (installs a venv on first run); standalone .exe via build.ps1. See windows/CLAUDE.md.
mac/Sources/Connector/   Swift menu-bar app (AppKit, no Xcode project; built with plain swiftc by mac/build.sh)
  AppDelegate.swift      menu, Receiving switch, pairing window, Send Files to Phone…, drag-onto-icon, Open With
  Server.swift           TCP 53117 listener (phone → Mac); also records the phone's address (rememberPhone)
  PhoneLink.swift        Mac → phone sender (blocking NWConnection wrapper on a background queue)
  Wire.swift             protocol constants, AES-GCM frame seal/open, Header/Reply JSON
  Config.swift           config.json (macId, key, pairedDevice, enabled, phoneHost, phonePort), mode 0600
  Network+Beacon.swift   interface listing + UDP beacon every 3 s on 53118
  PairingWindow.swift    QR window; Notifier.swift  macOS notifications; main.swift  single-instance guard
mac/build.sh             builds + ad-hoc signs build/Bridge.app; Info.plist lives inline here
android/app/src/main/java/com/sumit/connector/
  MainActivity.kt        Home: onboarding/scan (unpaired) or status card + quick actions (paired)
  SettingsActivity.kt    switches, permission rows, pair/unpair, folders
  Setup.kt               shared permission checks/requests + system screens (app info, Downloads)
  ConnectorService.kt    foreground service: reachability, screenshot observer, share-sheet sends, hosts Receiver
  Receiver.kt            TCP 53119 server (Mac → phone), saves to MediaStore Downloads/Bridge
  MacClient.kt           phone → Mac client + `Channel` (shared encrypted framing for both directions)
  Discovery.kt           find the Mac: last host → QR hosts → Bonjour + UDP beacon (each verified by encrypted ping)
  Prefs.kt               Pairing (parsed QR JSON) + SharedPreferences
  ShareActivity.kt       invisible "Send to Mac" share target; BootReceiver.kt  restart after reboot/update
android/app/src/main/res/  layouts, styles.xml, colors (values + values-night), vector icons
android/app/src/test/      MacClientTest.kt — E2E against a running Mac app (CONNECTOR_E2E=1)
Bridge.apk, Bridge-mac.zip  distributable builds at repo root (refresh them after every release build)
```

## How it works (the important parts)
- **Pairing:** the Mac's QR holds a random 32-byte AES key + its IPs + macId. The key never goes over the network;
  holding it is what "paired" means. "Pair New Phone…" rotates the key (old phone locked out) and clears phoneHost.
- **Phone → Mac:** phone connects to Mac:53117. One message per TCP connection (ping / pair / screenshot / file).
- **Mac → phone:** the Mac connects to phone:53119 (only while the phone's service runs and "Receive files"
  is on). The Mac learns the phone's address from the source IP of any authenticated phone connection whose
  header has `rport` (the phone pings every 30 s while the screen is on, and on Wi-Fi changes). No discovery in
  this direction: if the stored address is stale, the send fails with "Phone not reachable".
- **Framing (both directions):** the accepting side sends `CNCT|0x01|16-byte challenge`; then length-prefixed
  AES-256-GCM frames whose AAD = magic|version|dir|seq|challenge. `dir` is the *physical* direction
  (0 = phone→Mac, 1 = Mac→phone) no matter who connected, so on Android `Channel` always writes dir 0 / reads dir 1.
  Data frames ≤ 256 KiB, max frame 1 MiB.
- **Hotspot works** because the phone is then the router for the Mac; the hotspot's local addresses are
  reachable both ways and nothing touches mobile data.

## Product decisions (don't undo without asking)
- Screenshots are **skipped, not queued** when the Mac is unreachable. Turning Auto-send back on doesn't send old ones.
- "Send to Mac" share target is enabled only while the Mac is reachable (activity-alias toggled at runtime).
- Any file type both ways, APKs included (phone has REQUEST_INSTALL_PACKAGES so tapping opens the installer).
- Phone saves to `Downloads/Bridge` via MediaStore (no storage permission; MediaStore renames clashes "x (1).ext").
- Mac saves to `~/Desktop/Bridge/{Screenshots,Files}`; writes go to a `.part` temp file and are renamed when done.
- Single paired phone per Mac; single paired Mac per phone.
- Android UI uses platform widgets only (no AppCompat/Material): plain `Activity`, styles in `styles.xml`.
  Palette comes from the app icon: navy `#0E1A2B`, cream `#F3EDE2`, gold `#C9A45C`; dark mode via `values-night`.
- Defaults: Bridge on, Auto-send on, Receive files on.

## Build & release
- Mac: `mac/build.sh` (swiftc, arm64, macOS 12+, ad-hoc signed). Zip with `ditto -c -k --keepParent`.
- Android: `JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ./gradlew assembleRelease`,
  then copy `app-release.apk` to `./Bridge.apk`. **Bump `versionCode`/`versionName`** in `android/app/build.gradle.kts`
  for every release given to the user. Release signing uses `android/keystore.properties` + `android/keystore/` —
  never regenerate or lose them (updates would stop installing).
- minSdk 29, targetSdk/compileSdk 34. Only dependency: play-services-code-scanner (Google's QR UI, no camera permission).
- Protocol changes must stay backward compatible (extra JSON fields are fine; old builds ignore them).

## Testing
- Phone → Mac E2E: `cd android && CONNECTOR_E2E=1 ./gradlew testDebugUnitTest` (uses the real key from config.json,
  talks to the running Mac app on 127.0.0.1).
- Mac → phone was verified with a scratch harness: compile `PhoneLink.swift + Wire.swift + Config.swift` with a small
  main, and run a JVM test that accepts on 53119 using `Channel.sendHello()`. Not kept in the repo.
- **UI checks:** emulator AVD `Pixel_7_API_33` (SDK at `~/Library/Android/sdk`). Boot headless with
  `emulator -avd Pixel_7_API_33 -no-window`, `adb install -r`, `adb exec-out screencap -p`. To fake a paired state,
  write `shared_prefs/connector.xml` via `adb shell run-as com.sumit.connector` (debug build only).
- ⚠️ **Don't point the emulator or tests at the user's real Mac app with its real key** while their phone is
  paired: any authenticated ping with `rport` overwrites the Mac's stored phoneHost (Mac → phone then breaks until
  the real phone pings again). For UI work use a throwaway stub Mac on another port (e.g. 53120) with a dummy key.
  If you must touch `~/Library/Application Support/Connector/config.json`, back it up and restore it.

## Gotchas
- The Mac app is `LSUIElement` (menu bar only); call `NSApp.activate` before showing panels/alerts.
- Only one Mac app instance may run (it owns port 53117) — main.swift exits if another is running.
  Old builds may live elsewhere (e.g. `~/ai_lab/Connector/mac/build/`); quit them before testing a new one.
- Android Doze/OEM battery killers: users must set battery to Unrestricted (Settings row "Run in background").
- Photos permission must be "Allow all" (partial access hides new screenshots from the MediaStore observer).
- Screenshot detection = MediaStore observer + `RELATIVE_PATH LIKE '%Screenshots%'`, only images added after
  the service started.
- Lint warnings about missing contentDescription are false positives: icons set `importantForAccessibility="no"` via style.

## History
- 1.0 — phone → Mac: auto screenshots, share-sheet files, QR pairing, encrypted protocol.
- 1.1 — Mac → phone: any file (incl. APK) via menu / drag-onto-icon / Open With; phone saves to Downloads/Bridge.
- 1.2 — Android UI redesign: Home (scan vs connected states, quick actions) + Settings screen;
  new switches Auto-send screenshots and Receive files from Mac.
