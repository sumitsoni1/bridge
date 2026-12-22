"""PC -> phone sender. Port of mac/Sources/Connector/PhoneLink.swift.

Same framing as Server with the roles swapped: the PC connects to the phone's
rport (default 53119), the phone sends the challenge, the PC sends header +
data frames (dir=1), the phone replies (dir=0). One file per connection.

Blocking sockets with timeouts -- simpler than the Mac's NWConnection wrapper
and fine for one-off transfers.
"""
from __future__ import annotations

import os
import socket
from pathlib import Path
from typing import Callable, List, Optional, Tuple

from config import Config
from server import display_name
from wire import (CHUNK, DIR_TO_MAC, DIR_TO_PHONE, MAGIC, MAX_FRAME, PHONE_PORT,
                  VERSION, Header, Reply, aad, open_frame, read_u32_be, seal)


class LinkError(Exception):
    pass


UNKNOWN_PHONE = LinkError(
    "The phone hasn't connected yet -- open Bridge on the phone once."
)
UNREACHABLE = LinkError(
    "Phone not reachable -- open Bridge on the phone and use the same Wi-Fi or hotspot."
)
NOT_BRIDGE = LinkError("Something other than Bridge answered on the phone's address.")
BAD_REPLY = LinkError("The phone sent a bad reply.")
CLOSED = LinkError("The phone closed the connection -- try pairing again.")
TEXT_TOO_LONG = LinkError("That text is too long to send in one message.")


Progress = Callable[[int, int, str, float], None]           # i, total, name, fraction
Completion = Callable[[List[str], List[Tuple[str, str]]], None]


# ---- transport --------------------------------------------------------------

def _connect(host: str, port: int, timeout: float = 3.0) -> socket.socket:
    try:
        s = socket.create_connection((host, port), timeout=timeout)
    except OSError as e:
        raise UNREACHABLE from e
    s.settimeout(30)
    return s


def _recv_exact(sock: socket.socket, n: int) -> bytes:
    buf = bytearray()
    while len(buf) < n:
        try:
            chunk = sock.recv(n - len(buf))
        except OSError as e:
            raise CLOSED from e
        if not chunk:
            raise CLOSED
        buf.extend(chunk)
    return bytes(buf)


def _read_hello(sock: socket.socket) -> bytes:
    hello = _recv_exact(sock, 21)
    if hello[:4] != MAGIC or hello[4] != VERSION:
        raise NOT_BRIDGE
    return hello[5:]  # 16-byte challenge


def _write_frame(sock: socket.socket, plain: bytes, key: bytes,
                 challenge: bytes, seq: int) -> None:
    sock.sendall(seal(plain, key, aad(DIR_TO_PHONE, seq, challenge)))


def _read_reply(sock: socket.socket, key: bytes, challenge: bytes) -> Reply:
    lb = _recv_exact(sock, 4)
    length = read_u32_be(lb)
    if length < 28 or length > MAX_FRAME:
        raise BAD_REPLY
    body = _recv_exact(sock, length)
    try:
        plain = open_frame(body, key, aad(DIR_TO_MAC, 0, challenge))
    except Exception as e:
        raise BAD_REPLY from e
    try:
        return Reply.decode(plain)
    except (ValueError, KeyError) as e:
        raise BAD_REPLY from e


# ---- public API -------------------------------------------------------------

class PhoneLink:
    """Blocking sender used by menu actions. All methods raise LinkError on
    failure; the tray marshals the error back to a notification / toast."""

    def send_files(self, files: List[Path],
                   progress: Optional[Progress] = None) -> Tuple[List[str], List[Tuple[str, str]]]:
        """Returns (saved_names, failed_as_pairs). On an unreachable phone the
        rest of the files are failed without attempting -- same shortcut as the
        Mac, because the retry would fail the same way, only slower."""
        saved: List[str] = []
        failed: List[Tuple[str, str]] = []
        cfg = Config.shared().data
        host = cfg.phoneHost
        port = cfg.phonePort or PHONE_PORT
        key = Config.shared().symmetric_key
        total = len(files)

        if not host:
            return [], [(f.name, UNKNOWN_PHONE.args[0]) for f in files]

        for i, path in enumerate(files):
            name = path.name
            try:
                saved.append(self._send_one(path, host, port, key, i, total, progress))
            except LinkError as e:
                failed.append((name, e.args[0]))
                if e is UNREACHABLE:
                    for rest in files[i + 1:]:
                        failed.append((rest.name, e.args[0]))
                    break
            except OSError as e:
                failed.append((name, str(e)))
        return saved, failed

    def send_text(self, text: str) -> str:
        """Returns the preview the phone echoed back (up to 40 chars)."""
        cfg = Config.shared().data
        host = cfg.phoneHost
        port = cfg.phonePort or PHONE_PORT
        key = Config.shared().symmetric_key
        if not host:
            raise UNKNOWN_PHONE

        header = Header(type="text", device=display_name(), text=text).encode()
        if len(header) > MAX_FRAME - 1024:
            raise TEXT_TOO_LONG

        sock = _connect(host, port)
        try:
            challenge = _read_hello(sock)
            _write_frame(sock, header, key, challenge, 0)
            reply = _read_reply(sock, key, challenge)
        finally:
            try: sock.close()
            except OSError: pass

        if not reply.ok:
            raise LinkError(reply.error or "phone refused the text")
        return reply.saved or text[:40]

    # ---- internals --------------------------------------------------------

    def _send_one(self, path: Path, host: str, port: int, key: bytes,
                  i: int, total: int, progress: Optional[Progress]) -> str:
        if not path.is_file():
            raise LinkError("Folders can't be sent -- zip it first.")
        size = path.stat().st_size

        sock = _connect(host, port)
        try:
            challenge = _read_hello(sock)
            seq = 0
            header = Header(type="file", name=path.name, size=size,
                            device=display_name()).encode()
            _write_frame(sock, header, key, challenge, seq); seq += 1

            with path.open("rb") as fh:
                sent = 0
                while sent < size:
                    want = min(CHUNK, size - sent)
                    chunk = fh.read(want)
                    if not chunk:
                        raise LinkError("The file changed while it was being sent.")
                    _write_frame(sock, chunk, key, challenge, seq); seq += 1
                    sent += len(chunk)
                    if progress:
                        frac = sent / size if size > 0 else 1.0
                        try: progress(i, total, path.name, frac)
                        except Exception: pass
            if size == 0 and progress:
                try: progress(i, total, path.name, 1.0)
                except Exception: pass

            reply = _read_reply(sock, key, challenge)
        finally:
            try: sock.close()
            except OSError: pass

        if not reply.ok:
            raise LinkError(reply.error or "phone refused the file")
        return reply.saved or path.name
