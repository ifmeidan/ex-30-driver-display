"""Exercise the Qt runner's startup and charging transitions on its real view."""

import os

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
    view, shared, links = display
    links.set_obd("connected")
    model = view.model
    shared.update(aaos_stale=False, is_charging=True)
    model._tick()
    assert not model.socAvailable and not model.chargePowerAvailable
    assert not model.chargeHistory
    shared.update(soc=0.0, charge_power_kw=0.0)
    model._tick()
    assert model.socAvailable and model.chargePowerAvailable
    assert not model.chargeHistory
    shared.update(hv_soc=0.0)
    model._tick()
    assert model.chargeHistory == [[0.0, 0.0]]
    shared.update(soc=68., hv_soc=68.4, charge_power_kw=84.0)
    model._last_charge_sample_t = 0
    model._tick()
    history = model.chargeHistory
    assert history[-1] == [68.4, 84.0]
    shared.update(aaos_stale=True, hv_soc=68.45)
    model._last_charge_sample_t = 0
    model._tick()
    assert model.isCharging and not model.aaosConnected
    assert not model.chargePowerAvailable
    assert model.chargeHistory == history
    shared.update(aaos_stale=False, hv_soc=68.5, charge_power_kw=82.0)
    model._tick()
    assert model.chargeHistory == [*history, [68.5, 82.0]]
    # The readout is signed. A plugged-in pack discharging into accessories
    # contributes zero incoming power to the charging curve.
    shared.update(charge_power_kw=-3, hv_soc=68.5)
    model._last_charge_sample_t = 0
    model._tick()
    assert model.chargePowerKw == -3 and model.chargeHistory[-1] == [68.5, 0.0]
    shared.update(is_charging=False)
    model._tick()
    assert not model.isCharging and not model.chargeHistory


def test_charge_curve_uses_distinct_fresh_bms_readings_independent_of_gauge(display):
    view, shared, links = display
    model = view.model
    links.set_obd("connected")
    shared.update(aaos_stale=False, is_charging=True, charge_port_connected=True,
                  charge_power_kw=19.60872, soc=30.6, hv_soc=31.762)
    model._tick()
    assert model.socPct == 30.6 and model.chargeHistory == [[31.762, 19.60872]]
    model._last_charge_sample_t = 0
    shared.update(soc_source="bms", charge_power_kw=19.2)
    model._tick()
    assert model.socPct == 31.762 and len(model.chargeHistory) == 1
    shared.update(hv_soc=31.764, soc_source="aaos")
    model._tick()
    assert model.socPct == 30.6 and model.chargeHistory[-1] == [31.764, 19.2]
    # Respect the sample interval even if the OBD adapter reports sooner.
    shared.update(hv_soc=31.766)
    model._tick()
    assert len(model.chargeHistory) == 2
    model._last_charge_sample_t = 0
    shared.update(hv_soc_at=0)
    model._tick()
    links.set_obd("failed")
    shared.update(hv_soc=31.768)
    model._tick()
    assert len(model.chargeHistory) == 2
    assert shared.snapshot().display_metrics["charge_curve_bms_pct"] == 31.764
    links.set_obd("connected")
    shared.update(soc_known=False, hv_soc=31.77)
    model._tick()
    assert not model.socAvailable and model.chargeHistory[-1] == [31.77, 19.2]
    shared.update(is_charging=False)
    model._tick()
    shared.update(is_charging=True)
    model._tick()
    assert not model.chargeHistory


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


def test_first_speed_after_loss_never_animates_from_previous_value(display):
    view, shared, _ = display
    root = view.rootObject()
    root.setProperty("phase", "dash")
    speed = root.findChild(QObject, "speedNumeral")
    for before, after in [(90, 0), (70, 70), (0, 35)]:
        shared.update(aaos_stale=False, speed=before, gear="D")
        view.model._tick()
        shared.update(aaos_stale=True, speed_known=False)
        view.model._tick()
        assert speed.property("text") == "–"
        shared.update(aaos_stale=False, speed=after)
        view.model._tick()
        assert speed.property("text") == str(after)
