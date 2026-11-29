"""Geometry and data-availability regressions for the native 1920 × 480 canvas."""

import os
import time

import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PySide6.QtQuick")
from PySide6.QtCore import QCoreApplication, QEvent, QObject, QPointF
from PySide6.QtGui import QGuiApplication
from PySide6.QtTest import QTest

from config.display import DisplayConfig
from shared.vehicle_data import SharedVehicleData
from ui.modern.app import ModernDisplayApp
from ui.modern.backend import ConnectionStatus, SLOW_OBD_MAX_AGE_S


@pytest.fixture
def dashboard(tmp_path):
    app = QGuiApplication.instance() or QGuiApplication([])
    data, link = SharedVehicleData(), ConnectionStatus()
    link.set_obd("connected")
    view = ModernDisplayApp(DisplayConfig(fullscreen=False), data, link,
                            rotated=False, skip_boot=True,
                            trip_state_path=str(tmp_path / "trip.json"))
    view.resize(1920, 480)
    view.show()
    view.model._timer.stop()
    root = view.rootObject()
    yield view, root, data, link
    view.close()
    view.deleteLater()
    QCoreApplication.sendPostedEvents(None, QEvent.Type.DeferredDelete)
    app.processEvents()


def visual_children(item):
    for child in item.childItems():
        yield child
        yield from visual_children(child)


def left(item):
    return item.mapToScene(QPointF(0, 0)).x()


def test_footer_keeps_gear_clear_and_aligns_readings_between_screens(dashboard):
    view, root, data, _ = dashboard
    data.update(aaos_stale=False, gear="D", odometer=999999, range_m_aaos=987000,
                speed=72, soc=75, battery_temp=35)
    view.model._tick()
    view.model._set("rangeTo10Km", 812.)
    view.model._set("tripKm", 12345.)
    view.model._set("tripEfficiency", 123.4)
    QTest.qWait(320)

    def metric(name):
        return root.findChild(QObject, name)

    def number(item):
        return next(child for child in item.childItems()
                    if child.property("text") == item.property("reading"))

    empty, reserve, avg, dist, odo = [metric(n) for n in (
        "rangeEmpty", "rangeReserve", "averageConsumption", "distanceSinceCharge", "odometerReading")]
    assert left(empty) == 72 and left(reserve) == 288
    assert left(odo) + odo.width() == 1848
    assert left(reserve) > left(empty) + empty.width()
    assert left(dist) - left(avg) - avg.width() == pytest.approx(42)
    assert left(odo) - left(dist) - dist.width() > 38
    assert all(number(m).mapToScene(QPointF(0, number(m).baselineOffset())).y() == 444
               for m in (empty, reserve, avg, dist, odo))
    gears = {child.property("text"): child for child in visual_children(root)
             if child.property("text") in ("P", "R", "N", "D")}
    for i, gear in enumerate("PRND"):
        glyph = gears[gear]
        assert (left(glyph), glyph.mapToScene(QPointF(0, 0)).y()) == (849 + 64*i, 396)
        assert glyph.width() == 30 and glyph.property("font").pixelSize() == 29
    assert left(avg) >= left(gears["D"]) + gears["D"].width() + 30
    data.update(is_charging=True)
    view.model._tick()
    QTest.qWait(400)
    temp = metric("chargeTemperature")
    assert temp.isVisible() and not avg.isVisible()
    assert left(temp) + temp.width() / 2 == pytest.approx(960, abs=0.5)
    assert number(temp).mapToScene(QPointF(0, number(temp).baselineOffset())).y() == 444
    assert left(empty) == 72 and left(odo) + odo.width() == 1848


def test_temperature_levels_and_unknown_or_zero_readings(dashboard):
    view, root, data, link = dashboard
    dash = next(child for child in visual_children(root)
                if child.metaObject().indexOfProperty("heatElevated") >= 0
                and child.metaObject().indexOfProperty("awake") >= 0)
    data.update(aaos_stale=False)
    view.model._tick()
    assert not any((view.model.speedAvailable, view.model.socAvailable,
                    view.model.chargePowerAvailable, view.model.odometerAvailable,
                    view.model.ambientTempAvailable, view.model.batteryTempAvailable))
    assert view.model.rangeKm == -1
    data.update(speed=0, soc=0, charge_power_kw=0, range_m_aaos=0,
                ambient_temp=0, odometer=0)
    for temp, elevated, critical in ((0, False, False), (50, False, False),
                                     (50.1, True, False), (60, True, False),
                                     (60.1, True, True)):
        data.update(battery_temp=temp)
        view.model._tick()
        assert dash.property("heatElevated") == elevated
        assert dash.property("heatCritical") == critical
    assert all((view.model.speedAvailable, view.model.socAvailable,
                view.model.chargePowerAvailable, view.model.odometerAvailable,
                view.model.ambientTempAvailable, view.model.batteryTempAvailable))
    assert view.model.rangeKm == 0
    link.set_obd("failed")
    data.update(aaos_stale=True)
    view.model._tick()
    assert not view.model.batteryTempAvailable and not dash.property("heatCritical")
    assert not view.model.speedAvailable and not view.model.chargePowerAvailable
    link.set_obd("connected")
    data.update(battery_temp_at=time.monotonic() - SLOW_OBD_MAX_AGE_S - 1)
    view.model._tick()
    assert not dash.property("heatElevated") and not view.model.batteryTempAvailable


def test_only_a_confirmed_park_reading_replaces_the_navigation_panel(dashboard):
    view, root, data, _ = dashboard
    panel = root.findChild(QObject, "navigationPanel")
    data.update(aaos_stale=False, gear="P")
    view.model._tick()
    assert not panel.isVisible()
    data.update(gear_known=False)
    view.model._tick()
    assert view.model.gear == "P" and panel.isVisible()
    data.update(gear="P")
    view.model._tick()
    assert not panel.isVisible()


def test_reserve_uses_vehicle_range_and_display_soc(dashboard):
    view, root, data, link = dashboard
    link.set_obd("connected")
    data.update(aaos_stale=False, odometer=13920, soc=88.581875, soc_display=87,
                pack_capacity_wh=64000, range_m_aaos=309000)
    view.model._tick()
    data.update(odometer=13923, soc=82.9896875)
    view.model._tick()
    assert view.model.rangeKm == 309
    assert view.model.socPct == 87
    assert view.model.tripEfficiency == pytest.approx(119.3)
    assert view.model.rangeTo10Km == pytest.approx(309 * 77 / 87)
    assert root.findChild(QObject, "rangeReserve").property("reading") == "273"

    for missing_range in (None, -1, float("nan"), float("inf")):
        data.update(range_m_aaos=missing_range)
        view.model._tick()
        assert view.model.rangeKm == -1
        assert view.model.rangeTo10Km == pytest.approx((82.9896875 - 10) * 64 / 119.3)

    data.update(aaos_stale=True)
    view.model._tick()
    assert view.model.rangeTo10Km == -1


def test_reserve_distinguishes_zero_and_unavailable(dashboard):
    view, _, data, _ = dashboard
    data.update(aaos_stale=False, range_m_aaos=309000)
    view.model._tick()
    assert view.model.rangeTo10Km == -1
    for soc in (0, 5, 10):
        data.update(soc=soc)
        view.model._tick()
        assert view.model.rangeTo10Km == 0
    data.update(range_m_aaos=0, soc=50)
    view.model._tick()
    assert view.model.rangeKm == 0 and view.model.rangeTo10Km == 0


def test_navigation_wraps_the_full_instruction_with_optional_details(dashboard):
    from PySide6.QtGui import QColor
    from .test_modern_navigation import artwork, display

    view, root, data, _ = dashboard
    data.update(aaos_stale=False, gear="D")
    road = "Örnek Bulvarı D-100 Kuzey Yanyol yönüne doğru"
    summary = "13 dk. · 3,9 km · TVS: 22:03"
    arrow = artwork("maneuver", QColor("white"))
    panel = root.findChild(QObject, "navigationPanel")
    street = panel.findChild(QObject, "guidanceStreet")
    cases = [("", road, []), ("300 m", road, []), (road, "", []),
             ("", road, ["Ardından sağa dönün", "Varışta pil: %85"])]
    for title, text, lines in cases:
        data.replace_navigation_display(display(title=title, text=text, subText=summary,
                                                images=[arrow], textLines=lines))
        view.model._tick()
        QTest.qWait(30)
        assert panel.isVisible() and street.isVisible() and street.property("text") == road
        headline = panel.findChild(QObject, "guidanceHeadline")
        assert headline.isVisible() == bool(title and text)
        assert not headline.property("truncated")
        assert panel.findChild(QObject, "mapsArtwork").isVisible()
        assert panel.findChild(QObject, "guidanceSummary").isVisible()
        assert panel.findChild(QObject, "guidanceDetails").isVisible() == bool(lines)
        assert street.property("lineCount") >= 2
        assert panel.findChild(QObject, "guidanceDetails").property("text") == "\n".join(lines)
        bottom = 0
        for name in ("mapsArtwork", "guidanceStreet", "guidanceDetails", "guidanceSummary"):
            item = panel.findChild(QObject, name)
            if not item.isVisible():
                continue
            if name != "mapsArtwork":
                assert not item.property("truncated"), name
                assert item.property("contentHeight") <= item.height() + 1, name
            origin = item.mapToItem(panel, QPointF(0, 0))
            assert origin.x() >= 0 and origin.x() + item.width() <= panel.width() + 1
            assert origin.y() >= bottom - 1
            bottom = origin.y() + item.height()
        assert bottom <= panel.height() + 1
