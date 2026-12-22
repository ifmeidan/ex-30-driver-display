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
        with socket.socket() as tcp:
            receiver._activate_connection(tcp, "local")
            receiver._process_line(b'{"type":"state","fields":{"gear":"D"}}', conn=tcp)
            receiver.receive_ble({"gear": "P", "battery_power_mw": 0})
            assert shared.get("gear") == "D"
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
        receiver._process_line(b'{"type":"state","fields":{"gear":"N"}}', conn=tcp)
        receiver.receive_ble({"gear": "P"})
        assert shared.get("gear") == "N" and receiver._last_ble is None
