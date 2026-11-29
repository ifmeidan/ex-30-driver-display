"""In-memory display fields and artwork for the current Google Maps notification."""

import base64

from PySide6.QtGui import QColor, QImage, QPainter
from PySide6.QtQuick import QQuickImageProvider


def _take_text(candidates, seen):
    """Select the first unused caption and remember each of its printed lines."""
    for value in candidates:
        if not isinstance(value, str):
            continue
        lines = [line.strip() for line in value.splitlines() if line.strip()]
        text = " ".join(lines)
        if text and text not in seen and any(line not in seen for line in lines):
            seen.update(lines)
            seen.add(text)
            return text
    return ""


def _guidance_png(images):
    # A notification's small application badge and action buttons have different
    # meanings from its guidance art. Some RemoteViews repeat the same image.
    badges = [item for item in images if item["source"] in ("small", "carSmall", "action")]
    badge_pixels = {item["png"] for item in badges}
    badge_resources = {item["resource"] for item in badges if item.get("resource")}
    for source in ("maneuver", "large", "carLarge", "bigLarge", "picture"):
        for item in images:
            resource = item.get("resource") or ""
            if (item["source"] == source and item["png"] not in badge_pixels
                    and resource not in badge_resources and not resource.startswith("android:")):
                return item["png"]
    return ""


def _day_artwork(image):
    """Give a transparent white silhouette a dark ink. Preserve color images."""
    pixels = image.convertToFormat(QImage.Format.Format_RGBA8888)
    rgba = pixels.constBits()
    if not rgba:
        return image
    alpha = rgba[3::4]
    coverage = sum(alpha)
    white = sum(a for r, g, b, a in zip(rgba[::4], rgba[1::4], rgba[2::4], alpha)
                if min(r, g, b) > 215)
    if not coverage or white < coverage * 0.96 or all(a == 255 for a in alpha):
        return image
    tinted = image.convertToFormat(QImage.Format.Format_ARGB32_Premultiplied)
    painter = QPainter(tinted)
    painter.setCompositionMode(QPainter.CompositionMode.CompositionMode_SourceIn)
    painter.fillRect(tinted.rect(), QColor("#22566a"))
    painter.end()
    return tinted


class NavigationArtwork(QQuickImageProvider):
    """Only generic revision IDs enter QML URLs or its image error messages."""

    def __init__(self):
        super().__init__(QQuickImageProvider.ImageType.Image)
        self._encoded = ""
        self._day = QImage()
        self._night = QImage()
        self._revision = 0

    def replace(self, encoded):
        if self._encoded != encoded:
            self._encoded = encoded
            self._revision += 1
            self._night = QImage.fromData(base64.b64decode(encoded), "PNG") if encoded else QImage()
            self._day = _day_artwork(self._night) if not self._night.isNull() else QImage()
        return self._revision if not self._night.isNull() else 0

    def requestImage(self, id, size, requestedSize):
        rev, _, theme = id.partition("/")
        if rev != str(self._revision):
            return QImage()
        image = self._day if theme == "day" else self._night
        size.setWidth(image.width())
        size.setHeight(image.height())
        return image


def dashboard_guidance(display, artwork):
    """Project portable notification fields, with no maneuver or locale classification."""
    fields = display.as_dict() if display is not None else {}
    seen = set(fields.get("actionLabels") or ())
    title = _take_text((fields.get(k) for k in ("title", "carTitle", "bigTitle")), seen)
    summary = _take_text((fields.get(k) for k in ("subText", "summaryText", "infoText")), seen)
    # Expanded Android notification bodies can contain several distinct lines.
    # RemoteViews text is also captured, but its untyped labels can include
    # controls. Only use those as the existing last-resort primary text.
    expanded = [line for value in (fields.get("bigText") or "", *(fields.get("textLines") or ()))
                for line in value.splitlines()]
    street = _take_text((fields.get("text"), fields.get("carText"), *expanded), seen)
    details = []
    for value in (*expanded, fields.get("summaryText"), fields.get("infoText"),
                  fields.get("pictureDescription")):
        line = _take_text((value,), seen)
        if line:
            details.append(line)
        if len(details) == 2:
            break
    revision = artwork.replace(_guidance_png(fields.get("images") or ()))
    # Maps can keep posting an ongoing "navigation" notification after exit:
    # one caption (app status or current road), its small badge and controls.
    # Do not let controls, a ticker, or repeated copies confirm a route.
    has_route_text = street or (summary and title) or (details and (title or summary))
    if not revision and not has_route_text:
        return {"title": "", "street": "", "summary": "", "details": [], "artwork": 0}
    if not street:
        street = _take_text((*(fields.get("renderedTexts") or ()), fields.get("ticker")), seen)
    return {"title": title, "street": street, "summary": summary, "details": details, "artwork": revision}
