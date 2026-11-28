"""In-memory display fields and artwork for the current Google Maps notification."""

import base64

from PySide6.QtGui import QColor, QImage, QPainter
from PySide6.QtQuick import QQuickImageProvider


def _first_text(candidates, exclude=()):
    for value in candidates:
        if isinstance(value, str):
            line = " ".join(value.splitlines()).strip()
            if line and line not in exclude:
                return line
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
    title = _first_text(fields.get(k) for k in ("title", "carTitle", "bigTitle"))
    summary = _first_text((fields.get(k) for k in ("subText", "summaryText", "infoText")), (title,))
    street = _first_text([
        fields.get("text"), fields.get("carText"), fields.get("bigText"),
        *(fields.get("textLines") or ()), *(fields.get("renderedTexts") or ()), fields.get("ticker")
    ], (title, summary, *(fields.get("actionLabels") or ())))
    revision = artwork.replace(_guidance_png(fields.get("images") or ()))
    return {"title": title, "street": street, "summary": summary, "artwork": revision}
