"""System tray icon + menu. Port of the menu bits of AppDelegate.swift.

Threading model (important, breaks in subtle ways if wrong):
- tk.Tk() owns the MAIN THREAD. Its mainloop() runs until quit().
- pystray.Icon runs on a background thread (run_detached).
- Menu callbacks fire on the pystray thread. To touch any tk widget they MUST
  marshal onto the tk thread via root.after(0, fn).
- Server, Beacon and Bonjour each own their own background thread(s).
"""
from __future__ import annotations

import os
import sys
import threading
import tkinter as tk
from pathlib import Path
from tkinter import filedialog, messagebox, simpledialog
from typing import Optional

try:
    from PIL import Image
    import pystray
    from pystray import Menu, MenuItem
    HAVE_TRAY = True
except ImportError:
    HAVE_TRAY = False

from bonjour import Bonjour
from config import Config
from netutil import Beacon
from notifier import notify, reveal_in_explorer
from pairing import PairingWindow
from phonelink import LinkError, PhoneLink
from server import Server, ServerDelegate, display_name


ICON_CANDIDATES = (
    # Shipped-zip layout (icon/ next to bridge.py) wins over the dev layout
    # (../icon/ in the git repo) so the end-user install doesn't need the
    # repo tree.
    "icon/bridge-icon-512.png",
    "icon/bridge-icon-192.png",
    "icon/bridge-icon-1024.png",
    "../icon/bridge-icon-512.png",
    "../icon/bridge-icon-192.png",
    "../icon/bridge-icon-1024.png",
)


def _icon_image() -> "Image.Image":
    """Load the Bridge icon. Falls back to a plain navy square if the asset is
    missing, so the tray still shows something and we can debug missing files."""
    here = Path(__file__).resolve().parent
    for rel in ICON_CANDIDATES:
        p = here / rel
        if p.exists():
            return Image.open(p).convert("RGBA")
    # Flat 64x64 fallback in the brand navy. Enough to click on.
    return Image.new("RGBA", (64, 64), (14, 26, 43, 255))


class BridgeApp:
    def __init__(self) -> None:
        # tkinter root. Hidden -- we only need it for dialogs + after() marshalling.
        self.root = tk.Tk()
        self.root.withdraw()
        self.root.title("Bridge")

        self.server = Server()
        self.beacon = Beacon()
        self.bonjour = Bonjour()
        self.phone = PhoneLink()
        self.pairing_window = PairingWindow(self.root)
        self._icon: Optional["pystray.Icon"] = None
        self._receiving = True   # mirrors Config.enabled; menu toggle flips both

        self.server.delegate = ServerDelegate(
            did_pair=self._on_pair,
            did_receive=self._on_receive,
            did_fail=self._on_fail,
        )

    # ---- lifecycle --------------------------------------------------------

    def start(self) -> None:
        self._receiving = Config.shared().data.enabled
        if self._receiving:
            self._start_services()

        if not HAVE_TRAY:
            # Headless fallback: no tray, but the server + beacon still run.
            # Useful for CI and the first-time "does Python at least launch"
            # smoke test before pystray/pillow are installed.
            print("pystray/pillow not available; running headless.", file=sys.stderr)
            self.root.mainloop()
            return

        self._icon = pystray.Icon(
            "bridge", _icon_image(), "Bridge",
            menu=self._menu(),
        )
        # Detached: pystray runs in its own thread so the main tk thread can
        # own the UI event loop.
        self._icon.run_detached()
        self.root.mainloop()

    def quit(self) -> None:
        self._stop_services()
        if self._icon is not None:
            self._icon.stop()
        try:
            self.root.quit()
        except Exception:
            pass
        # Belt-and-braces: tk.quit() doesn't always tear down daemon threads
        # fast enough on Windows. Explicit exit guarantees the process ends.
        os._exit(0)

    # ---- services --------------------------------------------------------

    def _start_services(self) -> None:
        try:
            self.server.start()
        except RuntimeError as e:
            self._fatal(str(e))
            return
        cfg = Config.shared().data
        self.beacon.start(cfg.macId)
        self.bonjour.start(display_name())

    def _stop_services(self) -> None:
        self.bonjour.stop()
        self.beacon.stop()
        self.server.stop()

    # ---- menu ------------------------------------------------------------

    def _menu(self) -> "Menu":
        return Menu(
            MenuItem(
                lambda _: f"Receiving: {'On' if self._receiving else 'Off'}",
                self._toggle_receiving,
            ),
            Menu.SEPARATOR,
            MenuItem("Pair new phone…", self._menu_pair),
            MenuItem("Send file to phone…", self._menu_send_file,
                     enabled=lambda _: self._has_phone()),
            MenuItem("Send text to phone…", self._menu_send_text,
                     enabled=lambda _: self._has_phone()),
            MenuItem("Open received files", self._menu_open_folder),
            Menu.SEPARATOR,
            MenuItem(lambda _: f"This PC: {display_name()}", None, enabled=False),
            MenuItem(lambda _: self._paired_label(), None, enabled=False),
            Menu.SEPARATOR,
            MenuItem("Quit", self._menu_quit),
        )

    def _has_phone(self) -> bool:
        return bool(Config.shared().data.phoneHost)

    def _paired_label(self) -> str:
        d = Config.shared().data.pairedDevice
        return f"Paired: {d}" if d else "Not paired"

    # ---- menu actions (fire on the pystray thread) -----------------------
    # Every one of these marshals onto the tk thread before touching a widget.

    def _toggle_receiving(self, _icon=None, _item=None) -> None:
        self._receiving = not self._receiving
        Config.shared().update(lambda d: setattr(d, "enabled", self._receiving))
        if self._receiving:
            self._start_services()
        else:
            self._stop_services()
        if self._icon is not None:
            self._icon.update_menu()

    def _menu_pair(self, _icon=None, _item=None) -> None:
        # Rotate the key (same posture as the Mac: a fresh pairing locks out
        # the previously paired phone). Then open the QR window.
        Config.shared().rotate_key()
        self.root.after(0, self.pairing_window.show)

    def _menu_send_file(self, _icon=None, _item=None) -> None:
        self.root.after(0, self._dialog_send_file)

    def _menu_send_text(self, _icon=None, _item=None) -> None:
        self.root.after(0, self._dialog_send_text)

    def _menu_open_folder(self, _icon=None, _item=None) -> None:
        cfg = Config.shared()
        cfg.ensure_folders()
        reveal_in_explorer(cfg.base_folder)

    def _menu_quit(self, _icon=None, _item=None) -> None:
        self.root.after(0, self.quit)

    # ---- tk-thread dialogs -----------------------------------------------

    def _dialog_send_file(self) -> None:
        paths = filedialog.askopenfilenames(parent=self.root, title="Send to phone")
        if not paths:
            return
        files = [Path(p) for p in paths]
        threading.Thread(target=self._do_send_files, args=(files,),
                         name="bridge-send", daemon=True).start()

    def _dialog_send_text(self) -> None:
        text = simpledialog.askstring("Send text to phone", "Message:", parent=self.root)
        if not text:
            return
        threading.Thread(target=self._do_send_text, args=(text,),
                         name="bridge-text", daemon=True).start()

    # ---- background workers ---------------------------------------------

    def _do_send_files(self, files) -> None:
        saved, failed = self.phone.send_files(files)
        if saved and not failed:
            notify("Sent to phone",
                   f"{len(saved)} file(s): {', '.join(saved[:3])}"
                   + ("…" if len(saved) > 3 else ""))
        elif saved and failed:
            notify("Sent partly",
                   f"{len(saved)} ok, {len(failed)} failed — first: {failed[0][1]}")
        else:
            notify("Send failed", failed[0][1] if failed else "Unknown error")

    def _do_send_text(self, text: str) -> None:
        try:
            preview = self.phone.send_text(text)
            notify("Text sent", preview)
        except LinkError as e:
            notify("Send failed", e.args[0])

    # ---- server delegate (fires on session thread) ----------------------

    def _on_pair(self, device: str) -> None:
        # Pairing is over -- the phone sent a 'pair' frame, so we can dismiss
        # the QR window. Marshal onto the tk thread for the UI teardown.
        self.root.after(0, self.pairing_window.close)
        notify("Phone paired", device)

    def _on_receive(self, path: Path, kind: str) -> None:
        notify(
            "Screenshot received" if kind == "screenshot" else "File received",
            path.name,
            open_path=path,
        )

    def _on_fail(self, message: str) -> None:
        notify("Bridge error", message)

    def _fatal(self, message: str) -> None:
        messagebox.showerror("Bridge", message)
        self.quit()


def run() -> None:
    BridgeApp().start()
