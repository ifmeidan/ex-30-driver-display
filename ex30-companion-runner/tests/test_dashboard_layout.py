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
from ui.modern.backend import ConnectionStatus, TEMPERATURE_MAX_AGE_S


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


@pytest.mark.parametrize("charging,hot", [(False, False), (True, False), (False, True)])
def test_legacy_bms_preference_cannot_change_main_percentage(dashboard, charging, hot):
    view, root, data, _ = dashboard
    data.update(aaos_stale=False, gear="P", soc=83.6, hv_soc=80.2, soc_source="bms",
                is_charging=charging, charge_port_connected=charging, battery_temp=70 if hot else 22)
    view.model._tick()
    QTest.qWait(450)
    shown = [x.property("text") for x in visual_children(root) if x.isVisible()]
    assert "BATTERY" in shown and "84" in shown
    assert not any(value in shown for value in ("BATTERY · BMS", "80.2", "83.6", "66 kWh", "69 kWh"))
    data.update(soc_known=False, hv_soc=80.1)
    view.model._tick()
    assert not view.model.socAvailable
    assert data.snapshot().display_metrics["soc_active"] == "none"


@pytest.mark.parametrize("bms", [False, True])
def test_footer_keeps_gear_clear_and_aligns_readings_between_screens(dashboard, bms):
    view, root, data, _ = dashboard
    data.update(aaos_stale=False, gear="D", odometer=999999, range_m_aaos=987000,
                speed=72, soc=75, battery_temp=35)
    view.model._tick()
    view.model._set("rangeTo10Km", 812.)
    view.model._set("tripKm", 999999.)
    view.model._set("tripEfficiency", 999.9)
    view.model._set("consumptionUsesBms", bms)
    QTest.qWait(320)

    def metric(name):
        return root.findChild(QObject, name)

    def number(item):
        return next(child for child in item.childItems()
                    if child.property("text") == item.property("reading"))

    empty, reserve, avg, dist, odo = [metric(n) for n in (
        "rangeEmpty", "rangeReserve", "averageConsumption", "distanceSinceCharge", "odometerReading")]
    assert ("BMS" in avg.property("unit")) == bms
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
    data.update(battery_temp_at=time.monotonic() - TEMPERATURE_MAX_AGE_S - 1)
    view.model._tick()
    assert not dash.property("heatElevated") and not view.model.batteryTempAvailable


def test_unknown_gear_does_not_switch_park_to_navigation(dashboard):
    view, root, data, _ = dashboard
    panel = root.findChild(QObject, "navigationPanel")
    parked = root.findChild(QObject, "parkedTripPanel")
    gears = next(c for c in visual_children(root) if c.property("activeIdx") is not None)
    data.update(aaos_stale=False, gear="P")
    view.model._tick()
    assert not panel.isVisible() and parked.isVisible()
    assert gears.property("activeIdx") == 0
    data.update(gear_known=False)
    view.model._tick()
    assert view.model.gear == "P" and not panel.isVisible() and not parked.isVisible()
    assert gears.property("activeIdx") == -1
    data.update(gear="UNKNOWN")
    view.model._tick()
    assert not panel.isVisible() and not parked.isVisible()
    for gear in ("D", "N", "R"):
        data.update(gear=gear)
        view.model._tick()
        assert panel.isVisible() and not parked.isVisible()
    data.update(aaos_stale=True)
    view.model._tick()
    assert not panel.isVisible() and not parked.isVisible()
    assert gears.property("activeIdx") == -1


def test_repeated_ble_wifi_handoffs_keep_park_panel_speed_and_range(dashboard, tmp_path):
    import json
    import socket
    from aaos_bridge.receiver import AaosBridgeReceiver

    view, root, data, _ = dashboard
    bridge = AaosBridgeReceiver(data, log_dir=str(tmp_path))
    panel = root.findChild(QObject, "navigationPanel")
    parked = root.findChild(QObject, "parkedTripPanel")
    sample = {"gear": "P", "speed_display_aaos": 0, "range_m_aaos": 118000}

    def check():
        view.model._tick()
        assert view.model.gearAvailable and view.model.gear == "P"
        assert view.model.speedAvailable and view.model.speed == 0
        assert view.model.rangeKm == 118
        assert parked.isVisible() and not panel.isVisible()

    for _ in range(3):
        bridge.receive_ble(sample)
        check()
        with socket.socket() as tcp:
            bridge._activate_connection(tcp, "local")
            bridge._process_line(b'{"type":"hello","schema_version":1}', conn=tcp)
            check()
            bridge._process_line(json.dumps({"type": "state", "full": True,
                                             "fields": sample}).encode(), conn=tcp)
            check()
            bridge._process_line(b'{"type":"goodbye"}', conn=tcp)
            check()
    bridge.receive_ble(dict(sample, gear="D"))
    view.model._tick()
    assert not parked.isVisible() and panel.isVisible()


def test_parked_trip_survives_navigation_and_telemetry_switches(dashboard, tmp_path):
    import json
    import socket
    from aaos_bridge.receiver import AaosBridgeReceiver
    from PySide6.QtTest import QSignalSpy

    view, root, data, _ = dashboard
    bridge = AaosBridgeReceiver(data, log_dir=str(tmp_path), nav_enabled=True)
    parked = root.findChild(QObject, "parkedTripPanel")
    sample = dict(gear="P", speed_display_aaos=0, speed_aaos=0, soc_aaos=33_000,
                  pack_capacity_wh=66_000, charge_port_connected=False)
    data.update(odometer=14397, hv_soc=51.)
    bridge.receive_ble(dict(sample, trip=[1, 0, 4, 1, 0, 0], display_prefs=2))
    view.model._tick()
    data.update(hv_soc=50.7)
    bridge.receive_ble(dict(sample, trip=[1, 0, 4, 2, 660321, 0], display_prefs=2))
    view.model._tick()
    changes = QSignalSpy(parked.visibleChanged)

    def check(channel):
        view.model._tick()
        assert data.snapshot().aaos_source == channel
        assert data.snapshot().display_metrics["panel_gear"] == "P"
        assert parked.isVisible() and changes.count() == 0
        assert view.model.tripKm == pytest.approx(.660321)
        assert view.model.tripKwhUsed == pytest.approx(.198)
        assert view.model.consumptionUsesBms and view.model.tripEfficiency == -1.

    for seq in range(3, 23, 2):
        with socket.socket() as nav, socket.socket() as tcp:
            bridge._activate_connection(nav, "local")
            bridge._process_line(b'{"type":"hello","nav_only":true}', conn=nav)
            check("ble")
            bridge._activate_connection(tcp, "local")
            bridge._process_line(b'{"type":"hello","display_prefs":2}', conn=tcp)
            check("ble")
            bridge._process_line(json.dumps(dict(type="state", fields=sample, full=True,
                                                 trip=[1, 0, 4, seq, 660321, 0])).encode(), conn=tcp)
            check("tcp")
            bridge.receive_ble(dict(sample, trip=[1, 0, 4, seq+1, 660321, 0], display_prefs=2))
            bridge._process_line(b'{"type":"goodbye"}', conn=tcp)
            check("ble")
    data.update(aaos_stale=True)
    view.model._tick()
    assert not parked.isVisible() and not view.model.speedAvailable
    assert data.snapshot().display_metrics["panel_gear"] is None
    assert changes.count() == 1


@pytest.mark.parametrize("next_frame", ["P", "D", "timeout"])
def test_only_parked_summary_is_held_when_standby_ble_is_one_sample_behind(
        dashboard, tmp_path, monkeypatch, next_frame):
    import json
    import socket
    from types import SimpleNamespace
    from aaos_bridge.receiver import AaosBridgeReceiver
    from PySide6.QtTest import QSignalSpy
    from ui.modern import backend

    view, root, data, _ = dashboard
    model = view.model
    parked = root.findChild(QObject, "parkedTripPanel")
    bridge = AaosBridgeReceiver(data, log_dir=str(tmp_path))
    fields = dict(gear="P", speed_display_aaos=0, speed_aaos=0, soc_aaos=33000,
                  pack_capacity_wh=66000, charge_port_connected=False)
    data.update(odometer=14397)
    bridge.receive_ble(dict(fields, trip=[1, 0, 4, 1, 0, 0]))
    model._tick()
    fields["soc_aaos"] = 32750
    bridge.receive_ble(dict(fields, trip=[1, 0, 4, 9, 660321, 0]))
    with socket.socket() as tcp:
        bridge._activate_connection(tcp, "local")
        bridge._process_line(json.dumps(dict(type="state", fields=fields, full=True,
                                             trip=[1, 0, 4, 10, 660321, 0])).encode(), conn=tcp)
        model._tick()
        assert model.tripKm == pytest.approx(.660321) and model.tripKwhUsed == .25
        assert parked.isVisible() and model.gearAvailable and model.speedAvailable
        changes = QSignalSpy(parked.visibleChanged)
        bridge._process_line(b'{"type":"goodbye"}', conn=tcp)
        model._tick()
        deadline = data.snapshot().parked_transition_until
        assert 0 < deadline - time.monotonic() <= 1.25
        assert parked.isVisible() and changes.count() == 0
        assert model.tripKm == pytest.approx(.660321) and model.tripKwhUsed == .25
        assert not model.gearAvailable and not model.speedAvailable
        assert not model.aaosConnected and data.snapshot().display_metrics["trip_panel_hold"]
        if next_frame == "timeout":
            monkeypatch.setattr(backend, "time", SimpleNamespace(monotonic=lambda: deadline))
        else:
            bridge.receive_ble(dict(fields, gear=next_frame, trip=[1, 0, 4, 11, 660321, 0]))
        model._tick()
        assert not data.snapshot().display_metrics["trip_panel_hold"]
        if next_frame == "P":
            assert changes.count() == 0 and parked.isVisible() and model.gearAvailable
            assert model.tripKm == pytest.approx(.660321) and model.tripKwhUsed == .25
        else:
            assert changes.count() == 1 and not parked.isVisible()


def test_partial_period_never_replaces_charge_distance_or_energy(dashboard):
    view, root, data, _ = dashboard
    parked = root.findChild(QObject, "parkedTripPanel")
    data.update(gear="P", odometer=500, aaos_stale=False, soc=60., pack_capacity_wh=64_000,
                nominal_pack_capacity_wh=66_000, consumption_source="bms")
    view.model._tick()
    data.update(odometer=600, soc=40., hv_soc=41.)
    view.model._tick()
    data.update(odometer=601, hv_soc=40.75)
    view.model._tick()
    assert parked.isVisible() and view.model.tripKm == 101.
    assert view.model.consumptionFallback and not view.model.consumptionUsesBms
    assert view.model.tripKwhUsed == pytest.approx(12.8)
    assert view.model.tripEfficiency == pytest.approx(12.8 / 101 * 100)
    assert any(row.property("text") == "SINCE LAST CHARGE · AAOS" for row in visual_children(parked))
    metrics = data.snapshot().display_metrics
    assert metrics["consumption_active"] == "aaos" and metrics["bms_partial"]
    assert metrics["bms_km"] == 1 and metrics["bms_kwh_per_100km"] == pytest.approx(16.5)
    data.update(soc_known=False)
    view.model._tick()
    assert view.model.tripKm == 101.
    assert view.model.tripKwhUsed == view.model.tripEfficiency == -1.
    assert not view.model.consumptionFallback
    assert data.snapshot().display_metrics["consumption_active"] == "none"


def test_drive_clears_passive_maps_labels_and_park_keeps_trip_totals(dashboard):
    import json
    from aaos_bridge.navigation_display import NavigationDisplay

    view, root, data, _ = dashboard
    panel = root.findChild(QObject, "navigationPanel")
    parked = root.findChild(QObject, "parkedTripPanel")
    instruction = {"title": "300 m", "text": "Cadde"}
    passive = {"title": "Driving with Google Maps"}
    for gear, note, expected_road in [
        ("D", instruction, "Cadde"), ("P", instruction, ""), ("P", passive, ""),
        ("D", passive, ""), ("D", None, ""), ("D", instruction, "Cadde"),
    ]:
        data.update(aaos_stale=False, gear=gear)
        data.replace_navigation_display(
            NavigationDisplay.from_wire(note, json.dumps({"notification": note})) if note else None)
        view.model._tick()
        road = panel.findChild(QObject, "guidanceStreet")
        assert parked.isVisible() == (gear == "P")
        assert road.isVisible() == bool(expected_road)
        if expected_road:
            assert road.property("text") == expected_road
        else:
            assert all(not panel.findChild(QObject, name).isVisible() for name in
                       ("mapsArtwork", "guidanceHeadline", "guidanceDetails", "guidanceSummary"))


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
        # Qt may report truncation on a hidden, zero-height empty Text.
        if headline.isVisible():
            assert headline.property("text") == title
            assert not headline.property("truncated")
        else:
            assert headline.property("text") == ""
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
