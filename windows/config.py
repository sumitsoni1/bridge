"""Persistent settings in %APPDATA%\\Connector\\config.json.

Port of mac/Sources/Connector/Config.swift. The Mac stores the same JSON shape
at ~/Library/Application Support/Connector/config.json. The phone doesn't care
which one it is talking to; the key in the QR is what matters.
"""
from __future__ import annotations

import base64
import json
import os
import secrets
import tempfile
import threading
import uuid
from dataclasses import asdict, dataclass, field
from pathlib import Path
from typing import Optional

from wire import TCP_PORT  # not used here, re-exported for callers of Config


def _default_base_folder() -> Path:
    """Where screenshots and files are saved. Same layout as Mac's ~/Desktop/Bridge."""
    desktop = Path(os.path.expandvars(r"%USERPROFILE%")) / "Desktop"
    return desktop / "Bridge"


def _default_config_dir() -> Path:
    """Windows equivalent of ~/Library/Application Support/Connector/."""
    appdata = os.environ.get("APPDATA")
    if not appdata:                          # not on Windows (dev on Mac): keep layout parallel
        appdata = str(Path.home() / ".config")
    return Path(appdata) / "Connector"


@dataclass
class ConfigData:
    macId: str                               # kept as `macId` for QR/JSON compatibility
    key: str                                 # base64-encoded 32-byte AES-256 key
    pairedDevice: Optional[str] = None
    enabled: bool = True
    phoneHost: Optional[str] = None          # last authenticated source address
    phonePort: Optional[int] = None          # from the phone's `rport` header field


class Config:
    """Thread-safe accessor for the on-disk config. Behaviour matches Config.swift:

    - Missing file: generate a fresh macId + 256-bit key and write.
    - Corrupt file: refused (raised), because silently overwriting records would
      lose the paired phone.
    - update(): mutate via a callback, then atomically save.
    """

    _instance: Optional["Config"] = None
    _singleton_lock = threading.Lock()

    @classmethod
    def shared(cls) -> "Config":
        with cls._singleton_lock:
            if cls._instance is None:
                cls._instance = cls()
            return cls._instance

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self.base_folder = _default_base_folder()
        self.screenshots_folder = self.base_folder / "Screenshots"
        self.files_folder = self.base_folder / "Files"
        self._dir = _default_config_dir()
        self._dir.mkdir(parents=True, exist_ok=True)
        self._path = self._dir / "config.json"
        self._data = self._load_or_create()

    # ---- IO --------------------------------------------------------------

    def _load_or_create(self) -> ConfigData:
        if self._path.exists():
            raw = self._path.read_text(encoding="utf-8")
            obj = json.loads(raw)
            fields = ConfigData.__dataclass_fields__
            return ConfigData(**{k: obj.get(k) for k in fields if k in obj or k in ("macId", "key")})
        data = ConfigData(macId=str(uuid.uuid4()), key=self._new_key())
        self._save(data)
        return data

    @staticmethod
    def _new_key() -> str:
        return base64.b64encode(secrets.token_bytes(32)).decode("ascii")

    def _save(self, data: ConfigData) -> None:
        # Atomic write: temp file in the same dir, then replace. A crash leaves
        # the old config intact rather than a truncated one.
        self._dir.mkdir(parents=True, exist_ok=True)
        fd, tmp_path = tempfile.mkstemp(prefix=".config.", suffix=".tmp", dir=str(self._dir))
        tmp = Path(tmp_path)
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as fh:
                json.dump({k: v for k, v in asdict(data).items() if v is not None},
                          fh, ensure_ascii=False)
                fh.flush()
                os.fsync(fh.fileno())
            os.replace(tmp, self._path)
        except BaseException:
            try: tmp.unlink()
            except OSError: pass
            raise

    # ---- Accessors -------------------------------------------------------

    @property
    def data(self) -> ConfigData:
        with self._lock:
            # Shallow copy so callers can't mutate our state.
            return ConfigData(**asdict(self._data))

    @property
    def symmetric_key(self) -> bytes:
        return base64.b64decode(self.data.key)

    def update(self, mutate) -> None:
        """Apply `mutate(data)` under the lock, then atomically save."""
        with self._lock:
            mutate(self._data)
            snapshot = ConfigData(**asdict(self._data))
        self._save(snapshot)

    def rotate_key(self) -> None:
        """Pair-New-Phone: new AES key + new id, clear the paired phone's address."""
        def change(d: ConfigData) -> None:
            d.macId = str(uuid.uuid4())
            d.key = self._new_key()
            d.pairedDevice = None
            d.phoneHost = None
            d.phonePort = None
        self.update(change)

    def ensure_folders(self) -> None:
        self.screenshots_folder.mkdir(parents=True, exist_ok=True)
        self.files_folder.mkdir(parents=True, exist_ok=True)
