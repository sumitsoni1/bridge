#!/usr/bin/env python3
"""Bridge for Windows -- entry point.

Starts the tray icon + TCP server on port 53117 + UDP beacon + Bonjour. The
phone talks to this exactly as it talks to the Mac; the same APK pairs with
either.

Run:
    python bridge.py            (dev)
    serve.bat                   (one-click for end users; installs deps too)

The byte-exact protocol is in ../PROTOCOL.md. Shared design notes are in
CLAUDE.md next to this file.
"""
from __future__ import annotations

import sys


def main() -> int:
    try:
        from tray import run
    except ImportError as e:
        print(
            "Bridge is missing a dependency:\n  "
            f"{e}\n\n"
            "Install them with:\n  "
            "pip install -r requirements.txt",
            file=sys.stderr,
        )
        return 1
    run()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
