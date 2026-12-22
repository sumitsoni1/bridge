"""Local network helpers + UDP beacon.

Port of mac/Sources/Connector/Network+Beacon.swift. The beacon is the fallback
for when Bonjour doesn't work -- notably on a phone hotspot, where mDNS is
typically disabled by the Android client. The phone listens on UDP 53118 for:
    {"app":"connector","id":"<id>","port":53117}
"""
from __future__ import annotations

import ipaddress
import json
import socket
import threading
import time
from dataclasses import dataclass
from typing import List, Optional

from wire import BEACON_PORT, TCP_PORT

try:
    import psutil  # type: ignore
    HAVE_PSUTIL = True
except ImportError:
    HAVE_PSUTIL = False


@dataclass
class LocalInterface:
    name: str
    address: str
    broadcast: Optional[str]


def _broadcast_from(ip: str, netmask: str) -> Optional[str]:
    try:
        net = ipaddress.IPv4Network(f"{ip}/{netmask}", strict=False)
        return str(net.broadcast_address)
    except ValueError:
        return None


def interfaces() -> List[LocalInterface]:
    """Active IPv4 interfaces (Wi-Fi, Ethernet, hotspot). Skips loopback,
    link-local (169.254.*), and virtual adapters that the Mac version also
    excludes (utun / awdl / llw equivalents)."""
    out: List[LocalInterface] = []
    if HAVE_PSUTIL:
        addrs = psutil.net_if_addrs()
        stats = psutil.net_if_stats()
        for name, infos in addrs.items():
            if name in stats and not stats[name].isup:
                continue
            lname = name.lower()
            # Windows virtual adapter names and common VPN bridges. Not exhaustive --
            # if a legitimate interface is skipped, the primary-IP fallback below
            # will still get the main LAN onto the beacon list.
            if any(s in lname for s in ("loopback", "vethernet", "vmware",
                                        "virtualbox", "hyper-v", "tap-", "tunnel")):
                continue
            for info in infos:
                if info.family != socket.AF_INET:
                    continue
                ip = info.address
                if ip.startswith("127.") or ip.startswith("169.254."):
                    continue
                bcast = info.broadcast or (_broadcast_from(ip, info.netmask)
                                           if info.netmask else None)
                out.append(LocalInterface(name=name, address=ip, broadcast=bcast))
    # Fallback: at least surface the primary LAN IP. Works on every OS and
    # covers the case where psutil missed the right adapter.
    if not out:
        ip = primary_ip()
        if ip:
            out.append(LocalInterface(name="primary", address=ip,
                                      broadcast="255.255.255.255"))
    return out


def primary_ip() -> Optional[str]:
    """The IP another device on this network would see us from. UDP connect
    only populates the routing table -- no packet is sent -- so this works
    offline too."""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("8.8.8.8", 80))
        return s.getsockname()[0]
    except OSError:
        return None
    finally:
        s.close()


class Beacon:
    """UDP broadcast every 3s on port 53118 while enabled. Fire-and-forget,
    like the Mac version -- a dropped broadcast just means the phone's
    discovery takes a little longer, not a failure."""

    def __init__(self) -> None:
        self._thread: Optional[threading.Thread] = None
        self._stop = threading.Event()
        self._mac_id: str = ""

    def start(self, mac_id: str) -> None:
        if self._thread is not None:
            return
        self._mac_id = mac_id
        self._stop.clear()
        t = threading.Thread(target=self._loop, name="bridge-beacon", daemon=True)
        t.start()
        self._thread = t

    def stop(self) -> None:
        self._stop.set()
        self._thread = None

    def _loop(self) -> None:
        payload = json.dumps(
            {"app": "connector", "id": self._mac_id, "port": TCP_PORT},
            separators=(",", ":"),
        ).encode("utf-8")
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        try:
            while not self._stop.is_set():
                for iface in interfaces():
                    if not iface.broadcast:
                        continue
                    try:
                        sock.sendto(payload, (iface.broadcast, BEACON_PORT))
                    except OSError:
                        # Interface went away between listing and sending; try the
                        # rest. The next 3s tick re-lists interfaces.
                        continue
                # The Mac uses a 3s dispatch timer. Match it so a phone that
                # expects to see the beacon within ~6s still does.
                self._stop.wait(3.0)
        finally:
            sock.close()
