"""Check the rendered charge estimate and the original unscaled bridge wire values."""

import json
import socket

import pytest

pytest.importorskip("PySide6")
from PySide6.QtCore import QObject

from aaos_bridge.receiver import AaosBridgeReceiver
from .test_display_transitions import app, display


@pytest.mark.parametrize("minutes,raw,text", [
    (True, 126, "2 h 6 min remaining"),
    (True, 124, "2 h 4 min remaining"),
    (True, 60, "1 h remaining"),
    (True, 1, "1 min remaining"),
    (False, 7440, "2 h 4 min remaining"),
])
def test_time_is_converted_once_on_both_transports_and_standby(display, tmp_path, minutes, raw, text):
    view, shared, _ = display
    view.rootObject().setProperty("phase", "dash")
    label = view.rootObject().findChild(QObject, "chargeRemaining")
    bridge = AaosBridgeReceiver(shared, log_dir=str(tmp_path), charge_time_in_minutes=minutes)
    fields = dict(charge_port_connected=True, charge_time_remaining_s=raw)

    def check(source):
        view.model._tick()
        assert shared.get("aaos_source") == source
        assert shared.get("charge_time_remaining_s") == raw * (60 if minutes else 1)
        assert label.property("text") == text

    with socket.socket() as tcp:
        bridge._activate_connection(tcp, "local")
        bridge._process_line(json.dumps(dict(type="state", fields=fields)).encode())
        check("tcp")
        bridge.receive_ble(fields)
        bridge._process_line(b'{"type":"goodbye"}')
        check("ble")
        bridge.receive_ble(fields)
        check("ble")
        bridge._process_line(b'{"type":"state","fields":{"charge_port_connected":true}}')
        view.model._tick()
        assert shared.get("charge_time_remaining_s") is None and view.model.chargeTimeRemainingS == 0
        bridge._process_line(json.dumps(dict(type="state", fields=fields)).encode())
        check("tcp")
    log, = tmp_path.glob("aaos_bridge_*.jsonl")
    assert json.loads(log.read_text().splitlines()[0])["fields"]["charge_time_remaining_s"] == raw
