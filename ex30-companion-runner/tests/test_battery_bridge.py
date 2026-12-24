"""The lab adds a return direction without requiring new clients on legacy installs."""

import json
import socket
import threading
import time

import pytest

from aaos_bridge.receiver import AaosBridgeReceiver
from shared.vehicle_data import SharedVehicleData


def test_wifi_takes_priority_ble_snapshot_replaces_and_expires(tmp_path):
    shared = SharedVehicleData()
    receiver = AaosBridgeReceiver(shared, log_dir=str(tmp_path))
    receiver.receive_ble({"gear": "P", "speed_display_aaos": 0, "charge_current_limit_a": 32,
                          "current_pack_capacity_wh": 64000, "soc_aaos": 32000,
                          "battery_power_mw": 4300000, "unexpected_key": "no"})
    snap = shared.snapshot()
    assert snap.aaos_source == "ble"
    assert snap.gear_known and snap.gear == "P" and snap.speed_known and snap.charge_current_limit_a == 32
    assert snap.soc_known and snap.charge_power_known
    assert snap.soc == 50 and snap.power_kw == -4.3 and not hasattr(snap, "unexpected_key")
    receiver.receive_ble({"gear": "N"})
    snap = shared.snapshot()
    assert snap.gear_known and snap.power_kw == 0 and snap.regen_pct == 0
    assert not snap.speed_known and not snap.soc_known and snap.charge_current_limit_a is None
    assert not snap.charge_power_known and snap.current_pack_capacity_wh is None
    receiver._last_ble = time.monotonic() - 4
    guard = threading.Thread(target=receiver._stale_loop, daemon=True)
    guard.start()
    try:
        for _ in range(25):
            if shared.get("aaos_stale"):
                break
            time.sleep(.02)
        assert shared.get("aaos_stale")
        assert shared.get("aaos_source") == "none"
        with socket.socket() as tcp:
            receiver._activate_connection(tcp, "local")
            receiver._process_line(b'{"type":"state","fields":{"gear":"D"}}', conn=tcp)
            receiver.receive_ble({"gear": "P", "battery_power_mw": 0})
            assert shared.get("gear") == "D"
            assert shared.get("aaos_source") == "tcp"
    finally:
        receiver.stop()
        guard.join(1)


@pytest.mark.parametrize("enabled,requested", [(False, True), (True, False), (True, True)])
def test_battery_reply_requires_both_peers(tmp_path, enabled, requested):
    shared = SharedVehicleData()
    snapshot = {"avg_c": 20.0, "4907": "301010"}
    receiver = AaosBridgeReceiver(shared, log_dir=str(tmp_path),
                                  battery_snapshot=(lambda: snapshot) if enabled else None)
    server, client = socket.socketpair()
    receiver._activate_connection(server, "local")
    thread = threading.Thread(target=receiver._handle, args=(server, "local"), daemon=True)
    thread.start()
    try:
        client.settimeout(.5)
        hello = {"type": "hello", "schema_version": 1}
        if requested:
            hello["battery_return"] = 1
        client.sendall(json.dumps(hello).encode() + b"\n")
        if enabled and requested:
            assert json.loads(client.recv(2048)) == {
                "v": 1, "type": "battery", "fields": snapshot, "_trip": 1,
            }
        else:
            with pytest.raises(socket.timeout):
                client.recv(1)
        client.sendall(b'{"type":"state","fields":{"gear":"P","charge_current_limit_a":32}}\n')
        for _ in range(20):
            if shared.get("gear") == "P":
                break
            time.sleep(.02)
        assert shared.get("gear") == "P" and shared.get("charge_current_limit_a") == 32
    finally:
        client.close()
        receiver.stop()
        thread.join(1)


def test_ble_can_cover_a_silent_tcp_socket_without_closing_it(tmp_path):
    shared = SharedVehicleData()
    receiver = AaosBridgeReceiver(shared, log_dir=str(tmp_path))
    with socket.socket() as tcp:
        receiver._activate_connection(tcp, "local")
        receiver._process_line(b'{"type":"state","fields":{"gear":"D"}}', conn=tcp)
        receiver._last_tcp = time.monotonic() - 16
        receiver.receive_ble({"gear": "P", "speed_display_aaos": 0})
        assert shared.get("gear") == "P" and tcp.fileno() >= 0
        receiver._process_line(b'{"type":"heartbeat"}', conn=tcp)
        assert receiver._last_ble is not None
        assert shared.get("aaos_source") == "ble"
        receiver._process_line(b'{"type":"state","fields":{"gear":"N"}}', conn=tcp)
        receiver.receive_ble({"gear": "P"})
        assert shared.get("gear") == "N" and receiver._last_ble is None
        assert shared.get("aaos_source") == "tcp"


def test_received_source_is_local_and_atomic_with_values(tmp_path, monkeypatch):
    shared = SharedVehicleData()
    receiver = AaosBridgeReceiver(shared, log_dir=str(tmp_path))
    assert shared.get("aaos_source") == "none"
    receiver._process_line(b'{"type":"nav","active":false}')
    receiver._process_line(b'{"type":"state","fields":{"aaos_source":"tcp"}}')
    receiver.receive_ble({"aaos_source": "ble"})
    assert shared.get("aaos_source") == "none"

    writes, update = [], shared.update

    def record(**values):
        update(**values)
        writes.append(shared.snapshot())

    monkeypatch.setattr(shared, "update", record)
    receiver._process_line(b'{"type":"hello"}')
    receiver._process_line(b'{"type":"state","fields":{"gear":"D","aaos_source":"ble"}}')
    receiver._process_line(b'{"type":"heartbeat"}')
    receiver._process_line(b'{"type":"goodbye"}')
    receiver.receive_ble({"gear": "P", "aaos_source": "tcp"})
    assert [(s.aaos_source, s.gear) for s in writes] == [
        ("tcp", "D"), ("none", "D"), ("ble", "P"),
    ]
    assert [s.aaos_stale for s in writes] == [False, True, False]
    assert writes[0].aaos_last_msg_ts == writes[1].aaos_last_msg_ts > 0


@pytest.mark.parametrize("mask,expected", [(0, ("aaos", "aaos")), (1, ("aaos", "aaos")),
                                           (2, ("aaos", "bms")), (3, ("aaos", "bms"))])
def test_retired_soc_preference_is_ignored_over_both_transports(tmp_path, mask, expected):
    shared = SharedVehicleData()
    rec = AaosBridgeReceiver(shared, log_dir=str(tmp_path))

    def sources():
        snap = shared.snapshot()
        return snap.soc_source, snap.consumption_source

    rec.receive_ble({"gear": "P", "display_prefs": mask})
    assert sources() == expected
    rec.receive_ble({"gear": "P"})  # v36 and default v37 omit this field.
    assert sources() == ("aaos", "aaos")
    with socket.socket() as tcp:
        rec._activate_connection(tcp, "local")
        rec._process_line(json.dumps({"type": "hello", "display_prefs": mask}).encode(), conn=tcp)
        assert sources() == ("aaos", "aaos")  # stage TCP settings until first observation
        rec.receive_ble({"gear": "D", "display_prefs": 3 - mask})
        assert shared.get("gear") == "D"
        rec._process_line(b'{"type":"state","fields":{"soc_source":"bms","gear":"P"}}')
        assert sources() == expected
        for invalid in (-1, 4, 2.0, "1", False, ["bms"], None):
            rec._process_line(json.dumps({"type": "state", "fields": {"gear": "P"},
                                          "display_prefs": invalid}).encode())
            assert sources() == expected
        rec._process_line(b'{"type":"state","fields":{"gear":"P"},"display_prefs":3}')
        assert sources() == ("aaos", "bms")
        rec.receive_ble({"gear": "D", "display_prefs": 3 - mask})
        rec._process_line(b'{"type":"hello"}')
        # Fresh standby BLE owns the display until a reading on this new subscription.
        assert shared.get("aaos_source") == "ble"
        assert sources() == ("aaos", "bms" if (3 - mask) & 2 else "aaos")
        rec._process_line(b'{"type":"state","fields":{"gear":"P"}}')
        assert sources() == ("aaos", "aaos")


def test_nav_only_socket_cannot_capture_telemetry_or_return_battery(tmp_path):
    shared = SharedVehicleData()
    rec = AaosBridgeReceiver(shared, nav_enabled=True, log_dir=str(tmp_path),
                             battery_snapshot=lambda: {"bms_soc": 36.2})
    rec.receive_ble({"gear": "P", "soc_aaos": 22500, "display_prefs": 3})
    before = shared.snapshot()
    server, client = socket.socketpair()
    rec._activate_connection(server, "local")
    thread = threading.Thread(target=rec._handle, args=(server, "local"), daemon=True)
    thread.start()
    try:
        client.settimeout(.3)
        client.sendall(b'{"type":"hello","schema_version":1,"nav_only":true,"battery_return":1}\n'
                       b'{"type":"state","fields":{"gear":"D"},"display_prefs":0,"trip":[1,1,1,0,0,0]}\n'
                       b'{"type":"heartbeat"}\n'
                       b'{"type":"nav","src":"aaos","active":true,"notification":{"text":"Turn"}}\n')
        with pytest.raises(socket.timeout):
            client.recv(1)
        assert shared.navigation_display().as_dict() == {"text": "Turn"}
        first = shared.snapshot()
        assert (first.aaos_source, first.gear, first.soc_aaos) == ("ble", "P", 22500)
        assert first.aaos_last_msg_ts == before.aaos_last_msg_ts
        assert first.soc_source == "aaos" and first.consumption_source == "bms"
        assert first.distance_source == "odo" and first.charge_state is None
        rec._last_ble = time.monotonic() - 4
        rec.receive_ble({"gear": "N", "soc_aaos": 22000, "display_prefs": 1})
        assert shared.get("gear") == "N"
        assert shared.get("consumption_source") == "aaos"
        assert shared.navigation_display() is not None
    finally:
        client.close()
        thread.join(1)
        rec.stop()
    assert shared.navigation_display() is None
    assert shared.get("soc_aaos") == 22000 and shared.get("aaos_source") == "ble"


@pytest.mark.parametrize("marker", [{}, {"full": True}])
def test_ble_handoff_publishes_only_complete_dashboard_frames(tmp_path, monkeypatch, marker):
    shared = SharedVehicleData()
    rec = AaosBridgeReceiver(shared, log_dir=str(tmp_path))
    parked = dict(gear="P", speed_display_aaos=0, range_m_aaos=118000)
    rec.receive_ble(parked)
    original = shared.update
    frames = []

    def observe(**values):
        original(**values)
        frames.append(shared.snapshot())

    monkeypatch.setattr(shared, "update", observe)
    with socket.socket() as tcp:
        rec._activate_connection(tcp, "local")
        rec._process_line(b'{"type":"hello","schema_version":1}', conn=tcp)
        rec._process_line(b'{"type":"heartbeat"}', conn=tcp)
        assert frames == []
        rec.receive_ble(dict(parked, range_m_aaos=117000))
        rec._process_line(json.dumps(dict(type="state", fields=parked, **marker)).encode(), conn=tcp)
        rec.receive_ble(dict(parked, gear="D"))  # late BLE callback
        rec._process_line(b'{"type":"state","fields":{"gear":"D"}}', conn=tcp)
        assert [(s.aaos_source, s.gear, s.range_m_aaos) for s in frames] == [
            ("ble", "P", 117000), ("tcp", "P", 118000), ("tcp", "D", 118000)]
        assert all(s.gear_known and s.speed_known and s.range_known for s in frames)
        rec._process_line(b'{"type":"goodbye"}', conn=tcp)
        rec.receive_ble(parked)
        assert shared.get("aaos_source") == "ble"


def test_no_tcp_control_frame_can_extend_ble_lease(tmp_path):
    shared = SharedVehicleData()
    rec = AaosBridgeReceiver(shared, log_dir=str(tmp_path))
    rec.receive_ble(dict(gear="P", speed_display_aaos=0, soc_aaos=12000))
    before = shared.snapshot()
    with socket.socket() as tcp:
        rec._activate_connection(tcp, "local")
        rec._process_line(b'{"type":"hello","display_prefs":3}', conn=tcp)
        for fields in ({}, None, {"gear": None}, {"gear": "Q"}, {"other": True},
                       {"speed_display_aaos": "30"}, {"charge_port_connected": 1}):
            rec._process_line(json.dumps(dict(type="state", fields=fields, display_prefs=2,
                                              trip=[1, 4, 1, 2, 3, 0], full=True)).encode(), conn=tcp)
        rec._process_line(b'{"type":"heartbeat"}', conn=tcp)
        rec.receive_ble({"display_prefs": 3, "trip": [1, 4, 1, 2, 3, 0]})
        assert shared.snapshot() == before
        rec._last_ble = time.monotonic() - 4
        guard = threading.Thread(target=rec._stale_loop, daemon=True)
        guard.start()
        try:
            for _ in range(40):
                if shared.get("aaos_stale"):
                    break
                time.sleep(.02)
            rec._process_line(b'{"type":"hello"}', conn=tcp)
            rec._process_line(b'{"type":"heartbeat"}', conn=tcp)
            assert shared.get("aaos_stale") and shared.get("aaos_source") == "none"
            assert shared.get("aaos_last_msg_ts") == before.aaos_last_msg_ts
            rec._process_line(b'{"type":"state","fields":{"gear":"R"}}', conn=tcp)
            assert shared.get("gear") == "R" and not shared.get("speed_known")
            assert shared.get("soc_aaos") is None
        finally:
            rec.stop()
            guard.join(1)


def test_missing_full_fields_are_withdrawn_without_mixing_battery_sessions(tmp_path):
    shared = SharedVehicleData()
    rec = AaosBridgeReceiver(shared, log_dir=str(tmp_path))
    rec.receive_ble(dict(gear="P", speed_display_aaos=1, soc_aaos=30000,
                         current_pack_capacity_wh=60000, range_m_aaos=118000,
                         charge_port_connected=True, battery_power_mw=4200000))
    rec._process_line(b'{"type":"hello"}')
    rec._process_line(b'{"type":"state","full":true,"fields":{"gear":"R","soc_aaos":33000}}')
    snap = shared.snapshot()
    assert snap.aaos_source == "tcp" and snap.gear_known and snap.gear == "R"
    assert not snap.speed_known and not snap.range_known and not snap.charge_power_known
    assert snap.range_m_aaos == 0
    assert snap.current_pack_capacity_wh is None and not snap.soc_known
    assert snap.nominal_pack_capacity_wh is None and snap.soc_aaos == 33000
    assert snap.charge_port_connected is None and not snap.is_charging
    rec._process_line(b'{"type":"state","full":true,"fields":{"speed_display_aaos":5}}')
    snap = shared.snapshot()
    assert snap.speed_known and snap.speed == 18 and not snap.gear_known and not snap.soc_known
    rec._process_line(b'{"type":"state","fields":{"gear":"UNKNOWN"}}')
    assert not shared.get("gear_known")


def test_trip_extension_and_speed_time_follow_their_source(tmp_path):
    shared = SharedVehicleData()
    rec = AaosBridgeReceiver(shared, log_dir=str(tmp_path))
    trip = [1, 2, 1073741823, 12, 23500, 0]
    rec.receive_ble(dict(gear="D", speed_aaos=7, trip=trip))
    snap = shared.snapshot()
    assert snap.distance_source == "precise" and snap.charge_state == 2
    assert (snap.distance_epoch, snap.distance_seq, snap.distance_mm, snap.distance_gaps) == tuple(trip[2:])
    assert snap.speed_ns is None and not snap.speed_known
    rec._process_line(json.dumps(dict(type="state", fields={"speed_aaos": 7},
                                      speed_ns=3000000000, trip=trip)).encode())
    assert shared.get("speed_ns") == 3000000000 and shared.get("distance_mm") == 23500
    assert str(trip[2]) not in next(tmp_path.glob("*.jsonl")).read_text()
    last = shared.get("aaos_last_msg_ts")
    rec._process_line(b'{"type":"state","fields":{},"trip":[0,0,null,null,null,null]}')
    snap = shared.snapshot()
    assert snap.distance_source == "odo" and snap.charge_state == 0 and snap.distance_mm is None
    assert snap.aaos_last_msg_ts == last
    rec._process_line(b'{"type":"state","fields":{"gear":"R"},"trip":[1,4,0,2,3,4],"speed_ns":12}')
    assert shared.get("speed_ns") == 3000000000 and shared.get("charge_state") == 0
    rec._process_line(b'{"type":"state","fields":{"speed_aaos":4}}')
    assert shared.get("speed_ns") is None
    rec._process_line(b'{"type":"state","fields":{"speed_aaos":5},"speed_ns":true}')
    assert shared.get("speed_ns") is None
    rec._process_line(b'{"type":"state","fields":{"speed_aaos":6},"speed_ns":1234}')
    rec.receive_ble(dict(gear="P"))
    assert shared.get("charge_state") is None and shared.get("speed_ns") is None


def test_grid_energy_is_not_session_regen_on_either_transport(tmp_path, monkeypatch):
    shared = SharedVehicleData()
    rec = AaosBridgeReceiver(shared, log_dir=str(tmp_path))
    now = 100.
    monkeypatch.setattr(time, "monotonic", lambda: now)
    incoming = {"battery_power_mw": 3600000}
    for _ in range(2):
        rec.receive_ble(dict(incoming, charge_port_connected=True))
        now += 1
    assert shared.get("charge_power_kw") == 3.6 and shared.get("regen_kwh") == 0
    for fields, metadata in [
        (dict(incoming, charge_port_connected=True), {}),
        (incoming, {}),  # unchanged, still plugged
        (dict(incoming, charge_port_connected=None), {"trip": [0, 1, None, None, None, None]}),
        (incoming, {}),  # port unavailable but active charge state
    ]:
        rec._process_line(json.dumps(dict(type="state", fields=fields, **metadata)).encode())
        now += 1
        assert shared.get("regen_kwh") == 0
    rec._process_line(b'{"type":"state","fields":{"charge_port_connected":false},'
                      b'"trip":[0,2,null,null,null,null]}')
    rec._process_line(json.dumps(dict(type="state", fields=incoming)).encode())
    assert shared.get("regen_kwh") == pytest.approx(.001)


def test_same_tcp_socket_resumes_deltas_without_reviving_old_speed_or_ble_fields(tmp_path):
    shared = SharedVehicleData()
    rec = AaosBridgeReceiver(shared, log_dir=str(tmp_path))
    with socket.socket() as tcp:
        rec._activate_connection(tcp, "local")
        rec._process_line(b'{"type":"state","full":true,"fields":{"gear":"P","soc_aaos":12345,"speed_display_aaos":10,"charge_current_limit_a":32}}', tcp)
        rec._last_tcp -= 17
        rec.receive_ble({"gear": "R", "soc_aaos": 22222, "range_m_aaos": 3434})
        rec._process_line(b'{"type":"state","fields":{"charge_current_limit_a":null}}', tcp)
        rec._process_line(b'{"type":"state","fields":{}}', tcp)
        assert shared.get("aaos_source") == "ble"
        rec._process_line(b'{"type":"state","fields":{"speed_aaos":0}}', tcp)
        s = shared.snapshot()
        assert s.aaos_source == "tcp" and s.gear_known and s.gear == "P"
        assert s.charge_current_limit_a is None
        assert s.soc_aaos == 12345 and not s.range_known and s.speed_display_aaos == 0
        rec._process_line(b'{"type":"state","full":true,"fields":{}}', tcp)
        assert not shared.get("gear_known") and shared.get("soc_aaos") is None
