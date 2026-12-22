"""Bonjour / mDNS advertisement of `_connector._tcp` on port 53117.

Matches what Server.swift does implicitly through NWListener.service. The
phone uses this as one discovery method (alongside the UDP beacon and the
last-known-host cache). Not required for correctness -- if zeroconf is
unavailable or mDNS is blocked, the beacon handles discovery.
"""
from __future__ import annotations

import socket
from typing import List, Optional

from netutil import interfaces
from wire import SERVICE_TYPE, TCP_PORT

try:
    from zeroconf import ServiceInfo, Zeroconf
    HAVE_ZEROCONF = True
except ImportError:
    HAVE_ZEROCONF = False


class Bonjour:
    def __init__(self) -> None:
        self._zc = None
        self._info: Optional["ServiceInfo"] = None

    def start(self, name: str) -> None:
        if not HAVE_ZEROCONF or self._zc is not None:
            return
        addrs = self._addresses()
        if not addrs:
            return
        # Avoid collisions across networks / dot-bearing hostnames.
        instance = f"{name.replace('.', '-')}.{SERVICE_TYPE}"
        self._zc = Zeroconf()
        self._info = ServiceInfo(
            type_=SERVICE_TYPE,
            name=instance,
            addresses=addrs,
            port=TCP_PORT,
            server=f"{socket.gethostname().split('.')[0]}.local.",
            properties={},
        )
        try:
            self._zc.register_service(self._info)
        except Exception:
            # Common cases: port 5353 blocked by firewall, another Zeroconf
            # already on the box. Beacon path still works, so swallow.
            self.stop()

    def stop(self) -> None:
        if self._zc is None:
            return
        try:
            if self._info is not None:
                self._zc.unregister_service(self._info)
            self._zc.close()
        except Exception:
            pass
        self._zc = None
        self._info = None

    def _addresses(self) -> List[bytes]:
        out: List[bytes] = []
        for iface in interfaces():
            try:
                out.append(socket.inet_aton(iface.address))
            except OSError:
                continue
        return out
