"""Receiver-side smoke tests: feed protocol frames, assert SharedVehicleData."""

from __future__ import annotations

import json
import socket
import time

import pytest

from aaos_bridge.receiver import AaosBridgeReceiver, WIRE_FIELDS
from shared.vehicle_data import SharedVehicleData


def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


@pytest.fixture
def receiver(tmp_path):
    shared = SharedVehicleData()
    port = _free_port()
    rec = AaosBridgeReceiver(shared, host="127.0.0.1", port=port,
                             log_dir=str(tmp_path), stale_after_s=0.5)
    rec.start()
    # give the accept loop a moment to bind
    time.sleep(0.1)
    yield shared, rec, port, tmp_path
    rec.stop()


def _send(port: int, frames: list[dict]) -> None:
    with socket.create_connection(("127.0.0.1", port), timeout=2.0) as s:
        for frame in frames:
            s.sendall((json.dumps(frame) + "\n").encode("utf-8"))
        # let the receiver drain before close so we don't race the test asserts
        time.sleep(0.1)


def _wait_until(predicate, timeout=2.0, interval=0.05):
    deadline = time.time() + timeout
    while time.time() < deadline:
        if predicate():
            return True
        time.sleep(interval)
    return False


def test_state_frame_updates_shared_data(receiver):
    shared, _, port, _ = receiver
    _send(port, [
        {"type": "hello", "ts": 1, "app_version": "0.1.0",
         "schema_version": 1, "fields_subscribed": ["gear"]},
        {"type": "state", "ts": 2, "src": "aaos", "fields": {
            "gear": "D",
            "parking_brake": False,
            "speed_aaos": 13.4,
            "soc_aaos": 32500.0,
            "ignition_state": "ON",
        }},
    ])
    assert _wait_until(lambda: shared.snapshot().gear == "D")
    snap = shared.snapshot()
    assert snap.gear == "D"
    assert snap.parking_brake is False
    assert abs(snap.speed_aaos - 13.4) < 1e-6
    assert abs(snap.soc_aaos - 32500.0) < 1e-6
    assert snap.ignition_state == "ON"
    assert snap.aaos_stale is False


def test_display_speed_is_the_only_speed_source(tmp_path):
    """The displayed `speed` comes ONLY from the dash-calibrated
    `speed_display_aaos`. A raw-only frame updates the `_aaos` diagnostic
    copy but must NEVER move the displayed speed (no fallback)."""
    shared = SharedVehicleData()
    port = _free_port()
    rec = AaosBridgeReceiver(shared, host="127.0.0.1", port=port,
                             log_dir=str(tmp_path), stale_after_s=999.0)
    rec.start()
    time.sleep(0.1)
    try:
        # Calibrated value drives the display.
        _send(port, [
            {"type": "state", "ts": 1, "src": "aaos", "fields": {
                "speed_display_aaos": 25.0,   # 90 km/h
            }},
        ])
        assert _wait_until(lambda: shared.snapshot().speed == 90)

        # A later raw-only frame must not touch the display, even though it
        # would decode to a very different speed if a fallback existed.
        _send(port, [
            {"type": "state", "ts": 2, "src": "aaos", "fields": {
                "speed_aaos": 5.0,            # would be 18 km/h via fallback
            }},
        ])
        # Wait for the raw copy to land, proving the frame was processed...
        assert _wait_until(lambda: abs(shared.snapshot().speed_aaos - 5.0) < 1e-6)
        # ...yet the displayed speed is unchanged.
        assert shared.snapshot().speed == 90
    finally:
        rec.stop()


def test_pack_capacity_calibrates_soc(tmp_path):
    """Use INFO_EV_BATTERY_CAPACITY from the seed snapshot for the percentage."""
    shared = SharedVehicleData()
    port = _free_port()
    # A 51 kWh Standard Range car reports 50% with 25,500 Wh remaining.
    rec = AaosBridgeReceiver(shared, host="127.0.0.1", port=port,
                             log_dir=str(tmp_path), stale_after_s=999.0,
                             pack_capacity_wh=64000.0)
    rec.start()
    time.sleep(0.1)
    try:
        _send(port, [
            {"type": "state", "ts": 1, "src": "aaos", "fields": {
                "pack_capacity_wh": 51000.0,
                "soc_aaos": 25500.0,
            }},
        ])
        assert _wait_until(lambda: shared.snapshot().pack_capacity_wh == 51000.0)
        assert abs(shared.snapshot().soc - 50.0) < 1e-3
    finally:
        rec.stop()


def test_battery_estimate_recomputes_on_late_capacity_and_starts_fresh(tmp_path):
    shared = SharedVehicleData()
    rec = AaosBridgeReceiver(shared, log_dir=str(tmp_path))
    rec._apply_state({"fields": {"soc_aaos": 52200}})
    assert not shared.snapshot().soc_known
    rec._apply_state({"fields": {"pack_capacity_wh": 63000}})
    snap = shared.snapshot()
    assert snap.soc == pytest.approx(52200 / 63000 * 100)
    rec._process_line(b'{"type":"hello"}')
    rec._apply_state({"fields": {"pack_capacity_wh": 51000}})
    snap = shared.snapshot()
    assert not snap.soc_known and snap.soc_aaos is None
    rec._apply_state({"fields": {"soc_aaos": 0}})
    assert shared.snapshot().soc_known and shared.snapshot().soc == 0
    rec._apply_state({"fields": {"soc_aaos": None}})
    assert not shared.snapshot().soc_known
    rec._apply_state({"fields": {"soc_aaos": 25500}})
    assert shared.snapshot().soc == 50
    rec._process_line(b'{"type":"goodbye"}')
    assert not shared.snapshot().soc_known
    rec._apply_state({"fields": {"soc_aaos": 25500}})
    assert not shared.snapshot().soc_known


def test_invalid_battery_samples_do_not_create_or_overwrite_a_reading(tmp_path):
    shared = SharedVehicleData()
    rec = AaosBridgeReceiver(shared, log_dir=str(tmp_path))
    for bad in (True, "bad", -1, float("nan"), float("inf"), 10 ** 400):
        rec._apply_state({"fields": {"soc_aaos": bad, "pack_capacity_wh": bad, "gear": "P"}})
    snap = shared.snapshot()
    assert not snap.soc_known and snap.soc_aaos is None and not snap.pack_capacity_wh
    assert snap.gear == "P"
    rec._apply_state({"fields": {"soc_aaos": 25500, "pack_capacity_wh": 51000}})
    rec._apply_state({"fields": {"pack_capacity_wh": 0, "soc_aaos": -1}})
    snap = shared.snapshot()
    assert snap.soc == 50 and snap.pack_capacity_wh == 51000


def test_charge_port_connected_sets_is_charging(tmp_path):
    shared = SharedVehicleData()
    port = _free_port()
    rec = AaosBridgeReceiver(shared, host="127.0.0.1", port=port,
                             log_dir=str(tmp_path), stale_after_s=999.0)
    rec.start()
    time.sleep(0.1)
    try:
        _send(port, [
            {"type": "state", "ts": 1, "src": "aaos", "fields": {
                "charge_port_connected": True,
                # 50 kW DC fast charge = 50,000,000 mW. Wire field is signed
                # per VHAL spec: positive = charging (after AAOS-side flip).
                "battery_power_mw": 50_000_000.0,
            }},
        ])
        assert _wait_until(lambda: shared.snapshot().is_charging is True)
        assert abs(shared.snapshot().charge_power_kw - 50.0) < 1e-6
        # And it clears when the cable is unplugged.
        _send(port, [
            {"type": "state", "ts": 2, "src": "aaos", "fields": {
                "charge_port_connected": False,
            }},
        ])
        assert _wait_until(lambda: shared.snapshot().is_charging is False)
    finally:
        rec.stop()


def test_canonical_aliases_are_written(tmp_path):
    """AAOS-covered fields also land on the canonical OBD-shared attributes,
    converted to the units the UI expects (km/h, %, °C)."""
    shared = SharedVehicleData()
    port = _free_port()
    rec = AaosBridgeReceiver(shared, host="127.0.0.1", port=port,
                             log_dir=str(tmp_path), stale_after_s=999.0,
                             pack_capacity_wh=64000.0)
    rec.start()
    time.sleep(0.1)
    try:
        _send(port, [
            {"type": "state", "ts": 1, "src": "aaos", "fields": {
                "speed_display_aaos": 27.7778,   # 100 km/h (drives display)
                "speed_aaos": 10.0,              # 36 km/h raw — diagnostics only
                "soc_aaos": 32000.0,             # 50% of 64 kWh
                "pack_capacity_wh": 64000.0,
                "ambient_temp_aaos": 18.5,
            }},
        ])
        assert _wait_until(lambda: shared.snapshot().speed == 100)
        snap = shared.snapshot()
        assert snap.speed == 100                  # km/h, int — from display, not raw
        assert abs(snap.soc - 50.0) < 1e-3        # %
        assert abs(snap.ambient_temp - 18.5) < 1e-6
        # _aaos copies are still present for divergence diagnostics
        assert abs(snap.speed_aaos - 10.0) < 1e-3
        assert abs(snap.soc_aaos - 32000.0) < 1e-3
    finally:
        rec.stop()


def test_unknown_fields_are_dropped(receiver):
    shared, _, port, _ = receiver
    _send(port, [
        {"type": "state", "ts": 1, "src": "aaos", "fields": {
            "gear": "P",
            "totally_made_up": "danger",
            "__class__": "evil",
        }},
    ])
    assert _wait_until(lambda: shared.snapshot().gear == "P")
    snap = shared.snapshot()
    # Whitelist must reject anything outside WIRE_FIELDS.
    assert not hasattr(snap, "totally_made_up")
    assert "totally_made_up" not in WIRE_FIELDS


def test_bad_json_line_does_not_kill_connection(receiver):
    shared, _, port, _ = receiver
    with socket.create_connection(("127.0.0.1", port), timeout=2.0) as s:
        s.sendall(b"not json at all\n")
        s.sendall(json.dumps(
            {"type": "state", "ts": 1, "src": "aaos",
             "fields": {"gear": "R"}}
        ).encode() + b"\n")
        time.sleep(0.2)
    assert _wait_until(lambda: shared.snapshot().gear == "R")


def test_jsonl_log_is_written(receiver):
    shared, _, port, log_dir = receiver
    _send(port, [
        {"type": "heartbeat", "ts": 1},
        {"type": "state", "ts": 2, "src": "aaos", "fields": {"gear": "N"}},
    ])
    assert _wait_until(lambda: shared.snapshot().gear == "N")
    files = list(log_dir.glob("aaos_bridge_*.jsonl"))
    assert files, "expected a jsonl log file"
    contents = files[0].read_text(encoding="utf-8").splitlines()
    types = [json.loads(line)["type"] for line in contents]
    assert "heartbeat" in types
    assert "state" in types


def test_stale_flag_flips_after_silence(receiver):
    shared, _, port, _ = receiver
    _send(port, [
        {"type": "state", "ts": 1, "src": "aaos", "fields": {"gear": "D"}},
    ])
    assert _wait_until(lambda: shared.snapshot().aaos_stale is False)
    # receiver fixture configures stale_after_s=0.5 — wait a touch longer
    assert _wait_until(lambda: shared.snapshot().aaos_stale is True, timeout=2.0)


def test_new_connection_drops_old(receiver):
    shared, _, port, _ = receiver
    s1 = socket.create_connection(("127.0.0.1", port), timeout=2.0)
    try:
        s1.sendall(json.dumps(
            {"type": "state", "ts": 1, "src": "aaos", "fields": {"gear": "P"}}
        ).encode() + b"\n")
        time.sleep(0.1)
        s2 = socket.create_connection(("127.0.0.1", port), timeout=2.0)
        try:
            s2.sendall(json.dumps(
                {"type": "state", "ts": 2, "src": "aaos", "fields": {"gear": "D"}}
            ).encode() + b"\n")
            assert _wait_until(lambda: shared.snapshot().gear == "D")
        finally:
            s2.close()
    finally:
        s1.close()


def _wire(sock, frame):
    sock.sendall(json.dumps(frame, ensure_ascii=False).encode() + b"\n")


def _nav(notification):
    return {"type": "nav", "ts": 100, "src": "aaos", "active": True, "notification": notification}


_CLEAR = {"type": "nav", "ts": 101, "src": "aaos", "active": False}


def test_navigation_ignored_by_default(receiver):
    shared, _, port, log_dir = receiver
    _send(port, [_nav({"title": "150 m", "text": "Atatürk Cd."})])
    assert shared.navigation_display() is None
    assert shared.snapshot().aaos_last_msg_ts == 0
    assert not list(log_dir.glob("aaos_bridge_*.jsonl"))


@pytest.fixture
def nav_receiver(tmp_path):
    calls = []
    class Clock:
        consider = staticmethod(calls.append)

    shared = SharedVehicleData()
    port = _free_port()
    rec = AaosBridgeReceiver(shared, host="127.0.0.1", port=port, log_dir=str(tmp_path),
                             clock_syncer=Clock(), nav_enabled=True,
                             stale_after_s=10, nav_stale_after_s=1.0)
    rec.start()
    time.sleep(0.1)
    try:
        yield shared, rec, port, calls
    finally:
        rec.stop()


def test_maps_notification_received_without_persistence(nav_receiver, tmp_path, caplog):
    import base64
    import binascii
    import struct
    import zlib
    from shared.drive_logger import DriveLogger

    shared, _, port, clock_calls = nav_receiver
    def chunk(kind, value):
        data = kind + value
        return struct.pack(">I", len(value)) + data + struct.pack(">I", binascii.crc32(data))
    png = (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", 1, 1, 8, 6, 0, 0, 0))
           + chunk(b"IDAT", zlib.compress(b"\0\xff\xff\xff\xff")) + chunk(b"IEND", b""))
    encoded = base64.b64encode(png).decode()
    road = "Köprü Girişi 🌉"
    notification = {
        "title": "0.8 mi", "text": road, "subText": "7 min · 2.3 mi · 16:40",
        "whenMillis": 1780000000000, "number": 3, "color": -98765432,
        "bigTitle": None, "descriptions": ["Take exit 399"], "actionLabels": ["Sessize al"],
        "textLines": ["A" * 1000] * 8,  # Genuine display lines can exceed the telemetry limit.
        "images": [{"source": "large", "resource": "maps:id/artwork", "width": 1, "height": 1,
                    "png": encoded}],
        "extras": {"channel": "directions", "steps": [0, 1.25, False, road],
                   "car": {"display": {"timestamp": 9999}}}, "truncated": True,
    }
    drive = DriveLogger(shared, log_dir=str(tmp_path / "drives"), interval_s=0.02)
    with caplog.at_level("INFO", logger="aaos_bridge"):
        with socket.create_connection(("127.0.0.1", port)) as sock:
            _wire(sock, _nav(notification))
            assert _wait_until(lambda: shared.navigation_display() is not None)
            display = shared.navigation_display()
            assert display.as_dict() == notification
            detached = display.as_dict()
            detached["extras"]["steps"].clear()
            assert display.as_dict() == notification
            assert encoded not in repr(display)
            assert road not in repr(display)
            assert road not in repr(shared.snapshot())
            assert clock_calls == []
            assert shared.snapshot().aaos_stale is True
            drive.start()
            time.sleep(0.08)
            drive.stop()

            smaller = {"text": "Devam et"}
            _wire(sock, _nav(smaller))
            assert _wait_until(lambda: shared.navigation_display().as_dict() == smaller)
            _wire(sock, _CLEAR)
            assert _wait_until(lambda: shared.navigation_display() is None)
        assert not list(tmp_path.glob("aaos_bridge_*.jsonl"))
        persisted = caplog.text + "\n".join(f.read_text() for f in tmp_path.rglob("*.csv"))
        assert not any("nav" in r.getMessage().lower() or "Maps" in r.getMessage()
                       for r in caplog.records if r.name == "aaos_bridge")
        for content in (road, encoded, "Sessize al", "Take exit 399", "Devam et"):
            assert content not in persisted


def test_navigation_expires_with_telemetry_heartbeats(nav_receiver):
    shared, _, port, _ = nav_receiver
    with socket.create_connection(("127.0.0.1", port)) as sock:
        _wire(sock, _nav({"title": "400 m"}))
        assert _wait_until(lambda: shared.navigation_display() is not None)
        _wire(sock, {"type": "heartbeat", "ts": 20})
        assert _wait_until(lambda: not shared.snapshot().aaos_stale)
        assert _wait_until(lambda: shared.navigation_display() is None, timeout=2)
        assert not shared.snapshot().aaos_stale


def test_navigation_session_ownership_and_resets(nav_receiver):
    shared, rec, port, _ = nav_receiver
    with socket.create_connection(("127.0.0.1", port)) as first:
        _wire(first, _nav({"text": "First connection"}))
        assert _wait_until(lambda: shared.navigation_display() is not None)
        with socket.create_connection(("127.0.0.1", port)) as replacement:
            assert _wait_until(lambda: shared.navigation_display() is None)
            for clear in ({"type": "hello"}, {"type": "goodbye"}, _CLEAR):
                _wire(replacement, _nav({"text": "Latest"}))
                assert _wait_until(lambda: shared.navigation_display() is not None)
                stale = object()
                for frame in (_nav({"text": "Stale"}), _CLEAR, {"type": "goodbye"}):
                    rec._process_line(json.dumps(frame).encode(), conn=stale)
                assert shared.navigation_display().as_dict() == {"text": "Latest"}
                _wire(replacement, clear)
                assert _wait_until(lambda: shared.navigation_display() is None)
            _wire(replacement, _nav({"title": "5 exits"}))
            assert _wait_until(lambda: shared.navigation_display() is not None)
        assert _wait_until(lambda: shared.navigation_display() is None)


def test_bad_nav_frames_do_not_change_state_or_log_contents(nav_receiver, tmp_path, caplog):
    from aaos_bridge.receiver import MAX_NAV_LINE_BYTES, MAX_LINE_BYTES

    shared, _, port, _ = nav_receiver
    marker = "Never log this payload"
    with caplog.at_level("INFO", logger="aaos_bridge"):
        with socket.create_connection(("127.0.0.1", port)) as sock:
            _wire(sock, _nav({"title":"First"}))
            assert _wait_until(lambda: shared.navigation_display() is not None)
            for wrong in (
                {"title": {"thing": marker}},
                {"images": [{"source": "large", "width": 1, "height": 1, "png": marker}]},
                {"images": [{"source": "large", "width": 99999999, "height": 1, "png": "aaaa"}]},
                {"text": "\U0001f600" * 513},
                {"extras": {"nested": {"level2": {"tooDeep": {}}}}},
                {"extras": {"key": ["x" * 1024] * 16}},
                {"descriptions": ["a"] * 17},
                {"actionIntent": marker},
            ):
                _wire(sock, _nav(wrong))
            sock.sendall(b'{"type":"nav","src":"aaos","active":true,"notification":{"text":"\\udfff"}}\n')
            sock.sendall(b'{"type":"nav","notification":"'+marker.encode()+b'\xff"}\n')
            _wire(sock, _nav({"text": marker * MAX_NAV_LINE_BYTES}))
            _wire(sock, {"type":"hello", "notification": {"text":marker}})
            _wire(sock, {"type":"state", "padding":marker * MAX_LINE_BYTES, "fields":{"gear":"D"}})
            # A valid small heartbeat proves all previous rows have drained.
            _wire(sock, {"type":"heartbeat","ts":19})
            assert _wait_until(lambda: not shared.snapshot().aaos_stale)
            assert shared.navigation_display().as_dict() == {"title": "First"}
            assert shared.snapshot().gear == ""
            _wire(sock, _nav({"title": "Next"}))
            assert _wait_until(lambda: shared.navigation_display().as_dict() == {"title":"Next"})
        assert marker not in caplog.text
        assert marker not in "".join(f.read_text() for f in tmp_path.rglob("*.jsonl"))


def test_frame_limits_include_newline_and_depend_on_type(nav_receiver):
    from aaos_bridge.receiver import MAX_LINE_BYTES, MAX_NAV_LINE_BYTES

    shared, _, port, _ = nav_receiver
    def padded(frame, size):
        raw = json.dumps(frame).encode()
        return raw + b" " * (size - len(raw) - 1) + b"\n"

    with socket.create_connection(("127.0.0.1", port)) as sock:
        sock.sendall(padded(_nav({"text": "At limit"}), MAX_NAV_LINE_BYTES))
        assert _wait_until(lambda: shared.navigation_display() is not None)
        sock.sendall(padded(_CLEAR, MAX_NAV_LINE_BYTES + 1))
        sock.sendall(padded({"type":"state","fields":{"gear":"R"}}, MAX_LINE_BYTES + 1))
        sock.sendall(padded({"type":"heartbeat", "ts":21}, MAX_LINE_BYTES))
        assert _wait_until(lambda: not shared.snapshot().aaos_stale)
        assert shared.navigation_display().as_dict() == {"text": "At limit"}
        assert shared.snapshot().gear == ""


def test_unchanged_notification_renews_its_timeout(nav_receiver):
    shared, _, port, _ = nav_receiver
    frame = _nav({"renderedTexts": ["Next street"]})
    with socket.create_connection(("127.0.0.1", port)) as sock:
        _wire(sock, frame)
        assert _wait_until(lambda: shared.navigation_display() is not None)
        time.sleep(0.55)
        _wire(sock, frame)
        time.sleep(0.65)
        assert shared.navigation_display().as_dict() == frame["notification"]
        assert _wait_until(lambda: shared.navigation_display() is None)


def test_navigation_extras_use_original_android_json_size(nav_receiver):
    shared, _, port, _ = nav_receiver
    # Android JSONObject.numberToString produces 3.125E-4. Python's shortest
    # JSON output uses 0.0003125, which is one character longer.
    entries = [f'"p{i}":"{"x" * 1024}"' for i in range(15)]
    prefix = '{"sensor":3.125E-4,' + ",".join(entries) + ',"tail":"'
    android_extras = prefix + "x" * (16 * 1024 - len(prefix) - 2) + '"}'
    assert len(android_extras) == 16384
    parsed = json.loads(android_extras)
    assert len(json.dumps(parsed, separators=(",", ":"))) == 16385
    with socket.create_connection(("127.0.0.1", port)) as sock:
        envelope = ('{"type":"nav","src":"aaos","ts":100,"active":true,'
                    '"notification":{"title":"size test","extras":')
        sock.sendall((envelope + android_extras + "}}\n").encode())
        assert _wait_until(lambda: shared.navigation_display() is not None)
        assert shared.navigation_display().as_dict()["extras"] == parsed
        # An extra space inside the extras object is a wire byte too.
        sock.sendall((envelope.replace("size test", "oversized") +
                      android_extras[:-1] + " }}}\n").encode())
        _wire(sock, {"type":"heartbeat","ts":21})
        assert _wait_until(lambda: not shared.snapshot().aaos_stale)
        assert shared.navigation_display().as_dict()["title"] == "size test"


def test_live_readings_reset_on_new_session_and_survive_a_same_session_timeout(receiver):
    shared, _, port, _ = receiver

    def known():
        data = shared.snapshot()
        return data.speed_known, data.range_known, data.gear_known, data.charge_power_known

    values = {"gear": "P", "range_m_aaos": 10000, "speed_display_aaos": 0, "battery_power_mw": 0}
    with socket.create_connection(("127.0.0.1", port), timeout=2) as sock:
        _wire(sock, {"type": "state", "fields": values})
        assert _wait_until(lambda: all(known()))
        _wire(sock, {"type": "hello"})
        assert _wait_until(lambda: not any(known()))
        assert shared.snapshot().gear == "P"  # last known indicator is preserved
        _wire(sock, {"type": "state", "fields": values})
        assert _wait_until(lambda: all(known()))
        assert _wait_until(lambda: shared.snapshot().aaos_stale)
        _wire(sock, {"type": "heartbeat"})
        assert _wait_until(lambda: not shared.snapshot().aaos_stale)
        # On this same connection, unchanged values are sent only once.
        assert all(known())
        _wire(sock, {"type": "hello"})
        assert _wait_until(lambda: not any(known()))
        _wire(sock, {"type": "state", "fields": {"gear": "D"}})
        assert _wait_until(lambda: shared.snapshot().gear_known)
        assert known() == (False, False, True, False)
