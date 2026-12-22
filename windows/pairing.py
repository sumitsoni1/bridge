"""QR pairing window. Port of mac/Sources/Connector/PairingWindow.swift.

The QR payload is the exact same JSON shape the Mac shows -- see PROTOCOL.md.
The phone's QR scanner and MainActivity consume this without any Mac-vs-Windows
branch; what matters is the `name` field (shown as "Paired with <name>") and
the `key` (the AES-256 secret that never travels over the network).
"""
from __future__ import annotations

import json
import tkinter as tk
from tkinter import ttk
from typing import List

import qrcode
from PIL import Image, ImageTk

from config import Config
from netutil import interfaces, primary_ip
from server import display_name
from wire import TCP_PORT


def _hosts() -> List[str]:
    hs = [i.address for i in interfaces()]
    if not hs:
        p = primary_ip()
        if p:
            hs = [p]
    return hs


def _payload() -> str:
    cfg = Config.shared().data
    obj = {
        "app": "connector",
        "v": 1,
        "id": cfg.macId,
        "name": display_name(),
        "port": TCP_PORT,
        "hosts": _hosts(),
        "key": cfg.key,
    }
    # Compact + sorted keys -- matches the Mac's JSONSerialization(.sortedKeys).
    return json.dumps(obj, separators=(",", ":"), sort_keys=True)


def _qr_image(text: str, side: int = 264) -> Image.Image:
    qr = qrcode.QRCode(
        version=None,
        error_correction=qrcode.constants.ERROR_CORRECT_M,
        box_size=10,
        border=2,
    )
    qr.add_data(text)
    qr.make(fit=True)
    img = qr.make_image(fill_color="black", back_color="white").convert("RGB")
    # Integer scale keeps QR modules sharp.
    w, _ = img.size
    scale = max(1, side // w)
    return img.resize((w * scale, w * scale), Image.NEAREST)


class PairingWindow:
    """Modal window owned by the tk main thread. Call show() from the main
    thread (the tray marshals this with root.after)."""

    def __init__(self, root: tk.Tk) -> None:
        self._root = root
        self._win: tk.Toplevel | None = None

    def show(self) -> None:
        if self._win is not None and self._win.winfo_exists():
            self._win.lift()
            self._win.focus_force()
            return

        hosts = _hosts()
        img = _qr_image(_payload(), side=264)

        win = tk.Toplevel(self._root)
        win.title("Bridge")
        win.resizable(False, False)
        win.attributes("-topmost", True)
        # Match the Mac's palette: dark navy chrome, cream canvas, gold accent.
        win.configure(bg="#0E1A2B")

        frm = tk.Frame(win, bg="#0E1A2B", padx=28, pady=22)
        frm.pack()

        tk.Label(frm, text="Pair your phone",
                 fg="#F3EDE2", bg="#0E1A2B",
                 font=("Segoe UI", 16, "bold")).pack(pady=(0, 14))

        # White card holds the QR so the scanner has quiet margins.
        card = tk.Frame(frm, bg="white", bd=0, highlightthickness=0)
        card.pack(padx=4, pady=4)
        tkimg = ImageTk.PhotoImage(img)
        qr_lbl = tk.Label(card, image=tkimg, bg="white", bd=0)
        qr_lbl.image = tkimg  # keep a ref -- tk garbage-collects otherwise
        qr_lbl.pack(padx=18, pady=18)

        tk.Label(frm,
                 text=("Open Bridge on your Android phone\n"
                       "and tap “Scan QR to pair”.\n"
                       "Both devices must be on the same Wi-Fi or hotspot."),
                 fg="#F3EDE2", bg="#0E1A2B",
                 font=("Segoe UI", 10), justify="center").pack(pady=(14, 8))

        host_line = f"{display_name()} · {', '.join(hosts)}" if hosts else "No network connection"
        tk.Label(frm, text=host_line,
                 fg=("#C9A45C" if hosts else "#E74C3C"),
                 bg="#0E1A2B", font=("Segoe UI", 9)).pack(pady=(0, 4))

        tk.Button(frm, text="Close", command=win.destroy,
                  bg="#C9A45C", fg="#0E1A2B", bd=0, padx=16, pady=4,
                  activebackground="#B8933A", font=("Segoe UI", 9, "bold")).pack(pady=(10, 0))

        win.protocol("WM_DELETE_WINDOW", self._on_close)
        self._win = win
        win.update_idletasks()
        # Centre on the primary monitor.
        w, h = win.winfo_width(), win.winfo_height()
        sw, sh = win.winfo_screenwidth(), win.winfo_screenheight()
        win.geometry(f"+{(sw - w) // 2}+{(sh - h) // 3}")
        win.focus_force()

    def close(self) -> None:
        if self._win is not None and self._win.winfo_exists():
            self._win.destroy()
        self._win = None

    def _on_close(self) -> None:
        self._win = None
