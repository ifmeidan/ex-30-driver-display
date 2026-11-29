import base64
import json

import pytest

pytest.importorskip("PySide6")
from PySide6.QtCore import QBuffer, QIODevice, QSize
from PySide6.QtGui import QColor, QImage

from aaos_bridge.navigation_display import NavigationDisplay
from ui.modern.navigation import NavigationArtwork, dashboard_guidance


def display(**fields):
    return NavigationDisplay.from_wire(fields, json.dumps({"notification": fields}))


def artwork(source, color):
    image = QImage(3, 2, QImage.Format.Format_RGBA8888)
    image.fill(QColor("transparent"))
    image.setPixelColor(1, 0, color)
    image.setPixelColor(1, 1, QColor(color.red(), color.green(), color.blue(), 128))
    buffer = QBuffer()
    buffer.open(QIODevice.OpenModeFlag.WriteOnly)
    assert image.save(buffer, "PNG")
    return {"source": source, "width": 3, "height": 2,
            "png": base64.b64encode(buffer.data().data()).decode("ascii")}


def test_maps_pixels_survive_at_night_and_white_mask_keeps_its_alpha_in_daylight():
    provider = NavigationArtwork()
    badge = artwork("small", QColor("red"))
    arrow = artwork("maneuver", QColor("white"))
    cue = dashboard_guidance(display(title="500 ft", text="Rhode Island Ave NW",
                                     subText="3 min · 0.4 mi · 5:19 PM ETA",
                                     images=[badge, arrow]), provider)
    assert cue["title"] == "500 ft" and cue["street"] == "Rhode Island Ave NW"
    assert cue["summary"] == "3 min · 0.4 mi · 5:19 PM ETA"
    generation = cue["artwork"]
    size = QSize()
    day = provider.requestImage(f"{generation}/day", size, QSize())
    night = provider.requestImage(f"{generation}/night", size, QSize())
    assert size == QSize(3, 2)
    assert day.pixelColor(1, 0).name() == "#22566a"
    assert night.pixelColor(1, 0).name() == "#ffffff"
    for image in (day, night):
        assert image.pixelColor(0, 0).alpha() == 0
        assert image.pixelColor(1, 1).alpha() == 128
    # ETA-only updates reuse the same image in Qt.
    assert dashboard_guidance(display(text="New ETA", images=[arrow]), provider)["artwork"] == generation


def test_passive_or_removed_notification_clears_all_previous_art_and_trip_text():
    provider = NavigationArtwork()
    image = artwork("large", QColor("#d55925"))
    first = dashboard_guidance(display(text="11 St NW & Q St NW", subText="1 min · 400 ft · 5:12 PM ETA",
                                       images=[image]), provider)
    assert first["title"] == "" and first["street"] == "11 St NW & Q St NW"
    assert provider.requestImage(f"{first['artwork']}/day", QSize(), QSize()).pixelColor(1, 0).name() == "#d55925"
    assert dashboard_guidance(display(title="US-101 S"), provider) == {
        "title": "", "street": "", "summary": "", "details": [], "artwork": 0}
    assert provider.requestImage(f"{first['artwork']}/night", QSize(), QSize()).isNull()
    assert dashboard_guidance(None, provider) == {"title": "", "street": "", "summary": "", "details": [], "artwork": 0}


def test_skip_badges_action_labels_and_repeated_summary_when_using_text_fallbacks():
    provider = NavigationArtwork()
    badge = {**artwork("action", QColor("#827bdd")), "resource": "maps:drawable/settings"}
    scaled_badge = {**artwork("large", QColor("gray")), "resource": badge["resource"]}
    system = {**artwork("picture", QColor("blue")), "resource": "android:drawable/ic_settings"}
    cue = dashboard_guidance(display(carTitle="300 ft", renderedTexts=["Exit navigation", "4:06 PM ETA", "<Main & 1st>"],
                                     summaryText="4:06 PM ETA", actionLabels=["Exit navigation"],
                                     images=[badge, {**badge, "source": "large"}, scaled_badge, system]), provider)
    assert cue == {"title": "300 ft", "street": "<Main & 1st>", "summary": "4:06 PM ETA", "details": [], "artwork": 0}


def test_expanded_notification_details_are_shown_once_and_clear_on_replacement():
    provider = NavigationArtwork()
    road = "Örnek Bulvarı D-100 Kuzey Yanyol yönüne doğru"
    summary = "13 dk. · 3,9 km · TVS: 22:03"
    follow_on, arrival = "Ardından sağa dönün", "Varışta pil: %85"
    fields = dict(text=road, subText=summary, summaryText=summary, infoText=arrival,
                  actionLabels=["Çıkış"], bigText=f"{road}\n{follow_on}",
                  textLines=[road, follow_on, "Çıkış", summary, arrival])
    cue = dashboard_guidance(display(**fields), provider)
    assert cue == {"title": "", "street": road, "summary": summary,
                   "details": [follow_on, arrival], "artwork": 0}
    cue = dashboard_guidance(display(text=road, subText=summary, bigText=None, textLines=None,
                                     renderedTexts=["Ses ayarları"], descriptions=["%85"],
                                     extras={"battery": 85}), provider)
    assert cue["title"] == "" and cue["details"] == []


def test_expanded_only_body_and_picture_accessibility_text():
    provider = NavigationArtwork()
    cue = dashboard_guidance(display(bigText="道路 A\n次は左折", pictureDescription="到着時の充電率 85%"),
                             provider)
    assert cue["street"] == "道路 A" and cue["details"] == ["次は左折", "到着時の充電率 85%"]


def test_multiline_compact_fields_are_not_repeated_as_expanded_lines():
    cue = dashboard_guidance(display(text="Road A\nTurn left", subText="2 km\n12:05 ETA",
                                     bigText="Road A\nTurn left\n2 km\n12:05 ETA\nThen continue"),
                             NavigationArtwork())
    assert cue["street"] == "Road A Turn left"
    assert cue["summary"] == "2 km 12:05 ETA"
    assert cue["details"] == ["Then continue"]


@pytest.mark.parametrize("caption", ["Driving with Google Maps", "US-101 S", "Bilinmeyen yol"])
def test_post_route_status_remains_blank_across_renewal_and_new_route(caption):
    provider = NavigationArtwork()
    badge = artwork("small", QColor("white"))
    action = artwork("action", QColor("blue"))
    passive = display(title=caption, bigTitle=caption, bigText=caption, textLines=[caption],
                      ticker="Maps", renderedTexts=["Google Maps", caption, "Settings"],
                      actionLabels=["Settings"], images=[badge, action, {**badge, "source": "large"}])
    active = display(title="300 m", text="Cadde")
    for item in (passive, active, passive, passive, None, active):
        cue = dashboard_guidance(item, provider)
        if item is active:
            assert cue["title"] == "300 m" and cue["street"] == "Cadde"
        else:
            assert cue == {"title": "", "street": "", "summary": "", "details": [], "artwork": 0}


def test_single_body_instruction_survives_while_repeated_titles_are_blank():
    provider = NavigationArtwork()
    for field in ["text", "carText", "bigText"]:
        cue = dashboard_guidance(display(**{field: "Sola dönün"}), provider)
        assert cue["street"] == "Sola dönün"
    cue = dashboard_guidance(display(title="Current road\nCurrent road",
                                     renderedTexts=["Google Maps", "Current road"]), provider)
    assert not any(cue.values())
