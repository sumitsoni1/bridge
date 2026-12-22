"""Toast notifications.

Port of mac/Sources/Connector/Notifier.swift. Uses winotify when available
(best-looking Windows toasts, launches Downloads/Bridge on click). Falls back
silently if the library isn't installed -- notifications are nice-to-have,
never load-bearing for the protocol.
"""
from __future__ import annotations

import subprocess
import sys
from pathlib import Path
from typing import Optional

try:
    from winotify import Notification, audio  # type: ignore
    HAVE_WINOTIFY = True
except ImportError:
    HAVE_WINOTIFY = False


APP_ID = "Bridge"


def notify(title: str, message: str, open_path: Optional[Path] = None) -> None:
    """Fire a desktop notification. Clicking opens `open_path` in Explorer."""
    if not HAVE_WINOTIFY:
        # Last-ditch: print to the console so users running from a terminal
        # still see what happened.
        print(f"[{title}] {message}", file=sys.stderr, flush=True)
        return
    try:
        toast = Notification(app_id=APP_ID, title=title, msg=message, duration="short")
        toast.set_audio(audio.Default, loop=False)
        if open_path is not None:
            toast.add_actions(label="Open folder",
                              launch=f"explorer.exe /select,\"{open_path}\"")
        toast.show()
    except Exception:
        pass


def reveal_in_explorer(path: Path) -> None:
    """Open Explorer with `path` selected. No-op on non-Windows."""
    if sys.platform != "win32":
        return
    try:
        subprocess.Popen(["explorer.exe", "/select,", str(path)])
    except OSError:
        pass
