# Bridge for Windows — developer notes

Windows peer for the Bridge Android app. Byte-exact Python port of the Mac
Swift app in `../mac/`. The phone's APK is unchanged and doesn't know which
peer it is talking to; the QR's `key` is the only thing that decides pairing.

Shared protocol: `../PROTOCOL.md`. Mac notes: `../CLAUDE.md`. User docs:
`README.md` next to this file.

## Layout
```
bridge.py          entry point; raises SystemExit with a helpful message if
                   dependencies are missing
tray.py            BridgeApp -- tk root + pystray icon + menu. Runs the server,
                   beacon, bonjour; marshals menu actions onto the tk thread
pairing.py         QR window (tkinter.Toplevel + qrcode + PIL)
server.py          TCP 53117 listener; Session per connection on its own thread
phonelink.py       PC -> phone sender (file + text), blocking sockets
netutil.py         Local IPv4 interfaces + UDP 53118 beacon (same payload shape
                   as Network+Beacon.swift)
bonjour.py         zeroconf advertisement of _connector._tcp (best-effort;
                   silently skipped if port 5353 is blocked)
notifier.py        Toast notifications (winotify); falls back to stderr print
wire.py            MAGIC, VERSION, DIR_*, aad(), seal(), open_frame();
                   byte-exact port of Wire.swift
config.py          %APPDATA%\Connector\config.json; mirrors Config.swift
_selftest.py       crypto + AAD + Header/Reply round-trips (no network needed)

requirements.txt   pinned dependency set
serve.bat          one-click launcher (installs venv + deps on first run)
run.ps1            dev run with a visible console
build.ps1          PyInstaller -> dist\Bridge.exe (standalone)
```

## Threading model

This is the thing to get right -- getting it wrong presents as the tray
appearing but menu items "doing nothing".

- **tk owns the main thread.** `tk.Tk()` is created at startup and
  `root.mainloop()` runs until `root.quit()`. Any widget creation or update
  must happen on the main thread.
- **pystray runs detached.** `icon.run_detached()` starts a background thread
  with its own Win32 message loop. Menu callbacks fire *on that thread*.
- **Marshal with `root.after(0, fn)`.** Every menu callback that touches a
  widget calls `self.root.after(0, ...)` first. Direct tk calls from the tray
  thread crash on Windows.
- **Server + Beacon own their own threads.** Daemon threads, don't need
  marshalling to call each other, but their delegate callbacks fire on the
  session thread -- so when they want to show UI (e.g. close the pairing
  window on successful pair), they use `root.after(0, ...)` too.

## Protocol invariants (the easy place to break things)

- `wire.MAGIC = b"CNCT"`, `wire.VERSION = 1`. Change either and the Mac + the
  phone both reject frames.
- AAD layout: `MAGIC(4) | VERSION(1) | dir(1) | seq(u64 BE)(8) | challenge(16)` -- 30 bytes exactly.
- `dir` is the *physical* direction. The accepting side's challenge gets
  reused for both halves; the sequence number starts at 0 per direction.
- Max frame 1 MiB; minimum body 28 bytes (12-byte nonce + 16-byte tag + 0
  plaintext). Server silently drops frames outside this range.
- Reply JSON encode must omit `None` fields (Swift's JSONEncoder does the
  same). `Header.encode()` / `Reply.encode()` filter these out -- don't lose
  that behaviour or the Mac's decoder barfs.

Run `python _selftest.py` before any release. It cross-checks the AAD byte
layout against the spec and does a seal/open round-trip.

## Config

`%APPDATA%\Connector\config.json` — same field names as `Config.swift`:
```json
{
  "macId": "<uuid>",            kept as-is for QR / JSON compatibility
  "key": "<base64 32 bytes>",   AES-256; never leaves this machine except via QR
  "pairedDevice": "<name>",
  "enabled": true,
  "phoneHost": "192.168.x.y",
  "phonePort": 53119
}
```
The field names stay `macId` / `phoneHost` even on Windows — renaming them
would silently break config files that already exist.

## Testing

What this repo can test:
- `python _selftest.py` — AAD, crypto, Header/Reply (no network).

What has to be tested on a real Windows box:
- Tray icon shows in the taskbar.
- QR window opens from **Pair new phone…**.
- Phone scan pairs; `Paired: <device>` appears in the menu.
- Screenshot from phone lands in `Desktop\Bridge\Screenshots\`.
- Share-sheet file lands in `Desktop\Bridge\Files\`.
- **Send file to phone…** picks a file and lands in Downloads/Bridge.
- **Send text to phone…** lands on the phone's clipboard.
- Mac peer still works after Windows pairing (the phone just re-scans the Mac
  QR; Mac config untouched).

Phone → PC E2E against the Android tests:
```
cd ..\android
set CONNECTOR_E2E=1
gradlew testDebugUnitTest
```
This talks to whatever is listening on `127.0.0.1:53117` with the key in
`%APPDATA%\Connector\config.json`. Point it at this app the same way the Mac
is pointed at.

## Gotchas

- **Port 53117 is the single-instance guard.** No `SO_REUSEADDR`, so the
  second launch refuses to bind and exits with a clean error. Don't "fix"
  that by adding REUSEADDR.
- **Bonjour on Windows is flaky.** Many home routers / networks block mDNS,
  and some Windows installs don't have it at all. The UDP beacon on 53118 is
  the fallback the phone actually relies on.
- **Windows Firewall will prompt on first run** for inbound TCP 53117 and
  UDP 53118. Private network is enough -- public doesn't need to be ticked.
- **pythonw.exe vs python.exe.** `serve.bat` uses pythonw so there's no cmd
  window. For debugging, use `run.ps1` which uses python.exe so stack traces
  show up.
- **Icon path.** PyInstaller freezes change `__file__`. `tray._icon_image`
  walks `../icon/` -- when frozen that's bundled via `--add-data` in
  `build.ps1`. If the tray falls back to a flat navy square, the icon
  bundling broke.
- **Tkinter's `Toplevel` and `-topmost`.** The pairing window uses
  `-topmost True` because the phone's camera app will cover the tray; this
  keeps the QR visible. Don't drop it.
- **The tray menu shows "This PC: <name>"** for pairing confirmation. It
  comes from `COMPUTERNAME` with a `gethostname()` fallback. If a user has a
  silly computer name it will appear in the phone UI too — that's by design.

## Product decisions carried over from the Mac

- Screenshots are **skipped, not queued** when Bridge is paused (the phone
  does this).
- Any file type both ways (including APKs).
- Save paths: `Desktop\Bridge\{Screenshots,Files}` (matches Mac's
  `~/Desktop/Bridge/{Screenshots,Files}`).
- Single paired phone per PC; single paired peer per phone.
- **Pair new phone…** rotates the AES key — the old phone is locked out
  until it scans the new QR. Same behaviour as Mac.

## History

- 1.0 (this release) — Windows peer. Protocol-compatible with Mac 1.2.
