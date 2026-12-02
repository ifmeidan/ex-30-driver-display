"""Exercise the Qt runner's startup and charging transitions on its real view."""

import json
import os

import pytest

pytest.importorskip("PySide6")
from PySide6.QtCore import QCoreApplication, QEvent, QObject
from PySide6.QtGui import QGuiApplication
from PySide6.QtTest import QSignalSpy

from aaos_bridge.receiver import AaosBridgeReceiver
from config.display import DisplayConfig
from shared.vehicle_data import SharedVehicleData
from ui.modern.app import ModernDisplayApp
from ui.modern.backend import ConnectionStatus


@pytest.fixture(scope="module")
def app():
    os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
    os.environ.setdefault("QT_QUICK_BACKEND", "software")
    return QGuiApplication.instance() or QGuiApplication([])


@pytest.fixture
def display(app, tmp_path):
    shared = SharedVehicleData()
    links = ConnectionStatus()
    view = ModernDisplayApp(DisplayConfig(fullscreen=False), shared, links, rotated=False,
                            trip_state_path=str(tmp_path / "trip.json"))
    view.resize(960, 240)
    view.show()
    yield view, shared, links
    view.close()
    view.deleteLater()
    QCoreApplication.sendPostedEvents(None, QEvent.Type.DeferredDelete)


def test_startup_waits_for_both_links(display):
    view, shared, links = display
    root = view.rootObject()
    phases = QSignalSpy(root.phaseChanged)
    links.set_obd("connected")
    assert root.property("phase") == "boot"
    assert phases.wait(3000)
    assert root.property("phase") == "loading"

    # Stay here even after the minimum, as long as only OBD is available.
    assert not phases.wait(1600)
    shared.update(aaos_stale=False)
    assert phases.wait(1000)
    assert root.property("phase") == "dash"


def test_loading_minimum_then_timeout(display):
    view, shared, links = display
    root = view.rootObject()
    phases = QSignalSpy(root.phaseChanged)

    links.set_obd("connected")
    shared.update(aaos_stale=False)
    view.model._tick()
    root.setProperty("phase", "loading")
    assert not phases.wait(900)
    assert phases.wait(1500)
    assert root.property("phase") == "dash"

    # Shorten the actual QML deadline so the suite needn't idle for 30s.
    deadline, = [obj for obj in root.findChildren(QObject)
                 if obj.property("interval") == 30_000]
    deadline.setProperty("interval", 200)
    links.set_obd("failed")
    shared.update(aaos_stale=True)
    view.model._tick()
    root.setProperty("phase", "loading")
    assert phases.wait(1000)
    assert root.property("phase") == "dash"


def test_charging_pauses_sampling_during_cabin_outage(display):
    view, shared, _ = display
    model = view.model
    shared.update(aaos_stale=False, is_charging=True)
    model._tick()
    assert not model.socAvailable and not model.chargePowerAvailable
    assert not model.chargeHistory
    shared.update(soc=0.0, charge_power_kw=0.0)
    model._tick()
    assert model.socAvailable and model.chargePowerAvailable
    assert model.chargeHistory == [[0.0, 0.0]]
    shared.update(soc=68.4, charge_power_kw=84.0)
    model._last_charge_sample_t = 0
    model._tick()
    history = model.chargeHistory
    assert history[-1] == [68.4, 84.0]
    shared.update(aaos_stale=True)
    model._last_charge_sample_t = 0
    model._tick()
    assert model.isCharging and not model.aaosConnected
    assert not model.chargePowerAvailable
    assert model.chargeHistory == history
    shared.update(aaos_stale=False, soc=68.5, charge_power_kw=82.0)
    model._tick()
    assert model.chargeHistory == [*history, [68.5, 82.0]]
    # The readout is signed. A plugged-in pack discharging into accessories
    # contributes zero incoming power to the charging curve.
    shared.update(charge_power_kw=-3)
    model._last_charge_sample_t = 0
    model._tick()
    assert model.chargePowerKw == -3 and model.chargeHistory[-1] == [68.5, 0.0]
    shared.update(is_charging=False)
    model._tick()
    assert not model.isCharging


def test_ex30_charge_minutes_reach_the_dashboard_and_remain_raw_in_logs(display, tmp_path):
    view, shared, _ = display
    view.rootObject().setProperty("phase", "dash")
    label = view.rootObject().findChild(QObject, "chargeRemaining")
    visibility = QSignalSpy(label.visibleChanged)
    bridge = AaosBridgeReceiver(shared, log_dir=str(tmp_path), charge_time_in_minutes=True)
    bridge._process_line(b'{"type":"state","fields":{"charge_port_connected":true,"charge_time_remaining_s":153}}')
    view.model._tick()

    if not label.isVisible():
        assert visibility.wait(1500)
    assert label.isVisible() and label.property("text") == "2 h 33 min remaining"
    assert shared.get("charge_time_remaining_s") == 9180
    log, = tmp_path.glob("aaos_bridge_*.jsonl")
    assert json.loads(log.read_text())["fields"]["charge_time_remaining_s"] == 153


def test_charge_details_render_independently_and_hide_offline(display):
    view, shared, _ = display
    root = view.rootObject()
    root.setProperty("phase", "dash")
    target = root.findChild(QObject, "chargeTarget")
    time_left = root.findChild(QObject, "chargeRemaining")
    shared.update(aaos_stale=False, charge_port_connected=True, is_charging=True,
                  charge_percent_limit_pct=80.5, charge_time_remaining_s=3601)
    view.model._tick()
    assert target.property("text") == "Target 80.5%"
    assert time_left.property("text") == "1 h 1 min remaining"
    for seconds, text in [(1, "1 min remaining"), (3599, "1 h remaining"), (7320, "2 h 2 min remaining")]:
        shared.update(charge_time_remaining_s=seconds)
        view.model._tick()
        assert time_left.property("text") == text
    shared.update(charge_percent_limit_pct=None)
    view.model._tick()
    assert view.model.chargeTargetPct < 0 and view.model.chargeTimeRemainingS == 7320
    shared.update(charge_percent_limit_pct=100, charge_time_remaining_s=None)
    view.model._tick()
    assert target.property("text") == "Target 100%" and view.model.chargeTimeRemainingS == 0
    shared.update(aaos_stale=True)
    view.model._tick()
    assert view.model.chargeTargetPct < 0 and view.model.chargeTimeRemainingS == 0
