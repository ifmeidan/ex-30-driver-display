"""Native-size battery screen tests with parked, simulated data only."""

import os
import time
from unittest.mock import Mock

import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PySide6.QtQuick")
from PySide6.QtCore import QCoreApplication, QEvent, QObject, Qt
from PySide6.QtGui import QGuiApplication
from PySide6.QtTest import QTest

from config.display import DisplayConfig
from shared.vehicle_data import SharedVehicleData
from ui.modern.app import ModernDisplayApp
from ui.modern.backend import ConnectionStatus


@pytest.fixture
def screen(request, tmp_path):
    app = QGuiApplication.instance() or QGuiApplication([])
    data, link, lab = SharedVehicleData(), ConnectionStatus(), Mock()
    link.set_obd("connected")
    lab.snapshot.return_value = dict(
        avg_c=31.45, max_c=32.3, sensor=17, soh=98.9, aux_v=12.6, amps=-47.1,
        volts=414.9, kw=-19.54, bms_soc=85.62, coolant_c=22, cell_hi=4.112,
        cell_lo=4.103, hi_id=48, lo_id=67, delta_mv=9,
    )
    data.update(gear="P", speed=0, ignition_state="ON", aaos_stale=False,
                aaos_last_msg_ts=time.time(), soc_aaos=53120, soc=83.0,
                battery_power_mw=19_502_000, charge_power_kw=19.502)
    view = ModernDisplayApp(DisplayConfig(fullscreen=False), data, link,
                            rotated=False, skip_boot=True,
                            battery_lab=lab, battery_screen=request.param,
                            trip_state_path=str(tmp_path / "trip.json"))
    view.resize(1920, 480)
    view.show()
    view.model._timer.stop()
    view.model._tick()
    QTest.qWait(100)
    yield view, data, lab, link
    view.close()
    view.deleteLater()
    QCoreApplication.sendPostedEvents(None, QEvent.Type.DeferredDelete)
    app.processEvents()


def panel(view):
    # Loader detaches before deleting the visual item on the next event.
    QCoreApplication.sendPostedEvents(None, QEvent.Type.DeferredDelete)
    return view.rootObject().findChild(QObject, "parkedBatteryScreen")


@pytest.mark.parametrize("screen", ["live", "test"], indirect=True)
def test_parked_modes_toggle_and_auto_dismiss(screen):
    view, data, lab, link = screen
    assert panel(view) is not None
    test = view.model.batteryMode == "test"
    assert panel(view).findChild(QObject, "batteryHighlight").property("text") == ("9" if test else "83.0")
    assert ("volts" in view.model.batteryReadings) == test
    assert panel(view).findChild(QObject, "battery_aaos_kw").property("text") == "-19.50"
    QTest.keyClick(view, Qt.Key.Key_B)
    assert panel(view) is None
    QTest.mouseClick(view, Qt.MouseButton.LeftButton)
    assert panel(view) is not None
    lab.snapshot.return_value = {}
    view.model._tick()
    assert panel(view).findChild(QObject, "battery_volts" if test else "battery_amps").property("text") == "—"
    for invalid in ({"gear": "D"}, {"speed": 1}, {"gear_known": False}, {"speed_known": False},
                    {"aaos_stale": True}, {"aaos_last_msg_ts": time.time() - 9}, {"battery_temp": 61}):
        data.update(gear="P", speed=0, aaos_stale=False, aaos_last_msg_ts=time.time(), battery_temp=25)
        view.model._tick()
        assert panel(view) is not None
        data.update(**invalid)
        view.model._tick()
        assert panel(view) is None
    data.update(battery_temp=25)
    link.set_obd("standby")
    view.model._tick()
    assert panel(view) is None


@pytest.mark.parametrize("screen", [None], indirect=True)
def test_default_dashboard_never_asks_for_lab_data(screen):
    view, _, lab, _ = screen
    assert panel(view) is None
    assert not view.model.batteryMode
    lab.snapshot.assert_not_called()
