"""Regression tests for the parked Wi-Fi loss on 24 December and for socket races."""

import json
import socket

import pytest

import aaos_bridge.receiver as module
from aaos_bridge.receiver import AaosBridgeReceiver
from shared.vehicle_data import SharedVehicleData
from ui.trip_distance import TripDistance


class Clock:
    """Keep OS socket and test timeouts independent of simulated vehicle time."""

    now = 100.0

    def monotonic(self):
        return self.now

    def time(self):
        return 1_700_000_000 + self.now


@pytest.fixture
def links(monkeypatch, tmp_path):
    clock = Clock()
    monkeypatch.setattr(module, "time", clock)
    data = SharedVehicleData()
    bridge = AaosBridgeReceiver(data, log_dir=str(tmp_path), nav_enabled=True)
    with socket.socket() as tcp:
        bridge._activate_connection(tcp, "local")
        yield clock, data, bridge
        bridge.stop()


def tcp(bridge, seq, *, epoch=7, full=False, **fields):
    msg = dict(type="state", fields=fields, full=full)
    if seq is not None:
        msg["trip"] = [1, 0, epoch, seq, seq * 100, 0]
    bridge._process_line(json.dumps(msg).encode(), conn=bridge._active)


def ble(bridge, seq, *, epoch=7, **fields):
    if seq is not None:
        fields["trip"] = [1, 0, epoch, seq, seq * 100, 0]
    bridge.receive_ble(fields)


def test_live_ble_covers_half_open_wifi_and_preserves_order(links, caplog):
    clock, data, bridge = links
    caplog.set_level("INFO", logger="aaos_bridge")
    trip = TripDistance()

    def check(source, seq, speed):
        s = data.snapshot()
        assert not s.aaos_stale and s.aaos_source == source and s.distance_seq == seq
        assert s.speed_known and s.speed == speed
        trip.update(0, (s.distance_epoch, s.distance_seq, s.distance_mm, s.distance_gaps))

    tcp(bridge, 12383, gear="D", speed_display_aaos=10, charge_current_limit_a=32,
        battery_power_mw=-1046278)
    check("tcp", 12383, 36)
    bridge._process_line(b'{"type":"nav","src":"aaos","active":true,"notification":{"text":"Turn"}}')
    clock.now += .2
    ble(bridge, 12385, gear="D", speed_display_aaos=11, battery_power_mw=-1162500)
    check("tcp", 12383, 36)  # a normal, brief gap retains faster TCP
    clock.now += .35
    at = data.get("aaos_last_msg_ts")
    bridge._process_line(b'{"type":"heartbeat"}')
    assert data.get("aaos_last_msg_ts") == at
    bridge._check_freshness(clock.now)
    check("ble", 12385, 40)
    assert data.get("power_kw") == 1.1625
    assert data.get("aaos_last_msg_ts") == pytest.approx(clock.time() - .35, abs=1.e-5, rel=0)
    assert "AAOS vehicle TCP -> BLE last_tcp_ms_ago=550 ble_sample_ms_ago=350" in caplog.text

    clock.now += .2
    before = data.snapshot()
    # Delayed packets and counter-only/settings changes cannot seize ownership.
    tcp(bridge, 12384, speed_display_aaos=92)
    tcp(bridge, 12385, charge_current_limit_a=None)
    tcp(bridge, 12385, battery_power_mw=0)
    tcp(bridge, 12390)
    ble(bridge, 12383, speed_display_aaos=20)
    assert data.snapshot() == before
    tcp(bridge, 12391, speed_display_aaos=12)
    check("tcp", 12391, 43)
    assert data.get("charge_current_limit_a") is None
    assert data.get("gear") == "D" and not data.get("charge_power_known")
    assert "AAOS vehicle BLE -> TCP" in caplog.text
    assert data.navigation_display().as_dict() == {"text": "Turn"}
    assert trip.km == pytest.approx(.0008) and not trip.gaps


@pytest.mark.parametrize("release", ["goodbye", "replaced", "nav_only", "eof"])
def test_connection_release_uses_fresh_standby_in_same_publish(links, release, monkeypatch):
    clock, data, bridge = links
    if release == "eof":
        server, peer = socket.socketpair()
        bridge._activate_connection(server, "local")
        peer.close()
    tcp(bridge, 100, gear="D", speed_display_aaos=18)
    clock.now += .1
    ble(bridge, 101, gear="P", speed_display_aaos=0)
    assert data.get("aaos_source") == "tcp"
    publications = []
    real = data.update

    def record(**kw):
        real(**kw)
        publications.append(data.snapshot())

    monkeypatch.setattr(data, "update", record)
    with socket.socket() as replacement:
        if release == "replaced":
            bridge._activate_connection(replacement, "new")
        elif release == "eof":
            bridge._handle(bridge._active, "local")
        else:
            msg = {"type": "goodbye"} if release == "goodbye" else {"type": "hello", "nav_only": True}
            bridge._process_line(json.dumps(msg).encode())
        s, = publications
        assert s.aaos_source == "ble" and not s.aaos_stale
        assert s.gear == "P" and s.speed_known and s.speed == 0 and s.distance_seq == 101
        if release == "nav_only":
            tcp(bridge, 200, gear="R")
            assert data.snapshot() == s


def test_cached_snapshot_uses_original_expiration_and_cannot_revive_speed(links):
    clock, data, bridge = links
    tcp(bridge, 1, gear="D", speed_display_aaos=15)
    clock.now += .1
    ble(bridge, 2, gear="D", speed_display_aaos=16)
    clock.now += .3
    bridge._process_line(b'{"type":"goodbye"}')
    assert data.get("aaos_source") == "ble"
    clock.now += 2.75
    bridge._check_freshness(clock.now)
    assert data.get("aaos_stale") and not data.get("speed_known")
    bridge._process_line(b'{"type":"hello"}')
    bridge._process_line(b'{"type":"heartbeat"}')
    tcp(bridge, 1, gear="R", speed_display_aaos=20)
    assert data.get("aaos_stale") and not data.get("speed_known")
    tcp(bridge, 3, gear="P")
    assert data.get("gear") == "P" and not data.get("speed_known")


def test_cached_previous_epoch_and_old_ble_packets_cannot_roll_back(links):
    clock, data, bridge = links
    tcp(bridge, 5, gear="N")
    clock.now += .1
    ble(bridge, 6, gear="R")
    tcp(bridge, 1, epoch=8, gear="D", full=True, speed_display_aaos=23)
    clock.now += .7
    ble(bridge, 9, gear="P", speed_display_aaos=0)
    bridge._check_freshness(clock.now)
    assert data.get("distance_epoch") == 8 and data.get("aaos_source") == "tcp"
    bridge._process_line(b'{"type":"goodbye"}')
    assert data.get("aaos_stale") and not data.get("speed_known")
    ble(bridge, 2, epoch=8, gear="P", speed_display_aaos=0)
    tcp(bridge, 11, gear="R", full=True)
    assert data.get("distance_epoch") == 8 and data.get("aaos_source") == "ble"


def test_no_flapping_on_interleaved_healthy_streams(links, caplog):
    clock, data, bridge = links
    caplog.set_level("INFO", logger="aaos_bridge")
    for i in range(100):
        tcp(bridge, i, speed_display_aaos=i / 10)
        clock.now += .1
        if i % 10 == 0:
            ble(bridge, i + 1, speed_display_aaos=.1)
        bridge._check_freshness(clock.now)
        assert data.get("aaos_source") == "tcp" and data.get("distance_seq") == i
    assert "AAOS vehicle" not in caplog.text


def test_stalled_tcp_counter_does_not_hold_a_new_ble_sample(links):
    clock, data, bridge = links
    tcp(bridge, 1, gear="P", speed_display_aaos=0)
    clock.now += .8
    tcp(bridge, 1, battery_power_mw=0)
    ble(bridge, 8, gear="D", speed_display_aaos=2)
    assert data.get("aaos_source") == "ble" and data.get("distance_seq") == 8


def test_control_frames_and_stuck_counters_cannot_keep_old_speed_live(links):
    clock, data, bridge = links
    for kind in ("hello", "heartbeat"):
        bridge._process_line(json.dumps(dict(type=kind)).encode())
        assert data.get("aaos_stale") and data.get("aaos_source") == "none"
        assert data.get("aaos_last_msg_ts") == 0
    tcp(bridge, 1, speed_display_aaos=8, gear="D")
    at = data.get("aaos_last_msg_ts")
    for _ in range(4):
        clock.now += 1
        bridge._process_line(b'{"type":"heartbeat"}')
        bridge._check_freshness(clock.now)
    assert data.get("aaos_last_msg_ts") == at and not data.get("speed_known")
    tcp(bridge, 1, speed_display_aaos=8)
    assert not data.get("speed_known")
    tcp(bridge, 41, speed_display_aaos=10)
    assert data.get("speed_known") and data.get("speed") == 36
    clock.now += 16
    bridge._check_freshness(clock.now)
    assert data.get("aaos_stale") and not data.get("speed_known")
    bridge._process_line(b'{"type":"heartbeat"}')
    assert data.get("aaos_stale")
    tcp(bridge, 201, battery_power_mw=-700000)
    assert not data.get("speed_known") and data.get("charge_power_known")


def test_partial_frame_can_only_resume_the_own_tcp_session(links):
    clock, data, bridge = links
    tcp(bridge, 1, gear="P", speed_display_aaos=0, soc_aaos=10_000, charge_time_remaining_s=180,
        charge_port_connected=True, battery_power_mw=1_000_000)
    clock.now += 1
    ble(bridge, 11, gear="D", speed_display_aaos=20, soc_aaos=20_000, range_m_aaos=10_000)
    assert data.get("aaos_source") == "ble"
    with socket.socket() as new:
        bridge._activate_connection(new, "second")
        bridge._process_line(b'{"type":"hello","display_prefs":3}')
        assert data.get("aaos_source") == "ble"
        tcp(bridge, 13, speed_aaos=21)
        s = data.snapshot()
        assert s.aaos_source == "tcp" and s.speed_aaos == 21 and s.distance_seq == 13
        assert not s.gear_known and not s.speed_known and not s.range_known and not s.charge_power_known
        assert s.soc_aaos is None and s.charge_port_connected is None and s.charge_time_remaining_s is None


def test_expired_standby_and_invalid_counters_are_not_published(links):
    clock, data, bridge = links
    tcp(bridge, 10, gear="D", speed_display_aaos=10)
    clock.now += .1
    ble(bridge, 11, gear="N")
    clock.now += 4
    for cursor in [(11, 500, 0), (10, 1200, 0), (9, 1000, 0)]:
        bridge.receive_ble(dict(gear="P", trip=[1, 0, 7, *cursor]))
    assert data.get("aaos_source") == "tcp"
    bridge._process_line(b'{"type":"goodbye"}')
    assert data.get("aaos_stale") and not data.get("speed_known")


@pytest.mark.parametrize("wrong", [{"gear": "R"}, {"speed_display_aaos": 1},
                                   {"speed_aaos": 1}, {"gear": "UNKNOWN"}])
def test_only_two_stationary_park_observations_can_hold_the_panel(links, wrong):
    clock, data, bridge = links
    stationary = dict(speed_display_aaos=0, speed_aaos=0, gear="P")
    ble(bridge, 10, **(stationary | wrong))
    clock.now += .2
    bridge._process_line(json.dumps(dict(type="state", fields=stationary,
                                         trip=[1, 0, 7, 12, 1000, 0])).encode())
    bridge._process_line(b'{"type":"goodbye"}')
    assert data.get("parked_transition_until") == 0 and not data.get("speed_known")


def test_lagging_standby_can_hold_only_a_fresh_parked_summary(links):
    clock, data, bridge = links
    stationary = dict(speed_display_aaos=0, speed_aaos=0, gear="P")
    ble(bridge, 10, **stationary)
    clock.now += 2.5
    bridge._process_line(json.dumps(dict(type="state", fields=stationary,
                                         trip=[1, 0, 7, 20, 1000, 0])).encode())
    bridge._process_line(b'{"type":"goodbye"}')
    s = data.snapshot()
    assert s.parked_transition_until == pytest.approx(clock.now + .5)
    assert s.aaos_stale and s.aaos_source == "none"
    assert not s.speed_known and not s.gear_known
    ble(bridge, 21, gear="D", speed_aaos=1, speed_display_aaos=1)
    assert data.get("parked_transition_until") == 0 and data.get("gear") == "D"


@pytest.mark.parametrize("withdrawal", [
    {"charge_port_connected": False}, {"charge_time_remaining_s": None},
    {"charge_time_remaining_s": 0},
])
def test_standby_cannot_revive_a_withdrawn_charge_estimate(links, withdrawal):
    clock, data, bridge = links
    charging = dict(charge_port_connected=True, charge_time_remaining_s=126, gear="P")
    tcp(bridge, 7, **charging)
    clock.now += .1
    ble(bridge, 7, **charging)
    clock.now += .1
    tcp(bridge, 7, **withdrawal)
    assert data.get("charge_time_remaining_s") is None
    bridge._process_line(b'{"type":"goodbye"}')
    assert data.get("charge_time_remaining_s") is None


def test_ordered_but_lagging_tcp_changes_are_staged_until_caught_up(links):
    clock, data, bridge = links
    tcp(bridge, 100, gear="P", speed_display_aaos=0, speed_aaos=0,
        charge_port_connected=True, charge_time_remaining_s=126)
    clock.now += 1.
    ble(bridge, 110, gear="D", speed_display_aaos=2, speed_aaos=2, charge_port_connected=False)
    before = data.snapshot()
    tcp(bridge, 105, gear="D", speed_display_aaos=2, speed_aaos=2, charge_port_connected=False)
    tcp(bridge, 104, gear="R", charge_port_connected=True)  # out of order on the socket too
    assert data.snapshot() == before
    tcp(bridge, 111, speed_aaos=2)
    s = data.snapshot()
    assert s.aaos_source == "tcp" and s.distance_seq == 111
    assert s.gear == "D" and s.gear_known and not s.is_charging
    assert s.charge_port_connected is False and s.charge_time_remaining_s is None


def test_new_socket_can_seed_behind_ble_without_publishing_old_frames(links):
    clock, data, bridge = links
    ble(bridge, 110, gear="D", range_m_aaos=50000, speed_display_aaos=5)
    before = data.snapshot()
    tcp(bridge, 100, full=True, gear="P", range_m_aaos=49000, speed_display_aaos=0)
    tcp(bridge, 101, gear="D")
    assert data.snapshot() == before
    tcp(bridge, 111, speed_display_aaos=7)
    s = data.snapshot()
    assert s.aaos_source == "tcp" and s.gear == "D" and s.speed == 25
    assert s.range_m_aaos == 49000 and s.distance_seq == 111


def test_live_ble_charge_can_take_over_even_when_motion_counter_is_stuck(links):
    clock, data, bridge = links
    tcp(bridge, 100, gear="P", speed_aaos=0, speed_display_aaos=0, charge_port_connected=True)
    for i in range(1, 18):
        clock.now += 1
        ble(bridge, 100, gear="P", speed_aaos=0, speed_display_aaos=0,
            charge_port_connected=True, battery_power_mw=19000000 + i)
        bridge._check_freshness(clock.now)
        s = data.snapshot()
        assert s.aaos_source == "ble" and not s.aaos_stale and s.distance_seq == 100
        assert s.battery_power_mw == 19000000 + i
        assert s.speed_known == (i < 3)


def test_counter_only_change_cannot_bypass_order_guard(links):
    clock, data, bridge = links
    tcp(bridge, 10, gear="P", speed_aaos=0, speed_display_aaos=0)
    before = data.snapshot()
    clock.now += .1
    tcp(bridge, 20)
    s = data.snapshot()
    assert s.distance_seq == 10 and s.aaos_last_msg_ts == before.aaos_last_msg_ts
    clock.now += .7
    ble(bridge, 16, gear="D", speed_aaos=1, speed_display_aaos=1)
    assert data.get("distance_seq") == 16 and data.get("aaos_source") == "ble"


@pytest.mark.parametrize("invalid", [2**31, 101, -101, False, 1.e308])
def test_out_of_range_speed_is_not_displayed(links, invalid):
    clock, data, bridge = links
    tcp(bridge, 10, gear="D", speed_aaos=invalid, speed_display_aaos=invalid)
    assert not data.get("speed_known")
    tcp(bridge, 11, gear="D", speed_aaos=1, speed_display_aaos=1)
    assert data.get("speed_known")
    tcp(bridge, 12, speed_display_aaos=invalid)
    assert not data.get("speed_known")
    clock.now += 1
    ble(bridge, 20, gear="D", speed_aaos=invalid, speed_display_aaos=invalid)
    assert not data.get("speed_known")


def test_expiring_counter_cannot_be_revived_by_cached_ble(links):
    clock, data, bridge = links
    fields = dict(gear="D", speed_display_aaos=14, speed_aaos=13)
    tcp(bridge, 10, **fields)
    clock.now += 2.75
    tcp(bridge, 10, battery_power_mw=0)
    clock.now += .04
    ble(bridge, 10, **fields)
    clock.now += .32
    bridge._check_freshness(clock.now)
    assert not data.get("speed_known")
    bridge._process_line(b'{"type":"goodbye"}')
    assert data.get("aaos_source") == "ble"
    assert not data.get("speed_known")


def test_handoff_timing_survives_eof_until_first_eligible_ble_sample(links, caplog):
    clock, data, bridge = links
    caplog.set_level("INFO", logger="aaos_bridge")
    tcp(bridge, 20, gear="D", speed_display_aaos=10)
    clock.now += .1
    ble(bridge, 19, gear="D", speed_display_aaos=9)
    bridge._release_tcp()
    assert data.get("aaos_stale")
    clock.now += .7
    ble(bridge, 28, gear="D", speed_display_aaos=11)
    ble(bridge, 29, gear="D", speed_display_aaos=12)
    assert caplog.text.count("AAOS vehicle TCP -> BLE") == 1
    assert "last_tcp_ms_ago=800 ble_sample_ms_ago=0" in caplog.text
    clock.now += 1.
    tcp(bridge, 38, gear="D", speed_display_aaos=13)
    assert "AAOS vehicle BLE -> TCP last_tcp_ms_ago=1800" in caplog.text
