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
            assert json.loads(client.recv(2048)) == {"v": 1, "type": "battery", "fields": snapshot}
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
        ("tcp", ""), ("tcp", "D"), ("tcp", "D"), ("none", "D"), ("ble", "P"),
    ]
    assert all(not s.aaos_stale and s.aaos_last_msg_ts > 0 for s in writes)


@pytest.mark.parametrize("mask,expected", [(0, ("aaos", "aaos")), (1, ("bms", "aaos")),
                                           (2, ("aaos", "bms")), (3, ("bms", "bms"))])
def test_independent_profile_settings_over_both_transports(tmp_path, mask, expected):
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
        assert sources() == expected
        rec.receive_ble({"gear": "D", "display_prefs": 3 - mask})
        rec._process_line(b'{"type":"state","fields":{"soc_source":"bms","gear":"P"}}')
        assert sources() == expected
        for invalid in (-1, 4, 2.0, "1", False, ["bms"], None):
            rec._process_line(json.dumps({"type": "state", "fields": {"gear": "P"},
                                          "display_prefs": invalid}).encode())
            assert sources() == expected
        rec._process_line(b'{"type":"state","fields":{"gear":"P"},"display_prefs":3}')
        assert sources() == ("bms", "bms")
        rec._process_line(b'{"type":"hello"}')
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
                       b'{"type":"state","fields":{"gear":"D"},"display_prefs":0}\n'
                       b'{"type":"heartbeat"}\n'
                       b'{"type":"nav","src":"aaos","active":true,"notification":{"text":"Turn"}}\n')
        with pytest.raises(socket.timeout):
            client.recv(1)
        assert shared.navigation_display().as_dict() == {"text": "Turn"}
        first = shared.snapshot()
        assert (first.aaos_source, first.gear, first.soc_aaos) == ("ble", "P", 22500)
        assert first.aaos_last_msg_ts == before.aaos_last_msg_ts
        assert first.soc_source == first.consumption_source == "bms"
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
