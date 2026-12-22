"""TCP listener on port 53117 (phone -> this machine).

Port of mac/Sources/Connector/Server.swift. One connection = one message
(ping / pair / screenshot / file), exactly like the Mac. Byte-exact framing:
if this drifts from Wire.swift's AAD the phone's AES-GCM check silently fails.

Sessions run on their own daemon threads. The one accept thread owns the
listener socket and hands each accepted socket to a Session.
"""
from __future__ import annotations

import json
import os
import platform
import socket
import tempfile
import threading
import uuid
from dataclasses import dataclass
from pathlib import Path
from typing import Callable, Optional

from config import Config
from wire import (DIR_TO_MAC, DIR_TO_PHONE, MAGIC, MAX_FRAME, TCP_PORT,
                  VERSION, Header, Reply, aad, new_challenge, open_frame,
                  read_u32_be, seal)


# A friendly display name that goes into the QR `name` field and reply.mac.
# The Mac uses Host.current().localizedName ("Sumit's Mac"). On Windows the
# nearest is the computer name. Also accept an override from config so the user
# can customise it from the pairing window without affecting the real hostname.
def display_name() -> str:
    if platform.system() == "Windows":
        return os.environ.get("COMPUTERNAME") or socket.gethostname()
    return socket.gethostname().split(".")[0] or "PC"


# Server callbacks run on the session thread. UI code must marshal back onto
# the tk main thread itself (see tray.py for the pattern) -- the server does
# not care which thread it is called on.
Callback = Callable[..., None]


@dataclass
class ServerDelegate:
    did_pair: Optional[Callable[[str], None]] = None
    did_receive: Optional[Callable[[Path, str], None]] = None  # kind = "screenshot" | "file"
    did_fail: Optional[Callable[[str], None]] = None


class Server:
    def __init__(self, delegate: Optional[ServerDelegate] = None) -> None:
        self.delegate = delegate or ServerDelegate()
        self._sock: Optional[socket.socket] = None
        self._thread: Optional[threading.Thread] = None
        self._stop = threading.Event()

    @property
    def is_running(self) -> bool:
        return self._sock is not None

    def start(self) -> None:
        if self._sock is not None:
            return
        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        # Deliberately NOT SO_REUSEADDR: on Windows the default refuses to bind
        # if another process already holds 53117, which is exactly the
        # single-instance guard we want.
        try:
            sock.bind(("0.0.0.0", TCP_PORT))
            sock.listen(16)
        except OSError as e:
            sock.close()
            raise RuntimeError(
                f"Could not listen on port {TCP_PORT}: {e}. "
                "Is another copy of Bridge already running?"
            ) from e
        self._sock = sock
        self._stop.clear()
        t = threading.Thread(target=self._accept_loop, name="bridge-accept", daemon=True)
        t.start()
        self._thread = t

    def stop(self) -> None:
        self._stop.set()
        s = self._sock
        self._sock = None
        if s is not None:
            try: s.close()
            except OSError: pass

    def _accept_loop(self) -> None:
        sock = self._sock
        while not self._stop.is_set() and sock is not None:
            try:
                conn, addr = sock.accept()
            except OSError:
                return  # socket closed on stop()
            Session(conn, addr[0], self.delegate, Config.shared().symmetric_key).start()


class Session:
    """One phone connection. Same lifecycle as Session in Server.swift."""

    def __init__(self, conn: socket.socket, remote_host: str,
                 delegate: ServerDelegate, key: bytes) -> None:
        self.conn = conn
        self.remote_host = remote_host
        self.delegate = delegate
        self.key = key
        self.challenge = new_challenge()
        self.seq_in = 0
        self.seq_out = 0
        self._name = display_name()

    def start(self) -> None:
        t = threading.Thread(target=self._run, name="bridge-session", daemon=True)
        t.start()

    # ---- lifecycle ------------------------------------------------------

    def _run(self) -> None:
        try:
            # Plaintext hello: MAGIC | VERSION | challenge.
            self.conn.sendall(MAGIC + bytes([VERSION]) + self.challenge)
            plain = self._read_frame()
            if plain is None:
                return
            self._handle_header(plain)
        except (OSError, ValueError):
            pass
        finally:
            try: self.conn.close()
            except OSError: pass

    # ---- framing --------------------------------------------------------

    def _read_exact(self, n: int) -> Optional[bytes]:
        buf = bytearray()
        while len(buf) < n:
            try:
                chunk = self.conn.recv(n - len(buf))
            except OSError:
                return None
            if not chunk:
                return None
            buf.extend(chunk)
        return bytes(buf)

    def _read_frame(self) -> Optional[bytes]:
        lb = self._read_exact(4)
        if lb is None:
            return None
        length = read_u32_be(lb)
        # Nonce (12) + minimum GCM tag (16) = 28 is the smallest valid frame.
        if length < 28 or length > MAX_FRAME:
            return None
        body = self._read_exact(length)
        if body is None:
            return None
        try:
            plain = open_frame(
                body, self.key,
                aad(DIR_TO_MAC, self.seq_in, self.challenge),
            )
        except Exception:
            # Wrong key (not our paired phone) or tampered data -- same posture
            # as the Mac: close silently without replying.
            return None
        self.seq_in += 1
        return plain

    def _send_reply(self, reply: Reply) -> None:
        try:
            frame = seal(
                reply.encode(), self.key,
                aad(DIR_TO_PHONE, self.seq_out, self.challenge),
            )
            self.conn.sendall(frame)
            self.seq_out += 1
        except OSError:
            pass

    def _fail(self, error: str) -> None:
        self._send_reply(Reply(ok=False, mac=self._name, error=error))

    # ---- messages -------------------------------------------------------

    def _handle_header(self, plain: bytes) -> None:
        try:
            header = Header.decode(plain)
        except (ValueError, KeyError):
            return self._fail("bad header")

        self._remember_phone(header)

        t = header.type
        if t == "ping":
            return self._send_reply(Reply(ok=True, mac=self._name))
        if t == "pair":
            device = header.device or "Android phone"
            if self.delegate.did_pair:
                try: self.delegate.did_pair(device)
                except Exception: pass
            Config.shared().update(lambda d: setattr(d, "pairedDevice", device))
            return self._send_reply(Reply(ok=True, mac=self._name))
        if t in ("screenshot", "file"):
            return self._receive_file(header, kind=t)
        return self._fail("unknown type")

    def _remember_phone(self, header: Header) -> None:
        """Note the phone's address + rport so Windows->phone sends have a target.

        Only runs after the frame decrypted successfully, which proves it was
        sent by our paired phone.
        """
        if header.rport is None:
            return
        cfg = Config.shared().data
        if cfg.phoneHost != self.remote_host or cfg.phonePort != header.rport:
            def change(d) -> None:
                d.phoneHost = self.remote_host
                d.phonePort = header.rport
            Config.shared().update(change)

    def _receive_file(self, header: Header, kind: str) -> None:
        size = header.size
        if size is None or size < 0:
            return self._fail("missing size")

        cfg = Config.shared()
        cfg.ensure_folders()
        folder = cfg.screenshots_folder if kind == "screenshot" else cfg.files_folder

        fallback = "Screenshot.png" if kind == "screenshot" else "file"
        name = safe_filename(header.name or "", fallback)

        temp = folder / f".connector-{uuid.uuid4()}.part"
        try:
            with temp.open("wb") as fh:
                remaining = size
                while remaining > 0:
                    chunk = self._read_frame()
                    if chunk is None:
                        try: temp.unlink()
                        except OSError: pass
                        return  # connection already gone
                    if len(chunk) > remaining:
                        try: temp.unlink()
                        except OSError: pass
                        return
                    fh.write(chunk)
                    remaining -= len(chunk)
                fh.flush()
                os.fsync(fh.fileno())
        except OSError:
            try: temp.unlink()
            except OSError: pass
            return self._fail("cannot write on PC")

        dest = unique_path(folder, name)
        try:
            os.replace(temp, dest)
        except OSError:
            try: temp.unlink()
            except OSError: pass
            return self._fail("cannot save on PC")

        if self.delegate.did_receive:
            try: self.delegate.did_receive(dest, kind)
            except Exception: pass
        self._send_reply(Reply(ok=True, mac=self._name, saved=dest.name))


# ---- Filename helpers ------------------------------------------------------
# Mirror FileNames in Server.swift. Windows adds a few more banned characters
# (<>:"/\\|?*) because NTFS rejects them outright.

_WINDOWS_BAD = '<>:"/\\|?*'


def safe_filename(raw: str, fallback: str) -> str:
    # Strip any directory parts the phone might send.
    base = os.path.basename(raw.replace("\\", "/"))
    cleaned = []
    for ch in base:
        if ch in _WINDOWS_BAD or ord(ch) < 32:
            cleaned.append("_")
        else:
            cleaned.append(ch)
    name = "".join(cleaned).strip().strip(".")
    if not name:
        name = fallback
    if len(name.encode("utf-8")) > 200:
        stem, dot, ext = name.rpartition(".")
        name = (stem[:150] + (("." + ext) if dot else ""))
    return name


def unique_path(folder: Path, name: str) -> Path:
    """Append " (1)", " (2)", ... until the path doesn't exist. Matches the
    Mac's rule so repeat screenshots don't clobber each other."""
    stem, dot, ext = name.rpartition(".")
    if not dot:
        stem, ext = name, ""
    target = folder / name
    i = 1
    while target.exists():
        target = folder / (f"{stem} ({i}).{ext}" if ext else f"{stem} ({i})")
        i += 1
    return target
