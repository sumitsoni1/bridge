"""Shared protocol constants and framing. See ../PROTOCOL.md.

Byte-exact port of mac/Sources/Connector/Wire.swift. If the two drift, the
phone's AES-GCM check will fail (wrong AAD) and the connection closes silently,
which is painful to debug -- so keep this file in lockstep.
"""
from __future__ import annotations

import json
import os
import secrets
import struct
from dataclasses import asdict, dataclass
from typing import Optional

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

MAGIC = b"CNCT"
VERSION = 1
TCP_PORT = 53117          # transfer server on this machine
BEACON_PORT = 53118       # UDP beacon broadcast
PHONE_PORT = 53119        # default phone-side port; phone reports its own in `rport`
SERVICE_TYPE = "_connector._tcp."  # zeroconf wants the trailing dot
MAX_FRAME = 1 << 20       # 1 MiB
CHUNK = 256 * 1024        # 256 KiB plaintext per data frame
DIR_TO_MAC = 0            # phone -> desktop
DIR_TO_PHONE = 1          # desktop -> phone


def aad(direction: int, seq: int, challenge: bytes) -> bytes:
    """Additional-authenticated-data for one AES-GCM frame.

    MAGIC | VERSION | dir | seq (u64 BE) | challenge (16 bytes)
    The challenge + seq together block replay, reorder and truncation attacks.
    """
    return MAGIC + bytes([VERSION, direction]) + struct.pack(">Q", seq) + challenge


def seal(plain: bytes, key: bytes, aad_bytes: bytes) -> bytes:
    """Returns a full frame: len (u32 BE) | nonce (12) | ciphertext | tag (16)."""
    nonce = os.urandom(12)
    ct_and_tag = AESGCM(key).encrypt(nonce, plain, aad_bytes)
    body = nonce + ct_and_tag
    return struct.pack(">I", len(body)) + body


def open_frame(body: bytes, key: bytes, aad_bytes: bytes) -> bytes:
    """`body` is everything after the length prefix."""
    nonce, ct_and_tag = body[:12], body[12:]
    return AESGCM(key).decrypt(nonce, ct_and_tag, aad_bytes)


# ---- Messages ---------------------------------------------------------------
# Kept as dataclasses so the encode/decode is one line and type-checkers help.
# Only non-None fields are serialised -- Swift's JSONEncoder does the same.

@dataclass
class Header:
    type: str
    name: Optional[str] = None
    size: Optional[int] = None
    device: Optional[str] = None
    rport: Optional[int] = None       # phone -> desktop: where the phone accepts files
    text: Optional[str] = None        # type="text" carries its payload inline

    def encode(self) -> bytes:
        return json.dumps({k: v for k, v in asdict(self).items() if v is not None},
                          separators=(",", ":")).encode("utf-8")

    @classmethod
    def decode(cls, data: bytes) -> "Header":
        obj = json.loads(data.decode("utf-8"))
        return cls(**{k: obj.get(k) for k in cls.__dataclass_fields__})


@dataclass
class Reply:
    ok: bool
    mac: Optional[str] = None         # the paired desktop's display name
    saved: Optional[str] = None
    error: Optional[str] = None

    def encode(self) -> bytes:
        return json.dumps({k: v for k, v in asdict(self).items() if v is not None},
                          separators=(",", ":")).encode("utf-8")

    @classmethod
    def decode(cls, data: bytes) -> "Reply":
        obj = json.loads(data.decode("utf-8"))
        return cls(**{k: obj.get(k) for k in cls.__dataclass_fields__})


def new_challenge() -> bytes:
    """16 random bytes, same as the Mac's hello challenge."""
    return secrets.token_bytes(16)


def read_u32_be(data: bytes) -> int:
    return struct.unpack(">I", data)[0]
