"""Exercise the Qt runner's startup and charging transitions on its real view."""

import os
import time

import pytest

pytest.importorskip("PySide6")
from PySide6.QtCore import QCoreApplication, QEvent, QObject
from PySide6.QtGui import QGuiApplication
from PySide6.QtTest import QSignalSpy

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


def test_dash_soc_uses_only_the_two_aaos_energy_readings(display):
    from aaos_bridge.receiver import AaosBridgeReceiver

    view, shared, links = display
    model = view.model
    receiver = AaosBridgeReceiver(shared, pack_capacity_wh=64000)
    links.set_obd("connected")
    shared.update(aaos_stale=False, odometer=13920, hv_voltage=400, hv_current=80, hv_soc=87)
    receiver._apply_state({"fields": {"soc_aaos": 52200}})
    model._tick()
    assert not model.socAvailable

    receiver._apply_state({"fields": {"pack_capacity_wh": 63000}})
    model._tick()
    assert model.socAvailable and model.socPct == pytest.approx(52200 / 63000 * 100)
    assert model.tripKwhUsed == pytest.approx(0)
    links.set_obd("failed")
    receiver._apply_state({"fields": {"soc_aaos": 52195}})
    model._tick()
    pct = 52195 / 63000 * 100
    assert model.socPct == pytest.approx(pct)
    assert model.tripKwhUsed == pytest.approx(0.005)

    shared.update(is_charging=True, charge_power_kw=12)
    model._tick()
    curve = model.chargeHistory
    assert curve == [[pytest.approx(pct), 12]]
    receiver._apply_state({"fields": {"pack_capacity_wh": None}})
    model._last_charge_sample_t = 0
    model._tick()
    assert not model.socAvailable
    assert model.chargeHistory == curve
    receiver._apply_state({"fields": {"pack_capacity_wh": 63000, "soc_aaos": 0}})
    model._tick()
    assert model.socAvailable and model.socPct == 0
    assert model.chargeHistory == curve + [[0.0, 12]]
    shared.update(aaos_stale=True)
    links.set_obd("connected")
    model._tick()
    assert not model.socAvailable
