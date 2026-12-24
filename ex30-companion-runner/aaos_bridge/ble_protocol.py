"""Small authenticated polling exchange over two GATT characteristics."""

import hashlib
import json
import os
import re
import secrets
import stat
import time
import uuid
import zlib
from dataclasses import dataclass
from pathlib import Path
from typing import Callable

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

from .telemetry import VEHICLE_FIELDS, trip_values, valid_field


CHALLENGE_UUID = "5e803a01-5f21-4044-8e73-0e586f41f001"
DATA_UUID = "5e803a02-5f21-4044-8e73-0e586f41f001"
MIN_MTU = 247
MAX_VALUE = 512
MAX_PEERS = 8
TTL = 10.0
# Optional slots follow the original 17 fields. Never renumber v1.
FIELDS = VEHICLE_FIELDS + ("display_prefs", "trip")


def generate_key(path: Path) -> str:
    """Caller displays the key once during interactive setup, never in a service log."""
    text = secrets.token_hex(16)
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w") as f:
        f.write(text + "\n")
    return text


def read_key(path: Path) -> bytes:
    with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb") as f:
        info = os.fstat(f.fileno())
        if not stat.S_ISREG(info.st_mode) or info.st_mode & 0o077 or info.st_uid != os.geteuid():
            raise PermissionError("BLE key must be a private file owned by the display user")
        text = f.read(35)
    if not re.fullmatch(rb"[0-9a-fA-F]{32}\n?", text):
        raise ValueError("Expected a 32-digit hexadecimal BLE key")
    return bytes.fromhex(text.decode("ascii"))


def _valid_field(name: str, value) -> bool:
    if name == "display_prefs":
        return type(value) is int and 0 <= value <= 3
    if name == "trip":
        return trip_values(value) is not None
    return valid_field(name, value)


def _decode_fields(payload: bytes) -> dict:
    values = json.loads(payload.decode("utf-8"))
    if not isinstance(values, list) or len(values) > len(FIELDS):
        raise ValueError("Invalid field count")
    fields = {name: value for name, value in zip(FIELDS, values) if value is not None}
    if len(values) == len(FIELDS) and not {"display_prefs", "trip"} <= fields.keys():
        raise ValueError("Incomplete trip extension")
    if not all(_valid_field(name, value) for name, value in fields.items()):
        raise ValueError("Invalid field type")
    return fields


def _compress(snapshot: dict) -> bytes:
    # Preserve human-readable telemetry and paired V/A values ahead of research
    # bytes. ATT limits one characteristic to 512 bytes, including nonce and tag.
    data = dict(snapshot)
    optional = [k for k in data if re.fullmatch("[0-9a-fA-F]{4}", k)]
    # Advertise support inside the authenticated reply. Keep the original
    # battery readings if even the smallest reply has no room for the flag.
    data["_trip"] = 1
    if "_active" in data:
        optional.insert(0, "_active")
    optional.insert(0, "_trip")
    while True:
        raw = json.dumps(data, separators=(",", ":"), allow_nan=False).encode("utf-8")
        compressed = zlib.compress(raw)
        if len(raw) <= 2048 and len(compressed) + 28 <= MAX_VALUE:
            return compressed
        if not optional:
            raise ValueError("Telemetry exceeds BLE frame limit")
        del data[optional.pop()]


@dataclass
class _Peer:
    at: float
    challenge: bytes
    response: bytes = b""


class Exchange:
    """Single event-loop owner. A new challenge invalidates the previous result."""

    def __init__(self, key: bytes, on_fields: Callable[[dict], None],
                 snapshot: Callable[[], dict]):
        self.uuid = str(uuid.UUID(bytes=hashlib.sha256(b"ex30-ble-v1" + key).digest()[:16]))
        self._cipher = AESGCM(key)
        self._on_fields = on_fields
        self._snapshot = snapshot
        self._peers: dict[str, _Peer] = {}

    def challenge(self, device: str) -> bytes:
        self._peers.pop(device, None)
        if len(self._peers) >= MAX_PEERS:
            del self._peers[next(iter(self._peers))]
        token = secrets.token_bytes(16)
        self._peers[device] = _Peer(time.monotonic(), token)
        return token

    def _active(self, device: str) -> _Peer:
        peer = self._peers.get(device)
        if peer is None or time.monotonic() - peer.at >= TTL:
            self._peers.pop(device, None)
            raise PermissionError("Missing or expired challenge")
        return peer

    def write(self, device: str, packet: bytes) -> None:
        peer = self._active(device)
        challenge, peer.challenge = peer.challenge, b""
        if not challenge or not 28 <= len(packet) <= MAX_VALUE:
            raise PermissionError("No pending exchange")
        nonce = packet[:12]
        try:
            plain = self._cipher.decrypt(nonce, packet[12:], b"A" + challenge)
            fields = _decode_fields(plain)
        except (InvalidTag, ValueError, RecursionError) as exc:
            raise PermissionError("Rejected BLE frame") from exc
        if fields:
            self._on_fields(fields)
        payload = _compress(self._snapshot())
        reply_nonce = secrets.token_bytes(12)
        peer.response = reply_nonce + self._cipher.encrypt(
            reply_nonce, payload, b"P" + challenge + nonce,
        )

    def read(self, device: str) -> bytes:
        data = self._active(device).response
        if not data:
            raise PermissionError("No accepted request")
        return data
