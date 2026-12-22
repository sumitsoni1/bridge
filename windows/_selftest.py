"""Protocol self-tests. Run before every release:

    python _selftest.py

These check the one class of bug that silently kills a phone connection:
AAD drift from Wire.swift. If the AAD bytes don't match frame-for-frame, the
phone's AES-GCM check fails and the connection closes with no error.

These tests do NOT require the phone or the Mac to be running. They verify:
1. AAD bytes match what Wire.swift produces for the same inputs.
2. seal/open round-trip (own ciphertext decrypts back to plaintext).
3. Header / Reply encode/decode round-trips.
"""
from __future__ import annotations

import struct
import sys

import wire


def test_aad_bytes() -> None:
    """Spec: MAGIC(4) | VERSION(1) | dir(1) | seq(u64 BE)(8) | challenge(16) = 30 bytes."""
    challenge = b"\x01" * 16
    aad = wire.aad(wire.DIR_TO_MAC, 0, challenge)
    assert len(aad) == 30, f"AAD len {len(aad)} != 30"
    assert aad[:4] == b"CNCT", "wrong magic"
    assert aad[4] == 1, "wrong version"
    assert aad[5] == 0, "wrong dir"
    assert aad[6:14] == b"\x00" * 8, "seq not u64 BE zero"
    assert aad[14:] == challenge, "challenge misaligned"

    aad7 = wire.aad(wire.DIR_TO_PHONE, 7, challenge)
    assert aad7[5] == 1
    assert aad7[6:14] == struct.pack(">Q", 7)
    print("  aad bytes             OK")


def test_round_trip() -> None:
    key = b"\x00" * 32
    challenge = b"\xab" * 16
    plain = b"hello phone, this is a frame"
    seq = 42
    frame = wire.seal(plain, key, wire.aad(wire.DIR_TO_PHONE, seq, challenge))

    # Frame shape: 4-byte length | body
    length = struct.unpack(">I", frame[:4])[0]
    assert length == len(frame) - 4, "length prefix off"
    assert length >= 28, "body smaller than nonce+tag"

    body = frame[4:]
    out = wire.open_frame(body, key, wire.aad(wire.DIR_TO_PHONE, seq, challenge))
    assert out == plain, f"round-trip mismatch: {out!r} != {plain!r}"
    print("  seal/open round-trip  OK")


def test_wrong_aad_fails() -> None:
    """Wrong direction, wrong seq, or wrong challenge must all refuse to decrypt."""
    key = b"\x00" * 32
    challenge = b"\xab" * 16
    plain = b"secret"
    frame = wire.seal(plain, key, wire.aad(wire.DIR_TO_PHONE, 5, challenge))
    body = frame[4:]

    for label, bad in [
        ("wrong dir", wire.aad(wire.DIR_TO_MAC, 5, challenge)),
        ("wrong seq", wire.aad(wire.DIR_TO_PHONE, 6, challenge)),
        ("wrong challenge", wire.aad(wire.DIR_TO_PHONE, 5, b"\x00" * 16)),
    ]:
        try:
            wire.open_frame(body, key, bad)
        except Exception:
            continue
        raise AssertionError(f"{label} decrypted but should have failed")
    print("  AAD tamper detection  OK")


def test_header_reply_roundtrip() -> None:
    h = wire.Header(type="file", name="x.png", size=1234, device="PC", rport=53119)
    assert wire.Header.decode(h.encode()) == h
    r = wire.Reply(ok=True, mac="PC", saved="x.png")
    assert wire.Reply.decode(r.encode()) == r
    r2 = wire.Reply(ok=False, mac="PC", error="nope")
    assert wire.Reply.decode(r2.encode()) == r2
    # None-valued fields must be omitted from the JSON (matches Swift's encoder).
    import json
    assert "error" not in json.loads(r.encode().decode())
    assert "saved" not in json.loads(r2.encode().decode())
    print("  Header/Reply JSON     OK")


def main() -> int:
    print("Wire self-tests:")
    test_aad_bytes()
    test_round_trip()
    test_wrong_aad_fails()
    test_header_reply_roundtrip()
    print("all passed.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
