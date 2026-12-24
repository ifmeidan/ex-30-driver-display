"""Opt-in Pi BLE peripheral. No changes to adapter, bonds or audio profiles."""

import argparse
import asyncio
from dataclasses import dataclass
import logging
import os
from pathlib import Path
import threading
from typing import Callable

from dbus_next import BusType, DBusError, Message, MessageType, PropertyAccess
from dbus_next.aio import MessageBus
from dbus_next.service import ServiceInterface, dbus_property, method

from .ble_protocol import (CHALLENGE_UUID, DATA_UUID, MAX_VALUE, MIN_MTU,
                           Exchange, generate_key, read_key)


log = logging.getLogger(__name__)
APP = "/com/ex30companion/battery"
SERVICE = APP + "/service0"
ADVERT = "/com/ex30companion/advert0"
GATT = "org.bluez.GattManager1"
ADV = "org.bluez.LEAdvertisingManager1"


@dataclass
class _Counters:
    """Interval totals on the GATT event loop. Never retain peers or payloads."""
    challenges: int = 0
    writes_ok: int = 0
    reads: int = 0
    rejected: int = 0
    mtu: int = 0

    def observe_mtu(self, options):
        mtu = options.get("mtu")
        if mtu is not None and mtu.signature == "q":
            self.mtu = mtu.value

    def report(self):
        log.info("TEST35_BLE challenges=%d writes_ok=%d reads=%d rejected=%d mtu=%d",
                 self.challenges, self.writes_ok, self.reads, self.rejected, self.mtu)
        self.challenges = self.writes_ok = self.reads = self.rejected = self.mtu = 0


class _BatteryService(ServiceInterface):
    def __init__(self, service_uuid):
        super().__init__("org.bluez.GattService1")
        self.service_uuid = service_uuid

    @dbus_property(access=PropertyAccess.READ)
    def UUID(self) -> 's':
        return self.service_uuid

    @dbus_property(access=PropertyAccess.READ)
    def Primary(self) -> 'b':
        return True


def _peer(options):
    # BlueZ supplies the remote Device1 object for server-side operations.
    device = options.get("device")
    if device is None or device.signature != "o":
        raise DBusError("org.bluez.Error.NotPermitted", "Missing remote device")
    return device.value


class _Value(ServiceInterface):
    def __init__(self, exchange, uuid, counters):
        super().__init__("org.bluez.GattCharacteristic1")
        self.exchange = exchange
        self.uuid = uuid
        self.counters = counters

    @dbus_property(access=PropertyAccess.READ)
    def UUID(self) -> 's':
        return self.uuid

    @dbus_property(access=PropertyAccess.READ)
    def Service(self) -> 'o':
        return SERVICE

    @dbus_property(access=PropertyAccess.READ)
    def Flags(self) -> 'as':
        return ["read"] if self.uuid == CHALLENGE_UUID else ["read", "write"]

    @method()
    def ReadValue(self, options: 'a{sv}') -> 'ay':
        if self.counters:
            self.counters.observe_mtu(options)
        device = _peer(options)
        offset = options["offset"].value if "offset" in options else 0
        if self.uuid == CHALLENGE_UUID:
            if offset:
                raise DBusError("org.bluez.Error.InvalidOffset", "Challenge is one read")
            challenge = self.exchange.challenge(device)
            if self.counters:
                self.counters.challenges += 1
            return challenge
        try:
            payload = self.exchange.read(device)
        except PermissionError:
            raise DBusError("org.bluez.Error.NotPermitted", "No valid exchange") from None
        if not 0 <= offset <= len(payload):
            raise DBusError("org.bluez.Error.InvalidOffset", "Offset exceeds frame")
        if self.counters and offset == 0:
            self.counters.reads += 1
        # BlueZ slices this to the connection MTU. Subsequent Read Blob calls
        # must return slices of precisely the same encrypted response.
        return payload[offset:]

    @method()
    def WriteValue(self, value: 'ay', options: 'a{sv}'):
        if self.counters:
            self.counters.observe_mtu(options)
        try:
            self._write(value, options)
        except DBusError:
            if self.counters:
                self.counters.rejected += 1
            raise
        if self.counters:
            self.counters.writes_ok += 1

    def _write(self, value, options):
        device = _peer(options)
        if (self.uuid != DATA_UUID or
                ("type" in options and options["type"].value != "request") or
                ("prepare-authorize" in options and options["prepare-authorize"].value)):
            raise DBusError("org.bluez.Error.NotPermitted", "Single write request required")
        if "offset" in options and options["offset"].value:
            raise DBusError("org.bluez.Error.InvalidOffset", "No fragmented writes")
        mtu = options["mtu"].value if "mtu" in options else MIN_MTU
        if mtu < MIN_MTU or len(value) > min(MAX_VALUE, mtu - 3):
            raise DBusError("org.bluez.Error.InvalidValueLength", "Frame exceeds negotiated MTU")
        try:
            self.exchange.write(device, value)
        except PermissionError:
            raise DBusError("org.bluez.Error.NotPermitted", "Rejected BLE exchange") from None
        except Exception as exc:
            log.warning("BLE telemetry unavailable (%s)", type(exc).__name__)
            raise DBusError("org.bluez.Error.Failed", "Telemetry unavailable") from None


class _Advertisement(ServiceInterface):
    def __init__(self, service_uuid, released):
        super().__init__("org.bluez.LEAdvertisement1")
        self.service_uuid = service_uuid
        self.released = released

    @dbus_property(access=PropertyAccess.READ)
    def Type(self) -> 's':
        return "peripheral"

    @dbus_property(access=PropertyAccess.READ)
    def ServiceUUIDs(self) -> 'as':
        return [self.service_uuid]

    @method()
    def Release(self):
        self.released.set()


async def _call(bus, path, interface, member, signature="", body=None,
                destination="org.bluez"):
    message = Message(destination=destination, path=path, interface=interface,
                      member=member, signature=signature, body=body or [])
    reply = await asyncio.wait_for(bus.call(message), timeout=12)
    if reply.message_type == MessageType.ERROR:
        raise DBusError(reply.error_name, member)
    return reply


async def _register(bus, exchange, released, counters=None):
    objects = await _call(bus, "/", "org.freedesktop.DBus.ObjectManager", "GetManagedObjects")
    adapter = next((path for path, services in objects.body[0].items()
                    if GATT in services and ADV in services
                    and services["org.bluez.Adapter1"]["Powered"].value), None)
    if adapter is None:
        raise RuntimeError("No active GATT + LE advertising adapter")
    # dbus-next serves GetManagedObjects automatically for the subtree at APP.
    # The advertisement must be outside that subtree.
    bus.export(SERVICE, _BatteryService(exchange.uuid))
    bus.export(SERVICE + "/char0", _Value(exchange, CHALLENGE_UUID, counters))
    bus.export(SERVICE + "/char1", _Value(exchange, DATA_UUID, counters))
    bus.export(ADVERT, _Advertisement(exchange.uuid, released))
    await _call(bus, adapter, GATT, "RegisterApplication", "oa{sv}", [APP, {}])
    reply = await _call(bus, adapter, ADV, "RegisterAdvertisement", "oa{sv}", [ADVERT, {}])
    return reply.sender


class BleServer:
    """Run a dedicated system-bus connection without blocking the display."""

    def __init__(self, key_path: str, on_fields: Callable[[dict], None],
                 snapshot: Callable[[], dict]):
        self._key = read_key(Path(key_path).expanduser())
        self._on_fields = on_fields
        self._snapshot = snapshot
        self._stop = threading.Event()
        self._thread = None
        self._loop = None
        self._task = None

    def start(self):
        if self._thread is None and not self._stop.is_set():
            self._thread = threading.Thread(target=self._run, daemon=True, name="battery-ble")
            self._thread.start()

    def stop(self):
        self._stop.set()
        if self._thread and self._thread.is_alive():
            if self._loop and self._task:
                try:
                    self._loop.call_soon_threadsafe(self._task.cancel)
                except RuntimeError:
                    pass  # loop already closed
            if self._thread is not threading.current_thread():
                self._thread.join(timeout=2)

    def _run(self):
        try:
            asyncio.run(self._serve())
        except asyncio.CancelledError:
            pass

    async def _serve(self):
        self._loop = asyncio.get_running_loop()
        self._task = asyncio.current_task()
        while not self._stop.is_set():
            bus = None
            try:
                bus = await asyncio.wait_for(MessageBus(bus_type=BusType.SYSTEM).connect(), 10)
                released = asyncio.Event()
                exchange = Exchange(self._key, self._on_fields, self._snapshot)
                counters = _Counters() if os.environ.get("EX30_TEST35") == "1" else None
                owner = await _register(bus, exchange, released, counters)
                log.info("BLE battery service advertising")
                next_owner_check = self._loop.time() + 15
                while not released.is_set() and not self._stop.is_set():
                    try:
                        await asyncio.wait_for(released.wait(), timeout=5 if counters else 15)
                    except asyncio.TimeoutError:
                        if counters:
                            counters.report()
                            if self._loop.time() < next_owner_check:
                                continue
                            next_owner_check = self._loop.time() + 15
                        # Re-register if bluetoothd restarted independently of D-Bus.
                        reply = await _call(
                            bus, "/org/freedesktop/DBus", "org.freedesktop.DBus",
                            "GetNameOwner", "s", ["org.bluez"], destination="org.freedesktop.DBus",
                        )
                        if reply.body[0] != owner:
                            break
            except Exception as exc:
                reason = exc.type if isinstance(exc, DBusError) else type(exc).__name__
                log.warning("BLE battery service unavailable (%s), retry in 15 s", reason)
            finally:
                # BlueZ removes our application and advertisement on bus exit.
                # Never stop the adapter or disconnect any Bluetooth device.
                if bus is not None:
                    bus.disconnect()
            await asyncio.sleep(15)


def main():
    parser = argparse.ArgumentParser(description="Create a private Companion BLE key once")
    parser.add_argument("--init", type=Path, required=True, metavar="FILE")
    args = parser.parse_args()
    try:
        key = generate_key(args.init.expanduser())
    except FileExistsError:
        parser.error("Key file already exists. Use the existing key or a new path.")
    print("Enter this private key in Companion while parked. Do not share it.")
    print(key)


if __name__ == "__main__":
    main()
