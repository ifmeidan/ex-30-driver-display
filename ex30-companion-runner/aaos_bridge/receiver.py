"""TCP receiver for the AAOS → Pi bridge.

Implements the Pi side of ex30-companion-aaos/pi_bridge/protocol.md:
- TCP server on 0.0.0.0:7878, one connection at a time (drops the previous
  on a new connect).
- Reads line-delimited JSON (4 KiB for telemetry, 192 KiB for navigation).
- For `state` frames, dispatches whitelisted wire fields into
  SharedVehicleData via update(**fields).
- Logs non-navigation telemetry to logs/aaos_bridge_YYYYMMDD.jsonl.
  Opt-in navigation presentation data only lives in memory.
- Marks the AAOS source stale (`aaos_stale=True`) after 15s without any
  message, matching the protocol's heartbeat contract.
"""

from __future__ import annotations

import json
import logging
import math
import os
import socket
import threading
import time
from datetime import datetime
from typing import Callable, Optional

from config.settings import DEFAULT_PACK_WH
from shared.vehicle_data import SharedVehicleData
from aaos_bridge.clock_sync import ClockSyncer
from aaos_bridge.navigation_display import NavigationDisplay
from aaos_bridge.telemetry import VEHICLE_FIELDS, trip_values, valid_field

logger = logging.getLogger("aaos_bridge")

# A new hello starts a fresh field subscription, independent of the previous session.
UNKNOWN_LIVE_FIELDS = dict(speed_known=False, range_known=False, gear_known=False, charge_power_known=False)

# Raw observations are scoped to one connection. The dashboard can hold its last
# known SoC during an outage without combining the old energy and a new capacity.
EMPTY_TRIP = dict(charge_state=None, distance_epoch=None, distance_seq=None,
                  distance_mm=None, distance_gaps=None)
EMPTY_SESSION = dict(soc_aaos=None, nominal_pack_capacity_wh=None,
                     current_pack_capacity_wh=None, charge_port_connected=None,
                     charge_percent_limit_pct=None, charge_time_remaining_s=None,
                     charge_current_limit_a=None, speed_ns=None, **EMPTY_TRIP)

# Only these four settings can survive a silence on the same ordered socket.
# An estimate of remaining time and a past energy sample must be read again.
BATTERY_SETTINGS = {
    "pack_capacity_wh": "nominal_pack_capacity_wh",
    "current_pack_capacity_wh": "current_pack_capacity_wh",
    "charge_port_connected": "charge_port_connected",
    "charge_percent_limit_pct": "charge_percent_limit_pct",
}
BATTERY_WIRE_FIELDS = BATTERY_SETTINGS.keys() | {"soc_aaos", "charge_time_remaining_s"}

# Whitelist of wire field names the protocol allows in `state.fields`. Anything
# outside this set is dropped with a warning — the Pi must not let a future
# schema bump silently set arbitrary attributes on VehicleData via setattr.
WIRE_FIELDS = frozenset(VEHICLE_FIELDS)

DEFAULT_PORT = 7878
MAX_LINE_BYTES = 4096
MAX_NAV_LINE_BYTES = 192 * 1024
STALE_AFTER_S = 15.0
ACCEPT_TIMEOUT_S = 1.0

# When AAOS provides a value, the receiver also writes the canonical
# OBD-shared field so existing UI bindings pick it up without per-widget
# branching. Per-source disambiguation (the `_aaos`-suffixed copy) stays
# available for divergence diagnostics. The poller-side suppression in
# `obd2.poller._push_to_shared` keeps OBD2 from clobbering these while
# AAOS is fresh. When AAOS goes stale, the suppression lifts — but only
# fields with an *active* OBD lane actually get fresh writes: today that
# is power_kw/throttle/regen/energy (from HV V×I, MEDIUM lane). speed,
# soc and ambient_temp have no active OBD lane (their PIDs are parked at
# PollGroup.NONE), so they hold their last value; the UI blanks the speed
# numeral on staleness instead.
AAOS_COVERED_OBD_FIELDS = frozenset({
    "speed", "soc", "ambient_temp", "gear",
    "power_kw", "throttle_pct", "regen_pct", "consumed_kwh", "regen_kwh",
})


def _display_settings(mask: object) -> dict[str, str]:
    """Only the two display choices can be changed. No arbitrary attributes."""
    if type(mask) is not int or not 0 <= mask <= 3:
        return {}
    return {"soc_source": "bms" if mask & 1 else "aaos",
            "consumption_source": "bms" if mask & 2 else "aaos"}


def _nonnegative_number(value: object) -> float | None:
    if type(value) not in (int, float):
        return None
    try:
        number = float(value)
    except OverflowError:
        return None
    return number if math.isfinite(number) and number >= 0 else None


class AaosBridgeReceiver:
    """Threaded TCP receiver. Call start()/stop() from the main thread."""

    def __init__(
        self,
        shared: SharedVehicleData,
        host: str = "0.0.0.0",
        port: int = DEFAULT_PORT,
        log_dir: str = "logs",
        stale_after_s: float = STALE_AFTER_S,
        pack_capacity_wh: float = DEFAULT_PACK_WH,
        clock_syncer: Optional[ClockSyncer] = None,
        nav_enabled: bool = False,
        nav_stale_after_s: Optional[float] = None,
        battery_snapshot: Optional[Callable[[], dict]] = None,
    ) -> None:
        self._shared = shared
        self._battery_snapshot = battery_snapshot
        self._last_ble: float | None = None
        self._last_tcp: float | None = None
        self._tcp_preferences: dict[str, str] = {}
        self._tcp_fields: dict = {}  # v1 on-change values for this socket only
        self._nav_only = False
        self._host = host
        self._port = port
        self._log_dir = log_dir
        self._stale_after_s = stale_after_s
        self._fallback_pack_wh = _nonnegative_number(pack_capacity_wh) or DEFAULT_PACK_WH
        self._resume_battery: dict = {}
        self._clock_syncer = clock_syncer if clock_syncer is not None else ClockSyncer()
        self._nav_enabled = nav_enabled
        self._nav_stale_after_s = stale_after_s if nav_stale_after_s is None else nav_stale_after_s
        self._nav_last_ts: float = 0.0
        # Receiver-local energy integration state for battery_power_mw.
        # Resets when the receiver instance is constructed; not persisted
        # across reboots — same scope as the OBD2 poller's counterpart.
        self._consumed_kwh: float = 0.0
        self._regen_kwh: float = 0.0
        self._last_power_ts: Optional[float] = None
        self._stop = threading.Event()
        self._serve_thread: Optional[threading.Thread] = None
        self._stale_thread: Optional[threading.Thread] = None
        self._conn_lock = threading.RLock()
        self._active: Optional[socket.socket] = None
        os.makedirs(self._log_dir, exist_ok=True)

    # --- lifecycle ---------------------------------------------------------

    def start(self) -> None:
        if self._serve_thread is not None:
            return
        self._serve_thread = threading.Thread(
            target=self._serve, name="aaos-bridge", daemon=True
        )
        self._stale_thread = threading.Thread(
            target=self._stale_loop, name="aaos-bridge-stale", daemon=True
        )
        self._serve_thread.start()
        self._stale_thread.start()

    def stop(self) -> None:
        self._stop.set()
        with self._conn_lock:
            conn = self._active
        if conn is not None:
            try:
                conn.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass

    # --- accept loop -------------------------------------------------------

    def _serve(self) -> None:
        try:
            srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            srv.bind((self._host, self._port))
            srv.listen(2)
            srv.settimeout(ACCEPT_TIMEOUT_S)
        except OSError:
            logger.exception("aaos_bridge: failed to bind %s:%d", self._host, self._port)
            return
        logger.info("listening on %s:%d", self._host, self._port)
        try:
            while not self._stop.is_set():
                try:
                    conn, addr = srv.accept()
                except socket.timeout:
                    continue
                except OSError:
                    logger.exception("accept failed")
                    continue
                # Establish ownership in accept order, before the handlers may race.
                self._activate_connection(conn, addr)
                threading.Thread(target=self._handle, args=(conn, addr), daemon=True).start()
        finally:
            try:
                srv.close()
            except OSError:
                pass

    # --- per-connection handler -------------------------------------------

    def _activate_connection(self, conn: socket.socket, addr) -> None:
        with self._conn_lock:
            prev = self._active
            self._active = conn
            # Wait for hello before assigning the telemetry channel. A Maps-only
            # TCP connection must never disturb an ongoing BLE session.
            self._last_tcp = None
            self._tcp_preferences.clear()
            self._tcp_fields.clear()
            self._nav_only = False
            self._resume_battery.clear()
            if self._last_ble is None:
                self._last_power_ts = None
                self._shared.update(**EMPTY_SESSION)
            self._clear_nav()
        if prev is not None:
            logger.info("dropping previous connection in favor of %s", addr)
            try:
                prev.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
        logger.info("connected: %s", addr)

    def _handle(self, conn: socket.socket, addr) -> None:
        try:
            stream = conn.makefile("rb")
            reply_started = False
            while not self._stop.is_set():
                raw = stream.readline(MAX_NAV_LINE_BYTES + 1)
                if not raw:
                    break
                with self._conn_lock:
                    if self._active is not conn:
                        break
                if len(raw) > MAX_NAV_LINE_BYTES:
                    logger.warning("oversized line (%d bytes), dropping", len(raw))
                    # Drain to next newline so we don't desync on the next call.
                    while raw and not raw.endswith(b"\n"):
                        raw = stream.readline(MAX_NAV_LINE_BYTES + 1)
                    continue
                self._process_line(raw, conn=conn)
                if (not reply_started and self._battery_snapshot is not None
                        and len(raw) <= MAX_LINE_BYTES and b'"battery_return"' in raw):
                    try:
                        hello = json.loads(raw)
                    except (ValueError, RecursionError):
                        continue
                    if (isinstance(hello, dict) and hello.get("type") == "hello"
                            and not hello.get("nav_only", False)
                            and hello.get("battery_return") == 1 and hello.get("schema_version") == 1):
                        reply_started = True
                        threading.Thread(target=self._send_battery, args=(conn,),
                                         name="battery-reply", daemon=True).start()
        except OSError as exc:
            logger.warning("connection error from %s: %s", addr, exc)
        finally:
            try:
                conn.close()
            except OSError:
                pass
            with self._conn_lock:
                if self._active is conn:
                    self._active = None
                    self._last_tcp = None
                    self._nav_only = False
                    self._resume_battery.clear()
                    if self._last_ble is None:
                        self._shared.update(aaos_source="none", **EMPTY_SESSION)
                    self._clear_nav()
            logger.info("disconnected: %s", addr)

    def _send_battery(self, conn: socket.socket) -> None:
        """The reader never waits on a slow display. Reply only on the negotiated socket."""
        while not self._stop.is_set():
            with self._conn_lock:
                if self._active is not conn or self._nav_only:
                    return
            try:
                frame = dict(type="battery", v=1, _trip=1, fields=self._battery_snapshot())
                payload = json.dumps(frame, separators=(",", ":"), allow_nan=False).encode()
                if len(payload) > 2048:
                    del frame["_trip"]
                    payload = json.dumps(frame, separators=(",", ":"), allow_nan=False).encode()
                if len(payload) <= 2048:
                    conn.sendall(payload + b"\n")
            except (OSError, ValueError, TypeError):
                return
            if self._stop.wait(1.0):
                return

    def receive_ble(self, fields: dict) -> None:
        """Authenticated complete snapshots only. TCP keeps priority for speed and Maps."""
        with self._conn_lock:
            if self._stop.is_set():
                return
            # A half-open Wi-Fi socket can linger after losing the hotspot.
            # Let BLE take over without closing that socket or changing radios.
            if (self._active is not None and self._last_tcp is not None
                    and time.monotonic() - self._last_tcp <= self._stale_after_s):
                return
            clean = {k: v for k, v in fields.items() if k in WIRE_FIELDS and valid_field(k, v)}
            if not clean:
                return
            now = time.monotonic()
            if self._last_ble is None or now - self._last_ble > 3:
                self._last_power_ts = None
                self._resume_battery.clear()
            self._last_ble = now
            update = self._full_update(clean, trip_values(fields.get("trip")))
            update.update(_display_settings(fields.get("display_prefs", 0)))
            self._shared.update(**update, aaos_stale=False, aaos_last_msg_ts=time.time(),
                                aaos_source="ble")

    def _full_update(self, clean: dict, trip: dict | None) -> dict:
        # A complete subscription withdraws missing samples, e.g. after a VHAL
        # permission change. Never combine new energy with the old capacity.
        for key in BATTERY_WIRE_FIELDS | {"charge_current_limit_a"}:
            clean.setdefault(key, None)
        clean.update(trip or dict(distance_source="odo", **EMPTY_TRIP))
        update = {"gear_selected": "", "ignition_state": "", "speed_aaos": 0.0,
                  "speed_display_aaos": 0.0, "speed_ns": None, "night_mode": False,
                  "parking_brake": False, **clean, **self._canonical_aliases(clean)}
        # SharedVehicleData marks present samples known. Override missing ones
        # in this same write. Drop the old range too, as the trip estimator
        # uses the numeric value directly when telemetry is fresh.
        for field, flag in (("gear", "gear_known"), ("speed", "speed_known"),
                            ("soc", "soc_known"), ("range_m_aaos", "range_known"),
                            ("charge_power_kw", "charge_power_known"),
                            ("ambient_temp", "ambient_temp_known")):
            if field not in update:
                update[flag] = False
        update.setdefault("range_m_aaos", 0.0)
        update.setdefault("gear", "")
        if "battery_power_mw" not in clean:
            self._last_power_ts = None
            update.update(battery_power_mw=0.0, power_kw=0.0, throttle_pct=0.0, regen_pct=0.0)
        return update

    # --- frame handling ---------------------------------------------------

    def _process_line(self, raw: bytes, conn: Optional[socket.socket] = None) -> None:
        if not raw or len(raw) > MAX_NAV_LINE_BYTES:
            return
        try:
            document = raw.decode("utf-8")
            msg = json.loads(document)
        except (ValueError, RecursionError):
            logger.warning("bad JSON line, dropping")
            return
        if not isinstance(msg, dict):
            logger.warning("non-object frame, dropping")
            return
        kind = msg.get("type")
        if kind == "nav":
            # Nav frames are strictly isolated from vehicle telemetry:
            # never touch clock_syncer, jsonl logging, or aaos_stale/last_msg_ts.
            if self._nav_enabled:
                self._apply_nav(msg, document, conn=conn)
            return
        if len(raw) > MAX_LINE_BYTES or "notification" in msg:
            return
        if kind not in ("hello", "state", "heartbeat", "goodbye"):
            logger.warning("unknown frame type, dropping")
            return
        with self._conn_lock:
            if conn is not None and self._active is not conn:
                return
            if kind == "hello" and msg.get("nav_only") is True:
                self._nav_only = True
                self._last_tcp = None
                self._clear_nav(conn)
                logger.info("Wi-Fi navigation only")
            if self._nav_only:
                # Keep the socket limited to navigation until the next connection.
                # No heartbeat, goodbye or stray state can refresh BLE telemetry.
                if kind == "goodbye":
                    self._clear_nav(conn)
                return
            if kind == "hello":
                self._last_tcp = None
                self._tcp_fields.clear()
                self._tcp_preferences = _display_settings(msg.get("display_prefs", 0))
                self._resume_battery.clear()
                self._clear_nav(conn)
                subs = msg.get("fields_subscribed")
                logger.info(
                    "hello v=%s schema=%s fields=%d",
                    msg.get("app_version"),
                    msg.get("schema_version"),
                    len(subs) if isinstance(subs, list) else -1,
                )
            elif kind == "goodbye":
                self._clear_nav(conn)
                logger.info("goodbye reason=%s", msg.get("reason"))
            if self._last_ble is not None and kind != "state":
                # Keep even an expired BLE owner until TCP actually supplies
                # vehicle data. A hello cannot renew BLE's three-second lease.
                if kind == "hello":
                    self._log_jsonl(msg)
                return
            if kind == "state":
                update = self._state_update(msg)
                if not update:
                    return
            elif kind == "hello":
                self._last_tcp = None
                update = dict(EMPTY_SESSION, aaos_source="tcp", **UNKNOWN_LIVE_FIELDS,
                              **self._tcp_preferences)
            elif kind == "goodbye":
                self._last_tcp = None
                self._resume_battery.clear()
                update = dict(EMPTY_SESSION, aaos_source="none")
            else:
                if self._last_tcp is not None:
                    self._last_tcp = time.monotonic()
                update = dict(aaos_source="tcp")
            # Sync the wall-clock from `ts` before marking the session fresh so the freshness
            # timestamp is recorded against the (possibly just-corrected) clock.
            # Otherwise a 9h jump forward would make the very next stale-loop tick
            # mark the source stale immediately.
            self._clock_syncer.consider(msg.get("ts"))
            self._log_jsonl(msg)
            # Publish ownership, freshness, readings and validity atomically.
            self._shared.update(aaos_stale=False, aaos_last_msg_ts=time.time(), **update)

    def _apply_nav(self, msg: dict, document: str, conn: Optional[socket.socket] = None) -> None:
        active = msg.get("active")
        if type(active) is not bool or msg.get("src") != "aaos":
            return
        if not active:
            if "notification" not in msg:
                self._clear_nav(conn)
            return
        display = NavigationDisplay.from_wire(msg.get("notification"), document)
        if display is None:
            return
        with self._conn_lock:
            if conn is not None and self._active is not conn:
                return
            self._nav_last_ts = time.monotonic()
            self._shared.replace_navigation_display(display)

    def _clear_nav(self, conn: Optional[socket.socket] = None) -> None:
        with self._conn_lock:
            if conn is not None and self._active is not conn:
                return
            self._nav_last_ts = 0.0
            self._shared.replace_navigation_display(None)

    def _state_update(self, msg: dict) -> dict:
        fields = msg.get("fields")
        if not isinstance(fields, dict):
            logger.warning("state without fields dict, dropping")
            return {}
        unknown = set(fields) - WIRE_FIELDS
        if unknown:
            logger.warning("dropping unknown wire fields: %s", sorted(unknown))
        clean = {k: v for k, v in fields.items() if k in WIRE_FIELDS and valid_field(k, v)}
        first = self._last_tcp is None
        resume = not first and self._last_ble is not None
        full = first or msg.get("full") is True
        prefs = _display_settings(msg.get("display_prefs"))
        self._tcp_preferences.update(prefs)
        for key in BATTERY_WIRE_FIELDS | {"charge_current_limit_a"}:
            if key in fields and key not in clean:
                self._tcp_fields.pop(key, None)
        if (full or resume) and not clean:
            if not first and not fields and msg.get("full") is True:
                # A seeded socket may withdraw its very last property. A
                # withdrawal can never take ownership or renew the BLE lease.
                self._tcp_fields.clear()
                if not resume:
                    self._shared.update(**self._full_update({}, None))
            return {}
        trip = trip_values(msg.get("trip"))
        if full:
            self._tcp_fields.clear()
        self._tcp_fields.update(clean)
        if resume and not full:
            # A paused TCP stream may return with just a speed delta. Restore
            # its own ordered fields, never a blend of two producers. A past
            # speed, power or time estimate must not revive on an unrelated delta.
            latched = {"gear", "gear_selected", "parking_brake", "ignition_state",
                       "night_mode", "ambient_temp_aaos", "soc_aaos", "range_m_aaos",
                       "charge_current_limit_a"} | BATTERY_SETTINGS.keys()
            clean = {k: v for k, v in self._tcp_fields.items() if k in latched} | clean
        if full or resume:
            self._last_ble = None
            self._last_power_ts = None
            self._resume_battery.clear()
            update = self._full_update(clean, trip)
            update.update(self._tcp_preferences)
        else:
            # Null/unavailable optionals withdraw just those readings, unlike
            # omitted keys in a delta, which remain valid on this connection.
            for key in BATTERY_WIRE_FIELDS | {"charge_current_limit_a"}:
                if key in fields:
                    clean.setdefault(key, None)
            update = self._delta_update(clean | (trip or {}))
            update.update(prefs)
            if not clean:
                if update and not self._shared.get("aaos_stale"):
                    self._shared.update(**update)
                return {}
        if "speed_aaos" in clean:
            ns = msg.get("speed_ns")
            update["speed_ns"] = ns if type(ns) is int and 0 < ns < 2**63 else None
        self._last_tcp = time.monotonic()
        update["aaos_source"] = "tcp"
        return update

    def _delta_update(self, clean: dict) -> dict:
        if self._resume_battery and clean.keys() & BATTERY_WIRE_FIELDS:
            # The same TCP connection delivers ordered changes. Its static or
            # on-change settings may never be resent after a silent interval.
            clean = self._resume_battery | clean
            self._resume_battery.clear()
        return clean | self._canonical_aliases(clean) if clean else {}

    def _canonical_aliases(self, wire: dict) -> dict:
        """Map wire fields onto the OBD-shared canonical fields with unit
        conversion, so the UI sees a single source of truth when AAOS is
        fresh. Anything not covered here stays in the `_aaos` namespace only."""
        out: dict = {}
        if wire.get("gear") == "UNKNOWN":
            out["gear_known"] = False

        if {"soc_aaos", "pack_capacity_wh", "current_pack_capacity_wh"}.intersection(wire):
            old = self._shared.snapshot()
            energy = old.soc_aaos
            nominal = old.nominal_pack_capacity_wh
            usable = old.current_pack_capacity_wh
            if "soc_aaos" in wire:
                energy = _nonnegative_number(wire["soc_aaos"])
                out["soc_aaos"] = energy
                if energy is None:
                    out["soc_known"] = False
            if "pack_capacity_wh" in wire:
                nominal = _nonnegative_number(wire["pack_capacity_wh"]) or None
                out["nominal_pack_capacity_wh"] = nominal
            if "current_pack_capacity_wh" in wire:
                usable = _nonnegative_number(wire["current_pack_capacity_wh"]) or None
                out["current_pack_capacity_wh"] = usable

            nominal_basis = nominal or self._fallback_pack_wh
            # Keep the nominal trip percentage paired with the nominal capacity
            # used to compute it until this session supplies a real energy sample.
            if energy is not None or old.nominal_soc_pct is None:
                out["pack_capacity_wh"] = nominal_basis
            elif "pack_capacity_wh" in wire:
                out["pack_capacity_wh"] = old.pack_capacity_wh
            if energy is not None:
                out["soc"] = min(100.0, energy / (usable or nominal_basis) * 100)
                # Trip baselines predating this feature use nominal capacity. A new
                # usable-capacity estimate must not look like energy used or charged.
                out["nominal_soc_pct"] = min(100.0, energy / nominal_basis * 100)

        if "charge_percent_limit_pct" in wire:
            limit = _nonnegative_number(wire["charge_percent_limit_pct"])
            out["charge_percent_limit_pct"] = limit if limit is not None and limit <= 100 else None
        if "charge_time_remaining_s" in wire:
            secs = wire["charge_time_remaining_s"]
            out["charge_time_remaining_s"] = secs if type(secs) is int and 0 < secs <= 2_147_483_647 else None
        if wire.get("charge_port_connected") is False:
            out["charge_time_remaining_s"] = None
        elif "charge_time_remaining_s" in out and "charge_port_connected" not in wire:
            # Unplug can arrive before a final callback from the old charge session.
            if self._shared.get("charge_port_connected") is False:
                out["charge_time_remaining_s"] = None

        # Speed: the displayed value comes ONLY from the dash-calibrated
        # `speed_display_aaos`, so the screen always matches the car's own
        # speedometer. A frame that omits it simply leaves the last shown
        # value in place until the next calibrated frame arrives.
        #
        # DO NOT add a fallback to raw `speed_aaos` here. Raw arrives at a
        # higher cadence than the calibrated copy, so mixing the two makes
        # the digits bounce between sources on every raw-only tick. This was
        # deliberately removed; the raw value stays in the `_aaos` namespace
        # for divergence diagnostics only and must never drive the display.
        display_ms = wire.get("speed_display_aaos")
        if display_ms is not None:
            try:
                out["speed"] = int(round(float(display_ms) * 3.6))
            except (TypeError, ValueError):
                pass

        if "ambient_temp_aaos" in wire:
            try:
                out["ambient_temp"] = float(wire["ambient_temp_aaos"])
            except (TypeError, ValueError):
                pass
        if "charge_port_connected" in wire:
            # Plug presence is the most reliable trigger for the charging UI.
            # Regen-while-driving (which shows as positive battery_power_mw)
            # does not flip the screen because the plug isn't connected.
            out["is_charging"] = bool(wire["charge_port_connected"])

        # battery_power_mw is signed per VHAL spec after AAOS-side flip:
        # positive = charging / regen, negative = discharging. Translate to
        # the Pi's existing convention (`power_kw` positive = draw) by
        # negating, then derive the throttle/regen gauge percentages and
        # integrate consumed / regen energy over the dt between frames.
        if "battery_power_mw" in wire:
            try:
                mw = float(wire["battery_power_mw"])
            except (TypeError, ValueError):
                mw = None
            if mw is not None:
                power_kw = -mw / 1_000_000.0  # +draw / -regen, matches OBD2
                out["power_kw"] = power_kw
                out["charge_power_kw"] = mw / 1_000_000.0  # kW, +charging on plug
                bar_max = 100.0  # mirrors obd2.poller.POWER_BAR_MAX_KW
                if power_kw > 0:
                    out["throttle_pct"] = min(power_kw / bar_max, 1.0)
                    out["regen_pct"] = 0.0
                else:
                    out["throttle_pct"] = 0.0
                    out["regen_pct"] = min(-power_kw / bar_max, 1.0)
                now = time.monotonic()
                if self._last_power_ts is not None and 0 <= now - self._last_power_ts <= 3:
                    dt_h = (now - self._last_power_ts) / 3600.0
                    if power_kw > 0:
                        self._consumed_kwh += power_kw * dt_h
                    elif power_kw < 0:
                        # Incoming grid energy is not recovered driving energy.
                        # On a delta, an omitted port/state still applies.
                        plugged = wire.get("charge_port_connected", self._shared.get("charge_port_connected"))
                        charge = wire.get("charge_state", self._shared.get("charge_state"))
                        if not plugged and charge != 1:
                            self._regen_kwh += -power_kw * dt_h
                self._last_power_ts = now
                out["consumed_kwh"] = self._consumed_kwh
                out["regen_kwh"] = self._regen_kwh
        # `gear` already shares its name on the wire; the bare update(**clean)
        # call above writes it directly. Nothing to do here.
        return out

    # --- jsonl logger -----------------------------------------------------

    def _log_jsonl(self, msg: dict) -> None:
        # Session tokens are only needed in memory for distance accounting.
        if "trip" in msg:
            msg = {k: v for k, v in msg.items() if k != "trip"}
        path = os.path.join(
            self._log_dir, f"aaos_bridge_{datetime.now().strftime('%Y%m%d')}.jsonl"
        )
        try:
            with open(path, "a", encoding="utf-8") as f:
                f.write(json.dumps(msg, separators=(",", ":")) + "\n")
        except OSError as exc:
            logger.warning("log write failed (%s): %s", path, exc)

    # --- staleness watchdog -----------------------------------------------

    def _stale_loop(self) -> None:
        while not self._stop.wait(0.2):
            with self._conn_lock:
                last = self._shared.get("aaos_last_msg_ts")
                expired = (time.monotonic() - self._last_ble > 3 if self._last_ble is not None
                           else last and time.time() - last > self._stale_after_s)
                if expired:
                    if not self._shared.get("aaos_stale"):
                        if not self._resume_battery:
                            last_battery = self._shared.snapshot()
                            self._resume_battery = {
                                wire: value for wire, attr in BATTERY_SETTINGS.items()
                                if (value := getattr(last_battery, attr)) is not None
                            }
                        self._shared.update(aaos_stale=True, aaos_source="none", **EMPTY_SESSION)
                        self._last_power_ts = None
                        if not self._nav_only:
                            self._clear_nav()
                        logger.info("AAOS source marked stale")
                if self._nav_last_ts > 0.0 and (time.monotonic() - self._nav_last_ts) > self._nav_stale_after_s:
                    self._clear_nav()


# --- standalone entry point (debug / dev) --------------------------------


def _main() -> int:
    import argparse

    ap = argparse.ArgumentParser(description="AAOS bridge receiver (standalone)")
    ap.add_argument("--host", default="0.0.0.0")
    ap.add_argument("--port", type=int, default=DEFAULT_PORT)
    ap.add_argument("--log-dir", default="logs")
    ap.add_argument("--aaos-nav", action="store_true", help="Enable experimental AAOS nav receiver (opt-in)")
    args = ap.parse_args()

    logging.basicConfig(
        level=logging.INFO,
        format="%(asctime)s [%(name)s] %(levelname)s: %(message)s",
    )
    shared = SharedVehicleData()
    rec = AaosBridgeReceiver(
        shared,
        host=args.host,
        port=args.port,
        log_dir=args.log_dir,
        nav_enabled=args.aaos_nav,
    )
    rec.start()
    try:
        while True:
            time.sleep(5)
            snap = shared.snapshot()
            logger.info(
                "snapshot stale=%s gear=%r speed_aaos=%.2f soc_aaos=%rWh",
                snap.aaos_stale, snap.gear, snap.speed_aaos, snap.soc_aaos,
            )
    except KeyboardInterrupt:
        logger.info("shutting down")
        rec.stop()
    return 0


if __name__ == "__main__":
    raise SystemExit(_main())
