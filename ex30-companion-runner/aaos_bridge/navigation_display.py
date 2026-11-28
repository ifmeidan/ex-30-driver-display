"""The portable, in-memory presentation of one Maps navigation notification."""

from __future__ import annotations

import base64
import binascii
import json
import math
import re
import struct
from dataclasses import dataclass


_TEXT_FIELDS = {
    "title", "text", "bigTitle", "bigText", "subText", "summaryText", "ticker",
    "carTitle", "carText", "pictureDescription", "infoText", "settingsText",
}
_LIST_FIELDS = {"textLines", "renderedTexts", "descriptions", "actionLabels"}
_IMAGE_SOURCES = {"maneuver", "large", "carLarge", "picture", "bigLarge", "small", "carSmall", "view", "action"}
_MAX_TEXT_UNITS = 1024  # Android String.length uses UTF-16 code units.
_MAX_IMAGES = 12
_MAX_EXTRAS_BYTES = 16 * 1024
_JSON_WHITESPACE = re.compile(r"[ \t\r\n]*")
_PNG_HEADER = b"\x89PNG\r\n\x1a\n\0\0\0\rIHDR"
_PNG_END = b"\0\0\0\0IEND\xaeB\x60\x82"


def _text(value, max_units=_MAX_TEXT_UNITS) -> bool:
    if not isinstance(value, str):
        return False
    try:
        return len(value.encode("utf-16-le")) <= 2 * max_units
    except UnicodeEncodeError:
        return False


def _extra_scalar(value) -> bool:
    if isinstance(value, bool):
        return True
    if isinstance(value, int):
        return -(2**63) <= value < 2**63
    if isinstance(value, float):
        return math.isfinite(value)
    return _text(value)


def _member_span(document: str, object_start: int, member: str) -> tuple[int, int] | None:
    """Find the value's character offsets in an already parsed JSON object."""
    decoder = json.JSONDecoder()
    pos = _JSON_WHITESPACE.match(document, object_start + 1).end()
    found = None
    while document[pos] != "}":
        name, end = decoder.raw_decode(document, pos)
        colon = _JSON_WHITESPACE.match(document, end).end()
        start = _JSON_WHITESPACE.match(document, colon + 1).end()
        _, end = decoder.raw_decode(document, start)
        if name == member:
            found = (start, end)
        pos = _JSON_WHITESPACE.match(document, end).end()
        if document[pos] == ",":
            pos = _JSON_WHITESPACE.match(document, pos + 1).end()
    return found


def _extras_fit_on_wire(document: str) -> bool:
    # Android may encode a number more compactly than Python. Enforce the
    # sender's 16 KiB limit on its actual bytes, including JSON escaping.
    if len(document.encode("utf-8")) <= _MAX_EXTRAS_BYTES:
        return True
    root = _JSON_WHITESPACE.match(document).end()
    notification = _member_span(document, root, "notification")
    if notification is None:
        return False
    extras = _member_span(document, notification[0], "extras")
    return extras is not None and len(document[extras[0]:extras[1]].encode("utf-8")) <= _MAX_EXTRAS_BYTES


def _extras(obj, depth=0) -> bool:
    if not isinstance(obj, dict) or len(obj) > 32:
        return False
    for key, value in obj.items():
        if not _text(key, 128):
            return False
        if isinstance(value, dict):
            if depth >= 2 or not _extras(value, depth + 1):
                return False
        elif isinstance(value, list):
            if len(value) > 16 or not all(_extra_scalar(item) for item in value):
                return False
        elif not _extra_scalar(value):
            return False
    return True


def _image(image) -> bool:
    if not isinstance(image, dict) or image.keys() - {"source", "resource", "width", "height", "png"}:
        return False
    source = image.get("source")
    if not isinstance(source, str) or source not in _IMAGE_SOURCES:
        return False
    if image.get("resource") is not None and not _text(image["resource"], 256):
        return False
    width, height = image.get("width"), image.get("height")
    if any(type(n) is not int or not 1 <= n <= 128 for n in (width, height)):
        return False
    if not isinstance(image.get("png"), str):
        return False
    try:
        png = base64.b64decode(image["png"], validate=True)
    except (binascii.Error, ValueError):
        return False
    if not (png.startswith(_PNG_HEADER) and png.endswith(_PNG_END)
            and png[16:24] == struct.pack(">II", width, height)):
        return False
    offset, has_data = 8, False
    while offset + 12 <= len(png):
        size = int.from_bytes(png[offset:offset + 4], "big")
        end = offset + 12 + size
        if end > len(png):
            return False
        chunk = png[offset + 4:end - 4]
        if binascii.crc32(chunk) != int.from_bytes(png[end - 4:end], "big"):
            return False
        if chunk[:4] == b"IEND":
            return has_data and end == len(png)
        if chunk[:4] == b"IDAT" and size:
            has_data = True
        offset = end
    return False


@dataclass(frozen=True, repr=False)
class NavigationDisplay:
    """One private snapshot. Call as_dict() to access its display text and PNGs."""

    _json: bytes

    @classmethod
    def from_wire(cls, payload, document: str) -> NavigationDisplay | None:
        if not isinstance(payload, dict):
            return None
        for key, value in payload.items():
            if key in _TEXT_FIELDS:
                valid = value is None or _text(value)
            elif key in _LIST_FIELDS:
                valid = value is None or (isinstance(value, list) and len(value) <= 16
                                           and all(_text(item) for item in value))
            elif key == "images":
                valid = value is None or (isinstance(value, list) and len(value) <= _MAX_IMAGES
                                           and all(_image(item) for item in value))
            elif key == "extras":
                valid = _extras(value) and _extras_fit_on_wire(document)
            elif key == "whenMillis":
                valid = type(value) is int and 0 < value < 2**63
            elif key == "number":
                valid = type(value) is int and 0 < value < 2**31
            elif key == "color":
                valid = type(value) is int and -(2**31) <= value < 2**31
            elif key == "truncated":
                valid = isinstance(value, bool)
            else:
                return None
            if not valid:
                return None
        return cls(json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8"))

    def as_dict(self) -> dict:
        """Return a detached dictionary. Image data is the original base64 PNG."""
        return json.loads(self._json)
