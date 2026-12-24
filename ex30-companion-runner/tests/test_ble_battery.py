"""Offline protocol, D-Bus registration and GATT calls, without a Bluetooth adapter."""

import asyncio
import json
from types import SimpleNamespace
import zlib

import pytest

pytest.importorskip("dbus_next")
pytest.importorskip("cryptography")
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from dbus_next import DBusError, MessageType, Variant
from dbus_next.service import ServiceInterface

from aaos_bridge import ble_protocol as wire
from aaos_bridge import ble_server as ble

KEY = bytes(range(16))
DEVICE = "/org/bluez/hci0/dev_00_01_02_03_04_05"


def request(token, payload=b'[1.0,1.1,123.0]'):
    nonce = bytes(range(32, 44))
    return nonce + AESGCM(KEY).encrypt(nonce, payload, b"A" + token)


def unpack(reply, token, packet):
    payload = AESGCM(KEY).decrypt(reply[:12], reply[12:], b"P" + token + packet[:12])
    return json.loads(zlib.decompress(payload))


def test_cross_platform_vector(monkeypatch):
    received = []
    session = wire.Exchange(KEY, received.append, lambda: {"avg_c": 20.5})
    assert session.uuid == "c03d5541-07f2-a6ee-fa0d-c0b8f6566550"
    nonces = iter([bytes(range(16, 32)), bytes(range(44, 56))])
    monkeypatch.setattr(wire.secrets, "token_bytes", lambda n: next(nonces))
    packet = request(session.challenge(DEVICE))
    assert packet.hex() == ("202122232425262728292a2b9bc43c94aac157389779bde7"
                            "5fffc9d78fdc6811af99c8d83ce814709b7ea0")
    session.write(DEVICE, packet)
    assert session.read(DEVICE).hex() == (
        "2c2d2e2f30313233343536378a697f998872e10ae353c0e51dc9dadc01ff08ec"
        "271c7fa83df752780c47143e60fd858f7c6159c75fb2d531fd693c34")
    assert received == [{"speed_aaos": 1.0, "speed_display_aaos": 1.1, "soc_aaos": 123.0}]


def test_one_shot_expiry_and_device_isolation(monkeypatch):
    calls = []
    session = wire.Exchange(KEY, calls.append, dict)
    monkeypatch.setattr(wire.time, "monotonic", lambda: 123)
    packet = request(session.challenge("a"))
    session.challenge("b")
    with pytest.raises(PermissionError):
        session.write("b", packet)
    with pytest.raises(PermissionError):
        session.read("b")
    session.write("a", packet)
    with pytest.raises(PermissionError):
        session.write("a", packet)
    assert len(calls) == 1
    token = session.challenge("c")
    monkeypatch.setattr(wire.time, "monotonic", lambda: 134)
    with pytest.raises(PermissionError):
        session.read("a")
    with pytest.raises(PermissionError):
        session.write("c", request(token))
    for idx in range(wire.MAX_PEERS + 1):
        session.challenge(str(idx))
    assert len(session._peers) == wire.MAX_PEERS


@pytest.mark.parametrize("raw", [
    b'[true]', b'[1e500]', b'[NaN]', b'{}', b'[null,null,null,null,null,"X"]',
    b'[1,2,3,4,5,"P","P",1]', b'[1,2,3,4,5,"D","R",true,"unknown"]',
    b'[' + b'0,' * 17 + b'0]', b'not json',
])
def test_invalid_fields_never_propagate(raw):
    session = wire.Exchange(KEY, pytest.fail, dict)
    with pytest.raises(PermissionError):
        session.write(DEVICE, request(session.challenge(DEVICE), raw))


def test_key_creation_and_permissions(tmp_path):
    path = tmp_path / "display" / "ble"
    assert wire.generate_key(path) == wire.read_key(path).hex()
    assert path.stat().st_mode & 0o777 == 0o600
    with pytest.raises(FileExistsError):
        wire.generate_key(path)
    path.chmod(0o644)
    with pytest.raises(PermissionError):
        wire.read_key(path)


class FakeBus:
    def __init__(self):
        self.exports = {}
        self.calls = []

    async def call(self, message):
        self.calls.append((message.member, message.path, message.body))
        services = {"org.bluez.Adapter1": {"Powered": Variant("b", True)},
                    ble.GATT: {}, ble.ADV: {}}
        return SimpleNamespace(message_type=MessageType.METHOD_RETURN, sender=":1.42",
                               body=[{"/org/bluez/hci0": services}])

    def export(self, path, iface):
        self.exports[path] = iface


def invoke(iface, name, *args):
    # dbus-next dispatches the original function stored on each decorated method.
    fn = next(m.fn for m in ServiceInterface._get_methods(iface) if m.name == name)
    return fn(iface, *args)


def test_register_and_gatt_transcript():
    output = {"avg_c": 30.25, "volts": 383.4}
    output.update({f"{i:04X}": wire.secrets.token_hex(12) for i in range(72)})
    received = []
    exchange = wire.Exchange(KEY, received.append, lambda: output)
    bus = FakeBus()
    asyncio.run(ble._register(bus, exchange, asyncio.Event()))
    assert bus.calls == [
        ("GetManagedObjects", "/", []),
        ("RegisterApplication", "/org/bluez/hci0", [ble.APP, {}]),
        ("RegisterAdvertisement", "/org/bluez/hci0", [ble.ADVERT, {}]),
    ]
    assert bus.exports[ble.ADVERT].ServiceUUIDs == [exchange.uuid]
    challenge = bus.exports[ble.SERVICE + "/char0"]
    data = bus.exports[ble.SERVICE + "/char1"]
    assert challenge.Flags == ["read"]
    assert data.Flags == ["read", "write"]
    assert {m.name: (m.in_signature, m.out_signature) for m in data.introspect().methods} == {
        "ReadValue": ("a{sv}", "ay"), "WriteValue": ("aya{sv}", "")}
    opts = {"device": Variant("o", DEVICE), "mtu": Variant("q", 247)}
    with pytest.raises(DBusError):
        invoke(data, "ReadValue", opts)
    token = invoke(challenge, "ReadValue", opts)
    values = [0, 0, 21012, -3000, None, "P", "P", True, "ON", False, -4.9,
              False, 66000, 64100, 123, 80.0, 32.0]
    packet = request(token, json.dumps(values).encode())
    with pytest.raises(DBusError):
        invoke(data, "WriteValue", packet, dict(opts, mtu=Variant("q", 23)))
    invoke(data, "WriteValue", packet, opts)
    reply = invoke(data, "ReadValue", opts)
    assert 246 < len(reply) <= 512
    assert invoke(data, "ReadValue", dict(opts, offset=Variant("q", 246))) == reply[246:]
    with pytest.raises(DBusError):
        invoke(data, "ReadValue", dict(opts, offset=Variant("q", 513)))
    actual = unpack(reply, token, packet)
    assert (actual["avg_c"], actual["volts"]) == (30.25, 383.4)
    assert len(actual) < len(output)
    assert received == [{k: v for k, v in zip(wire.FIELDS, values) if v is not None}]
    assert received[0]["charge_current_limit_a"] == 32.0
    invoke(challenge, "ReadValue", opts)
    with pytest.raises(DBusError):
        invoke(data, "ReadValue", opts)
    with pytest.raises(DBusError):
        invoke(data, "WriteValue", packet, opts)
    assert len(received) == 1


@pytest.mark.parametrize("mode", [None, "0", "1"])
def test_server_shutdown_only_closes_its_dbus_connection(tmp_path, monkeypatch, mode):
    import threading

    if mode is None:
        monkeypatch.delenv("EX30_TEST35", raising=False)
    else:
        monkeypatch.setenv("EX30_TEST35", mode)
    registered, closed = threading.Event(), threading.Event()
    calls = []
    reporting = []

    class ConnectedBus(FakeBus):
        async def connect(self):
            return self

        async def call(self, message):
            result = await super().call(message)
            calls.append(message.member)
            if message.member == "RegisterAdvertisement":
                reporting.append(self.exports[ble.SERVICE + "/char1"].counters is not None)
                registered.set()
            return result

        def disconnect(self):
            closed.set()

    monkeypatch.setattr(ble, "MessageBus", lambda bus_type: ConnectedBus())
    key = tmp_path / "key"
    wire.generate_key(key)
    service = ble.BleServer(str(key), pytest.fail, dict)
    try:
        service.start()
        service.start()
        assert registered.wait(2)
    finally:
        service.stop()
        service.stop()
    assert reporting == [mode == "1"]
    assert closed.is_set()
    assert not service._thread.is_alive()
    assert calls == ["GetManagedObjects", "RegisterApplication", "RegisterAdvertisement"]


def test_interval_counts_are_numeric_and_reset_even_while_idle(caplog):
    caplog.set_level("INFO", logger=ble.__name__)
    bus = FakeBus()
    counts = ble._Counters()
    exchange = wire.Exchange(KEY, lambda fields: None, dict)
    asyncio.run(ble._register(bus, exchange, asyncio.Event(), counts))
    challenge = bus.exports[ble.SERVICE + "/char0"]
    data = bus.exports[ble.SERVICE + "/char1"]
    opts = {"device": Variant("o", DEVICE)}
    packet = request(invoke(challenge, "ReadValue", opts))
    with pytest.raises(DBusError):
        invoke(data, "WriteValue", packet, dict(opts, mtu=Variant("q", 23)))
    invoke(data, "WriteValue", packet, dict(opts, mtu=Variant("q", 247)))
    invoke(data, "ReadValue", opts)
    invoke(data, "ReadValue", dict(opts, offset=Variant("q", 1)))
    with pytest.raises(DBusError):
        invoke(data, "WriteValue", packet, opts)  # replay
    counts.report()
    counts.report()
    invoke(challenge, "ReadValue", opts)
    counts.report()
    assert caplog.messages == [
        "TEST35_BLE challenges=1 writes_ok=1 reads=1 rejected=2 mtu=247",
        "TEST35_BLE challenges=0 writes_ok=0 reads=0 rejected=0 mtu=0",
        "TEST35_BLE challenges=1 writes_ok=0 reads=0 rejected=0 mtu=0",
    ]


@pytest.mark.parametrize("mask", [0, 1, 2, 3])
def test_preferences_are_an_optional_last_ble_field(mask):
    payload = json.dumps([0] + [None] * 16 + [mask]).encode()
    assert wire._decode_fields(payload) == {"speed_aaos": 0, "display_prefs": mask}


@pytest.mark.parametrize("mask", [-1, 4, False, 1.0, "bms", {}])
def test_reject_bad_display_preferences(mask):
    with pytest.raises(ValueError):
        wire._decode_fields(json.dumps([None] * 17 + [mask]).encode())


def test_legacy_poll_advertises_trip_before_first_extended_poll():
    received = []
    snapshot = {"avg_c": 15}
    exchange = wire.Exchange(KEY, received.append, lambda: snapshot)
    trip = [1, 4, 734, 128, 90070, 0]
    for tail in ([], [0], [0, trip]):
        token = exchange.challenge(DEVICE)
        packet = request(token, json.dumps([0] + [None] * 16 + tail).encode())
        exchange.write(DEVICE, packet)
        assert unpack(exchange.read(DEVICE), token, packet) == {"avg_c": 15, "_trip": 1}
    assert snapshot == {"avg_c": 15}
    assert received == [{"speed_aaos": 0}, {"speed_aaos": 0, "display_prefs": 0},
                        {"speed_aaos": 0, "display_prefs": 0, "trip": trip}]


def test_trip_flag_cannot_crowd_out_a_full_legacy_snapshot():
    snapshot = {"x": "a" * 2040}
    assert json.loads(zlib.decompress(wire._compress(snapshot))) == snapshot


@pytest.mark.parametrize("trip", [
    None, [], [1] * 5, [1] * 7, [1, 5, 1, 2, 3, 4], [True, None, 1, 2, 3, 4],
    [1, 4, 0, 0, 0, 0], [1, 4, 1, None, 3, 4], [1, 4, 1, 2, -1, 4],
    [1, 4, 1, 2, 3, 2**31], [0, False, 1, 2, 3, 4], [0, 0, 1, 2, 3., 4],
])
def test_reject_bad_trip_extension(trip):
    with pytest.raises(ValueError):
        wire._decode_fields(json.dumps([None] * 17 + [0, trip]).encode())


def test_active_display_summary_does_not_copy_other_metrics():
    from aaos_bridge.telemetry import active_sources
    assert active_sources({}, "offline") == [0, 0, 0, 0]
    assert active_sources(dict(soc_active="bms", consumption_active="aaos", distance_active="precise",
                               private="unused"), "ble") == [2, 1, 2, 2]
