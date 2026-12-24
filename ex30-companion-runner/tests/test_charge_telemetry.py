"""Replay battery messages and charging session boundaries from the AAOS bridge."""

import json
import socket

import pytest

from aaos_bridge.receiver import AaosBridgeReceiver
from shared.vehicle_data import SharedVehicleData
from .test_aaos_bridge import _wait_until, _wire, receiver


@pytest.fixture
def feed(tmp_path, request):
    shared = SharedVehicleData()
    bridge = AaosBridgeReceiver(shared, log_dir=str(tmp_path),
                                charge_time_in_minutes=getattr(request, "param", False))

    def state(**fields):
        bridge._process_line(json.dumps({"type": "state", "fields": fields}).encode())
        return shared.snapshot()

    return state


def test_split_capacity_and_energy_seeds_recalculate_using_real_energy(feed):
    snap = feed(current_pack_capacity_wh=64_100)
    assert snap.soc_aaos is None and not snap.soc_known and snap.nominal_pack_capacity_wh is None
    assert feed(soc_aaos=41_665).soc == pytest.approx(65)
    snap = feed(pack_capacity_wh=66_000)
    assert snap.soc == pytest.approx(65)
    assert snap.nominal_soc_pct == pytest.approx(63.1287879)
    assert feed(current_pack_capacity_wh=64_080).soc == pytest.approx(65.0202871)
    assert feed(battery_power_mw=0).current_pack_capacity_wh == 64_080
    assert feed(current_pack_capacity_wh=None).soc == pytest.approx(63.1287879)
    assert feed(current_pack_capacity_wh=64_100, soc_aaos=0).soc == 0
    assert feed(pack_capacity_wh=51_000).soc_known  # zero energy is an actual sample


def test_nonpositive_and_malformed_fields_clear_only_their_own_reading(feed):
    feed(pack_capacity_wh=51_000, soc_aaos=25_500, charge_port_connected=True)
    for bad in [0, -1, float("nan"), float("inf"), "63300", False, None]:
        snap = feed(current_pack_capacity_wh=bad)
        assert snap.current_pack_capacity_wh is None
        assert snap.soc == 50 and snap.nominal_pack_capacity_wh == 51_000
    for bad in [-10, 101, True, None, "80", float("inf")]:
        assert feed(charge_percent_limit_pct=bad).charge_percent_limit_pct is None
    for bad in [0, -1, 2**31, 1.2, True, "3600", None]:
        assert feed(charge_time_remaining_s=bad).charge_time_remaining_s is None
    assert feed(soc_aaos=None).soc_aaos is None
    assert not feed(current_pack_capacity_wh=64_100).soc_known


def test_withdrawn_gauge_capacity_never_reuses_a_previous_estimate(feed):
    assert feed(pack_capacity_wh=52_000, soc_aaos=39_000).soc == 75.
    for missing in (None, 0, -1, float("inf"), "51000", False):
        snap = feed(pack_capacity_wh=missing)
        assert not snap.soc_known and snap.nominal_soc_pct is None
        assert snap.pack_capacity_wh is snap.nominal_pack_capacity_wh is None
        assert snap.soc_aaos == 39_000
    snap = feed(current_pack_capacity_wh=50_000)
    assert snap.soc_known and snap.soc == 78.
    assert snap.nominal_pack_capacity_wh is None
    assert not feed(current_pack_capacity_wh=0).soc_known
    assert feed(pack_capacity_wh=52_000).soc_known


@pytest.mark.parametrize(("feed", "raw_duration"), [(False, 4200), (True, 70)],
                         indirect=["feed"], ids=["seconds", "ex30-minutes"])
def test_charge_estimate_and_target_follow_partial_frames_and_unplug(feed, raw_duration):
    snap = feed(charge_time_remaining_s=raw_duration, charge_percent_limit_pct=80.5)
    assert snap.charge_port_connected is None
    snap = feed(charge_port_connected=True)
    assert snap.charge_time_remaining_s == 4200 and snap.charge_percent_limit_pct == 80.5
    assert feed(battery_power_mw=0).charge_time_remaining_s == 4200
    assert feed(charge_percent_limit_pct=100).charge_time_remaining_s == 4200
    assert feed(charge_port_connected=False, charge_time_remaining_s=60).charge_time_remaining_s is None
    assert feed(charge_time_remaining_s=60).charge_time_remaining_s is None
    snap = feed(charge_port_connected=True)
    assert snap.charge_percent_limit_pct == 100 and snap.charge_time_remaining_s is None
    assert feed(charge_percent_limit_pct=0).charge_percent_limit_pct == 0


@pytest.mark.parametrize("feed", [True], indirect=True)
def test_ex30_minutes_clear_when_withdrawn_or_too_large_for_qt(feed):
    feed(charge_port_connected=True)
    max_minutes = (2**31 - 1) // 60
    for invalid in (0, None, max_minutes + 1):
        assert feed(charge_time_remaining_s=max_minutes).charge_time_remaining_s == max_minutes * 60
        assert feed(charge_time_remaining_s=invalid).charge_time_remaining_s is None


def test_outage_and_old_client_reconnect_cannot_revive_stale_estimates(receiver):
    shared, _, port, _ = receiver
    with socket.create_connection(("127.0.0.1", port)) as new:
        _wire(new, {"type": "state", "fields": {
            "soc_aaos": 41_665, "pack_capacity_wh": 66_000, "current_pack_capacity_wh": 64_100,
            "charge_port_connected": True, "charge_time_remaining_s": 3600, "charge_percent_limit_pct": 90,
        }})
        assert _wait_until(lambda: shared.get("soc") == 65)
        assert _wait_until(lambda: shared.get("aaos_stale"))
        assert shared.get("charge_time_remaining_s") is None and shared.get("current_pack_capacity_wh") is None
        _wire(new, {"type": "heartbeat"})
        _wire(new, {"type": "state", "fields": {"gear": "P"}})
        assert _wait_until(lambda: shared.get("gear") == "P")
        assert shared.get("nominal_pack_capacity_wh") is None
        assert shared.get("charge_percent_limit_pct") is None
        _wire(new, {"type": "state", "fields": {"soc_aaos": 41_652}})
        assert _wait_until(lambda: shared.get("soc_aaos") == 41_652)
        assert shared.get("soc") == pytest.approx(41_652 / 64_100 * 100)
        assert shared.get("charge_percent_limit_pct") == 90
        assert shared.get("charge_time_remaining_s") is None
        assert _wait_until(lambda: shared.get("aaos_stale"))
        _wire(new, {"type": "state", "fields": {"current_pack_capacity_wh": 60_000}})
        assert _wait_until(lambda: shared.get("current_pack_capacity_wh") == 60_000)
        assert shared.get("soc") == pytest.approx(41_652 / 64_100 * 100)
        assert shared.get("soc_aaos") is None
    assert _wait_until(lambda: shared.get("current_pack_capacity_wh") is None)
    with socket.create_connection(("127.0.0.1", port)) as old:
        _wire(old, {"type": "hello", "schema_version": 1, "app_version": "1.0.9"})
        _wire(old, {"type": "state", "fields": {"pack_capacity_wh": 51_000}})
        assert _wait_until(lambda: shared.get("nominal_pack_capacity_wh") == 51_000)
        assert shared.get("soc") == pytest.approx(41_652 / 64_100 * 100)
        assert shared.get("charge_percent_limit_pct") is None
        _wire(old, {"type": "state", "fields": {"soc_aaos": 25_500, "charge_port_connected": True}})
        assert _wait_until(lambda: shared.get("soc") == 50)
        assert shared.get("charge_time_remaining_s") is None
        assert _wait_until(lambda: shared.get("aaos_stale"))
        _wire(old, {"type": "heartbeat"})
        _wire(old, {"type": "state", "fields": {"soc_aaos": 25_398}})
        assert _wait_until(lambda: shared.get("soc_aaos") == 25_398)
        assert shared.get("soc") == pytest.approx(49.8)  # 1.0.9 reported 51 kWh once per connection


@pytest.mark.parametrize("missing", [{}, {"charge_port_connected": False, "charge_time_remaining_s": 1},
                                      {"charge_time_remaining_s": 0}, {"charge_time_remaining_s": -1},
                                      {"charge_time_remaining_s": 2**31 // 60 + 1}])
def test_complete_ble_snapshots_clear_previous_ex30_time(tmp_path, missing):
    shared = SharedVehicleData()
    bridge = AaosBridgeReceiver(shared, log_dir=str(tmp_path), charge_time_in_minutes=True)
    bridge.receive_ble(dict(charge_port_connected=True, charge_time_remaining_s=126))
    assert shared.get("charge_time_remaining_s") == 7560
    bridge.receive_ble({"charge_port_connected": True, **missing})
    assert shared.get("charge_time_remaining_s") is None
