"""Two independent sources for the main percentage and average consumption."""

import json
import time
from types import SimpleNamespace
from unittest.mock import MagicMock

import pytest

from config.settings import PollingIntervals
from obd2 import poller as poller_module
from obd2.pids import PIDRegistry
from obd2.poller import Poller
from obd2.protocol import ELMProtocol
from shared.vehicle_data import BmsEnergy, SharedVehicleData
from ui.trip import TripTracker


@pytest.fixture
def pack(monkeypatch):
    data = SharedVehicleData()
    data.update(aaos_stale=False, power_kw=18, soc=35., consumed_kwh=5., regen_kwh=.2)
    poller = Poller(MagicMock(spec=ELMProtocol), PIDRegistry(), PollingIntervals(), data)
    now = 0.0
    monkeypatch.setattr(poller_module, "time", SimpleNamespace(monotonic=lambda: now))

    def read(pid, raw, at):
        nonlocal now
        now = at
        poller.protocol.query_raw_logged.return_value = raw, True
        poller._query_one(poller.registry.get(pid))
        return data.snapshot()

    def pair(at, amps):
        read("hv_voltage", "6248039C40", at - .1)
        return read("hv_current", f"624802{16384 + int(amps * 10):04X}", at)

    return data, read, pair


def test_real_pack_dids_and_parallel_energy(pack):
    data, read, pair = pack
    frame = read("hv_soc", "624801478A", 1.)
    assert frame.hv_soc == 36.628
    assert frame.soc == 35.
    assert frame.hv_soc_at is not None
    assert read("hv_soc", "7F2231", 1.1).hv_soc_at is None

    # 36 kW, two seconds, then a zero crossing from +36 to −36 over 4 s.
    assert pair(1., 90).bms_energy == BmsEnergy(1., 0., 0.)
    assert pair(3., 90).bms_energy.consumed_kwh == pytest.approx(.02)
    frame = pair(7., -90)
    assert frame.bms_energy.consumed_kwh == pytest.approx(.03)
    assert frame.bms_energy.recovered_kwh == pytest.approx(.01)
    assert (frame.soc, frame.power_kw, frame.consumed_kwh, frame.regen_kwh) == (35., 18., 5., .2)
    # The OBD lane only takes over instantaneous power if AAOS goes stale.
    data.update(aaos_stale=True)
    assert pair(8., -90).power_kw == pytest.approx(-36.)


def test_no_integration_across_invalid_samples_or_plug_charge(pack):
    data, read, pair = pack
    pair(1., 90)
    assert read("hv_current", "6248024384", 1.4).bms_energy is None  # no new voltage
    read("hv_voltage", "6248039C40", 2.)
    assert read("hv_current", "6248024384", 3.3).bms_energy is None  # too far apart
    pair(4., 90)
    assert read("hv_voltage", "7F2231", 4.8).bms_energy is None
    assert read("hv_current", "6248024384", 5.).bms_energy is None
    pair(6., 90)
    assert pair(20., 90).bms_energy == BmsEnergy(20., 0., 0.)
    data.update(is_charging=True)
    pair(21., -90)
    pair(22., -90)
    data.update(is_charging=False)
    assert pair(23., 90).bms_energy == BmsEnergy(23., 0., 0.)
    assert pair(25., 90).bms_energy.consumed_kwh == pytest.approx(.02)


def trip_frame(odo, soc, energy=None, source="aaos", **overrides):
    return dict(odometer=odo, soc=soc, pack_capacity_wh=64000, regen_kwh=0.,
                is_charging=False, range_m_aaos=400_000., aaos_stale=False,
                bms_energy=energy, consumption_source=source) | overrides


def test_changing_source_changes_only_presentation(tmp_path):
    trip = TripTracker(str(tmp_path / "trip.json"))
    trip.update(**trip_frame(1000, 80, BmsEnergy(10., 8., 1.)))
    frame = trip_frame(1001, 79.5, BmsEnergy(15., 8.25, 1.05))
    a = trip.update(**frame)
    assert a.aaos_efficiency == pytest.approx(32.)
    assert a.bms_efficiency == pytest.approx(20.)
    assert a.efficiency_kwh_per_100km == a.aaos_efficiency
    assert not a.uses_bms
    b = trip.update(**{**frame, "consumption_source": "bms"})
    assert b.uses_bms and not b.partial
    assert b.efficiency_kwh_per_100km == b.bms_efficiency
    assert b.kwh_used == pytest.approx(.20) and b.regen_kwh == pytest.approx(.05)
    assert b.range_to_10_km == pytest.approx((.795 - .10) * 64 / .2)
    assert trip.update(**frame) == a  # no rebasing or double-counted deltas
    c = trip.update(**trip_frame(1002, 79, BmsEnergy(20., 8.45, 1.1), "bms"))
    assert c.efficiency_kwh_per_100km == pytest.approx(17.5)
    assert c.aaos_efficiency == pytest.approx(32.)


def test_mid_trip_upgrade_uses_only_measured_distance_until_next_charge(tmp_path):
    path = tmp_path / "trip.json"
    path.write_text(json.dumps({"start_odo": 500, "start_soc": 60, "last_odo": 599}))
    trip = TripTracker(str(path))
    first = trip.update(**trip_frame(600, 40, BmsEnergy(1., .2, 0.), "bms"))
    assert first.partial and first.km == 0 and first.bms_efficiency is None
    second = trip.update(**trip_frame(601, 40, BmsEnergy(4., .35, 0.), "bms"))
    assert second.km == 1 and second.bms_efficiency == pytest.approx(15.)
    assert second.aaos_efficiency == pytest.approx(12.8 / 101 * 100)
    charged = trip.update(**trip_frame(601, 40, BmsEnergy(5., .36, 0.), "bms", is_charging=True))
    assert charged.bms_efficiency is None
    trip.update(**trip_frame(601, 80, BmsEnergy(42., .36, .2), "bms"))
    after = trip.update(**trip_frame(602, 79.5, BmsEnergy(45., .55, .21), "bms"))
    assert not after.partial and after.km == 1
    assert after.bms_efficiency == pytest.approx(18.)
    assert after.aaos_efficiency == pytest.approx(32.)


def test_power_cycle_and_missed_charge(tmp_path, monkeypatch):
    monkeypatch.setattr("ui.trip._SAVE_MIN_INTERVAL_S", 0.)
    path = str(tmp_path / "trip.json")
    trip = TripTracker(path)
    trip.update(**trip_frame(500, 60, BmsEnergy(20., 0., 0.)))
    trip.update(**trip_frame(501, 59.5, BmsEnergy(23., .25, .05)))
    restart = TripTracker(path)
    fresh = restart.update(**trip_frame(501, 59.5, BmsEnergy(3., 0., 0.), "bms"))
    assert not fresh.partial and fresh.bms_efficiency == pytest.approx(20.)
    assert fresh.regen_kwh == pytest.approx(.05)
    # The Pi was off during several km. The BMS interval cannot claim those km.
    restart = TripTracker(path)
    after_gap = restart.update(**trip_frame(507, 57, BmsEnergy(1., 0., 0.), "bms"))
    assert after_gap.partial and after_gap.km == 0 and after_gap.bms_efficiency is None
    charged = restart.update(**trip_frame(507, 95, BmsEnergy(9., 0., 3.), "bms"))
    assert not charged.partial and charged.km == 0 and charged.regen_kwh == 0.


def test_model_selects_both_preferences_independently(tmp_path, monkeypatch):
    monkeypatch.setenv("QT_QPA_PLATFORM", "offscreen")
    pytest.importorskip("PySide6")
    from PySide6.QtGui import QGuiApplication
    from ui.modern.backend import ConnectionStatus, VehicleModel

    app = QGuiApplication.instance() or QGuiApplication([])
    shared, conn = SharedVehicleData(), ConnectionStatus()
    conn.set_obd("connected")
    model = VehicleModel(shared, conn, trip_state_path=str(tmp_path / "trip.json"))
    model._timer.stop()
    now = time.monotonic()
    shared.update(aaos_stale=False, soc=36., hv_soc=36.628, odometer=14397, pack_capacity_wh=66000,
                  bms_energy=BmsEnergy(now - 3, 0., 0.))
    model._tick()
    shared.update(soc=35., hv_soc=36.306, odometer=14398,
                  bms_energy=BmsEnergy(now, .22, .02), soc_source="bms")
    model._tick()
    assert model.socUsesBms and model.socPct == 36.306
    assert not model.consumptionUsesBms and model.tripEfficiency == pytest.approx(66.)
    shared.update(soc_source="aaos", consumption_source="bms")
    model._tick()
    assert not model.socUsesBms and model.socPct == 35.
    assert model.consumptionUsesBms and model.tripEfficiency == pytest.approx(20.)
    metrics = shared.snapshot().display_metrics
    assert metrics["bms_kwh_per_100km"] == pytest.approx(20.)
    assert metrics["aaos_kwh_per_100km"] == pytest.approx(66.)
    shared.update(soc_source="bms", hv_soc_at=now - 12, bms_energy=BmsEnergy(now - 12, 22., .2))
    model._tick()
    assert model.socPct == 35. and not model.socUsesBms
    assert not model.consumptionUsesBms and model.tripEfficiency == pytest.approx(66.)
    metrics = shared.snapshot().display_metrics
    assert metrics["soc_source"] == metrics["consumption_source"] == "bms"
    assert metrics["soc_active"] == metrics["consumption_active"] == "aaos"
    shared.update(aaos_stale=True)
    model._tick()
    assert not model.socAvailable and model.tripEfficiency == -1.
    model.deleteLater()
    app.processEvents()


def test_missing_odo_at_boot_does_not_mask_a_charge(tmp_path):
    path = str(tmp_path / "trip.json")
    TripTracker(path).update(**trip_frame(14397, 35., BmsEnergy(1., .2, 0.)))
    tracker = TripTracker(path)
    tracker.update(**trip_frame(0, 80., odometer_available=False))
    measured = tracker.update(**trip_frame(14397, 80., BmsEnergy(2., .5, 0.), "bms"))
    assert measured.km == 0 and not measured.partial
    assert tracker.baseline[:2] == (14397, 80.)
    tracker.update(**trip_frame(14398, 79., BmsEnergy(5., .7, 0.), "bms"))
    tracker.flush()
    saved = TripTracker(path)
    trip = saved.update(**trip_frame(14398, 79., BmsEnergy(6., 0., 0.), "bms"))
    assert trip.efficiency_kwh_per_100km == pytest.approx(20.)
    assert not trip.partial


def test_signed_energy_does_not_inflate_downhill_range(tmp_path):
    tracker = TripTracker(str(tmp_path / "trip.json"))
    tracker.update(**trip_frame(2, 50., BmsEnergy(10., 1., 0.), "bms"))
    trip = tracker.update(**trip_frame(3, 50., BmsEnergy(14., 1., .1), "bms"))
    assert trip.kwh_used == 0 and trip.regen_kwh == pytest.approx(.1)
    assert trip.efficiency_kwh_per_100km == 0 and trip.range_to_10_km is None
    trip = tracker.update(**trip_frame(4, 49., BmsEnergy(17., 1.4, .1), "bms"))
    assert trip.kwh_used == pytest.approx(.3)
    assert trip.efficiency_kwh_per_100km == pytest.approx(15.)


def test_stale_cabin_readings_never_mutate_either_trip_baseline(tmp_path):
    states = []
    for source in ("aaos", "bms"):
        path = tmp_path / f"{source}.json"
        tracker = TripTracker(str(path))
        tracker.update(**trip_frame(200, 50, BmsEnergy(1, 0., 0.), source))
        # A stale cabin snapshot must not signal plug-in or a missed charge.
        stale = tracker.update(**trip_frame(201, 90, BmsEnergy(4, .2, 0.), source,
                                            is_charging=True, aaos_stale=True))
        assert stale.aaos_efficiency is None
        assert stale.bms_efficiency == pytest.approx(20.)
        assert tracker.baseline == (200, 50., 0.)
        tracker.flush()
        saved = json.loads(path.read_text())
        assert (saved["last_odo"], saved["last_soc"]) == (200, 50.)
        assert not saved["was_charging"]
        # The valid measured BMS energy, independent of the choice, survives.
        assert saved["bms"]["consumed"] == pytest.approx(.2)
        states.append(saved)
    assert states[0] == states[1]
