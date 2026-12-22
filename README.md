# Bridge

Android phone ⇄ desktop (Mac **or** Windows) over your own Wi-Fi or your phone's hotspot. No internet
needed, no cloud, end-to-end encrypted. Current version: **1.2** (Android) / Mac app built from `mac/` /
Windows app built from `windows/`. The **same APK pairs with either** — scan one QR to switch which.

## What it does
| From → To | How | Lands in |
|---|---|---|
| Phone → Mac, **screenshots** | Automatic when you take one (if Auto-send is on) | `~/Desktop/Bridge/Screenshots` |
| Phone → Mac, **any file** | Share → **Send to Mac**, or Bridge app → **Send to Mac** tile | `~/Desktop/Bridge/Files` |
| Mac → Phone, **any file** (APKs too) | Menu bar → **Send Files to Phone…**, drag files onto the menu bar icon, or Finder → **Open With → Bridge** | Phone `Downloads/Bridge` (tap the notification to open; APKs open the installer) |

- Both devices must be on the same Wi-Fi, or the Mac joined to the phone's hotspot.
- "Send to Mac" only appears in the share menu while the Mac is reachable.
- Nothing is queued: if the other side is off or away, screenshots are skipped and sends fail with a notification.

## Install
- **Android:** install `Bridge.apk` (release build, signed with the personal key — installs over older versions, no re-pairing).
- **Mac:** unzip `Bridge-mac.zip` (or build it, below) → copy `Bridge.app` to /Applications → first launch **right-click → Open**
  (not Apple-signed). Allow "find devices on local network" and incoming connections if macOS asks.
- **Windows:** double-click `windows/serve.bat` (needs Python 3.9+ on PATH — the first run installs a local venv in ~1 minute).
  Or run the standalone `windows/dist/Bridge.exe` built via `windows/build.ps1`. Allow Bridge through the Windows Firewall
  on first run. Full instructions in `windows/README.md`.

## First-time setup
1. Mac: click the Bridge menu bar icon → turn **Receiving** on → a QR code appears.
2. Phone: open Bridge → allow **Photos ("Allow all")** and **Notifications** → **Scan QR code**.
3. Phone: ⚙ Settings → **Run in background** → App battery usage → **Unrestricted** (otherwise Android may kill Bridge).

## Using it
**Phone app**
- Home shows **Connected** (green), **Looking for your Mac…** (amber, with *Try again*) or **Paused** (with *Turn on*).
- Quick actions: **Send to Mac** (file picker), **From Mac** (opens Downloads).
- A yellow **Finish setup** banner appears if a permission is missing → *Fix* opens Settings.
- ⚙ **Settings:** Bridge on · Auto-send screenshots · Receive files from Mac · permission status ·
  pair with a different Mac · unpair · folder locations.

**Mac menu bar**
- **Receiving** switch, current status line (shows send progress)
- **Send Files to Phone…** — needs the phone to have connected at least once so the Mac knows its address
- Open Screenshots / Files folder
- **Pair New Phone…** — makes a new key; the old phone stops working until it scans the new QR

## Troubleshooting
- **Phone says "Looking for your Mac…"** — Receiving on? Same Wi-Fi/hotspot? Tap *Try again*.
- **Mac says "Phone not reachable"** — open Bridge on the phone (it re-announces its address every 30 s while the screen is on).
- **Screenshots stopped** — check Settings: Auto-send on, Photos *Allowed*, Run in background *Allowed*.
- **"Pair again" errors** — the Mac's key changed (Pair New Phone…). Scan the new QR.
- Unpairing on the phone doesn't reset the Mac; use **Pair New Phone…** on the Mac for that.

## Build
```sh
# Mac app → mac/build/Bridge.app (needs only Xcode Command Line Tools)
mac/make-icon.sh && mac/build.sh
(cd mac/build && ditto -c -k --keepParent Bridge.app ../../Bridge-mac.zip)

# Android → release APK (signed with android/keystore.properties) and copy to ./Bridge.apk
cd android
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
./gradlew assembleRelease && cp app/build/outputs/apk/release/app-release.apk ../Bridge.apk
# debug build: ./gradlew assembleDebug → app/build/outputs/apk/debug/app-debug.apk
```
⚠️ Keep `android/keystore/` and `android/keystore.properties` safe (not committed). Updates must be signed with
the same key, or Android refuses to install over the existing app.

## Tests
- Phone → Mac end-to-end (Mac app must be running on this machine):
  `cd android && CONNECTOR_E2E=1 ./gradlew testDebugUnitTest`

More: [PROTOCOL.md](PROTOCOL.md) (wire format & encryption) · [CLAUDE.md](CLAUDE.md) (developer notes) · [prd.md](prd.md) (original idea).
