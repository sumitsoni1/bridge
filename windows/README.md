# Bridge for Windows

The Windows peer for the Bridge Android app. Same wire protocol as the Mac,
so the **same APK pairs with either** — you pick which one by scanning that
side's QR. Switching takes 5 seconds (re-scan).

Needs Python 3.9+ on PATH, or run the prebuilt `Bridge.exe` (no Python needed).

## What it does

| From → To | How | Lands in |
|---|---|---|
| Phone → PC, **screenshots** | Automatic when you take one (Auto-send on) | `%USERPROFILE%\Desktop\Bridge\Screenshots` |
| Phone → PC, **any file** | Share → **Send to Mac** on the phone, or Bridge app → **Send to Mac** tile | `%USERPROFILE%\Desktop\Bridge\Files` |
| PC → Phone, **any file** (APKs too) | Tray icon → **Send file to phone…** | Phone `Downloads/Bridge` |
| PC → Phone, **text** | Tray icon → **Send text to phone…** | Phone clipboard + a notification |

The phone's UI still says "Mac" even when paired to a PC — purely cosmetic
(same APK, same strings). The underlying protocol doesn't care.

## Install

1. Install Python 3.9 or newer from https://www.python.org/downloads/. Tick
   **Add Python to PATH** during install. (Skip this step if you're using the
   prebuilt `Bridge.exe`.)
2. Double-click **`serve.bat`**. The first run sets up a local venv and
   installs the Python dependencies (one minute). Every subsequent run is
   instant and shows up as a tray icon.
3. Allow Bridge through the Windows Firewall when prompted — it needs inbound
   TCP 53117 (file transfers) and UDP 53118 (discovery beacon).

## First-time pairing

1. **PC:** right-click the tray icon → **Pair new phone…** → a QR window opens.
2. **Phone:** open Bridge → allow Photos ("Allow all") and Notifications → tap
   **Scan QR code** → point it at the PC screen.
3. **Phone:** Settings → **Run in background** → Unrestricted (so Android
   doesn't kill Bridge).

Pairing with the PC replaces any previous Mac pairing on the phone. To switch
back, re-scan the Mac's QR.

## Using it

**Tray menu**
- **Receiving: On / Off** — toggles the TCP server + beacon. Off = the phone
  reports *Looking for your Mac…* and sends silently fail.
- **Pair new phone…** — rotates the AES key and shows the QR. The previously
  paired phone stops working until it re-scans.
- **Send file to phone…** — needs the phone to have pinged this PC at least
  once (so the PC knows the phone's address).
- **Send text to phone…** — pops onto the phone's clipboard with a notification.
- **Open received files** — opens `Desktop\Bridge` in Explorer.

**On the phone** everything is identical to the Mac workflow. The APK does
not know, and does not need to know, that the peer is Windows.

## Build a standalone .exe

```powershell
.\build.ps1
```

Produces `dist\Bridge.exe` (~35 MB). Includes its own Python runtime; end
users don't need to install Python. Sign it yourself if SmartScreen complains
on first launch.

## Troubleshooting

- **Phone says "Looking for your Mac…"** — tray icon shows "Receiving: On"?
  Same Wi-Fi or on the phone's hotspot? Tap *Try again*.
- **"Phone not reachable"** when sending from the PC — open Bridge on the
  phone (it re-announces its address every 30 s while the screen is on).
- **Tray icon doesn't appear** — run `.\run.ps1` instead of `serve.bat` to see
  the error in a console window. Typical cause on Windows 10: missing Visual
  C++ runtime for `cryptography`.
- **Port 53117 in use** — another copy of Bridge is already running. Close it
  from the tray (right-click → Quit).
- **Phone paired to Mac can't reach PC** — expected. The phone holds one
  pairing at a time. Scan the PC's QR to switch.

## What runs where

See `CLAUDE.md` for developer notes and `../PROTOCOL.md` for the wire format.
The Mac counterpart lives in `../mac/`; the Android app is `../android/`.
