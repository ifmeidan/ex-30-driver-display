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
from typing import Optional

from config.settings import DEFAULT_PACK_WH
from shared.vehicle_data import SharedVehicleData
from aaos_bridge.clock_sync import ClockSyncer
from aaos_bridge.navigation_display import NavigationDisplay

logger = logging.getLogger("aaos_bridge")

# A new hello starts a fresh field subscription, independent of the previous session.
UNKNOWN_LIVE_FIELDS = dict(speed_known=False, range_known=False, gear_known=False, charge_power_known=False)

# Raw observations are scoped to one connection. The dashboard can hold its last
# known SoC during an outage without combining the old energy and a new capacity.
EMPTY_BATTERY_SESSION = dict(soc_aaos=None, nominal_pack_capacity_wh=None,
                             current_pack_capacity_wh=None, charge_port_connected=None,
                             charge_percent_limit_pct=None, charge_time_remaining_s=None)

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
WIRE_FIELDS = frozenset({
    "speed_aaos",
    "speed_display_aaos",
    "soc_aaos",
    "battery_power_mw",
    "range_m_aaos",
    "gear",
    "gear_selected",
    "parking_brake",
    "ignition_state",
    "charge_port_connected",
    "ambient_temp_aaos",
    "night_mode",
    "pack_capacity_wh",
    "current_pack_capacity_wh",
    "charge_time_remaining_s",
    "charge_percent_limit_pct",
})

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
        *,
        charge_time_in_minutes: bool = False,
    ) -> None:
        self._shared = shared
        self._host = host
        self._port = port
        self._log_dir = log_dir
        self._stale_after_s = stale_after_s
        self._fallback_pack_wh = _nonnegative_number(pack_capacity_wh) or DEFAULT_PACK_WH
        self._charge_time_scale_s = 60 if charge_time_in_minutes else 1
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
            self._resume_battery.clear()
            self._shared.update(**EMPTY_BATTERY_SESSION)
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
                    self._resume_battery.clear()
                    self._shared.update(**EMPTY_BATTERY_SESSION)
                    self._clear_nav()
            logger.info("disconnected: %s", addr)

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
            # Sync the wall-clock from `ts` before marking the session fresh so the freshness
            # timestamp is recorded against the (possibly just-corrected) clock.
            # Otherwise a 9h jump forward would make the very next stale-loop tick
            # mark the source stale immediately.
            self._clock_syncer.consider(msg.get("ts"))
            self._log_jsonl(msg)
            reset = EMPTY_BATTERY_SESSION if kind in ("hello", "goodbye") else {}
            if reset:
                self._resume_battery.clear()
            self._shared.update(aaos_stale=False, aaos_last_msg_ts=time.time(), **reset,
                                **(UNKNOWN_LIVE_FIELDS if kind == "hello" else {}))

            if kind == "state":
                self._apply_state(msg)
            elif kind == "hello":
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
            # heartbeat: nothing to do beyond freshness, already handled.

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

    def _apply_state(self, msg: dict) -> None:
        fields = msg.get("fields")
        if not isinstance(fields, dict):
            logger.warning("state without fields dict, dropping")
            return
        clean = {k: v for k, v in fields.items() if k in WIRE_FIELDS}
        unknown = set(fields) - WIRE_FIELDS
        if unknown:
            logger.warning("dropping unknown wire fields: %s", sorted(unknown))
        if self._resume_battery and clean.keys() & BATTERY_WIRE_FIELDS:
            # The same TCP connection delivers ordered changes. Its static or
            # on-change settings may never be resent after a silent interval.
            clean = self._resume_battery | clean
            self._resume_battery.clear()
        if clean:
            self._shared.update(**(clean | self._canonical_aliases(clean)))

    def _canonical_aliases(self, wire: dict) -> dict:
        """Map wire fields onto the OBD-shared canonical fields with unit
        conversion, so the UI sees a single source of truth when AAOS is
        fresh. Anything not covered here stays in the `_aaos` namespace only."""
        out: dict = {}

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
            # The EX30 reports whole minutes under this legacy wire key. Qt uses signed int seconds.
            raw = wire["charge_time_remaining_s"]
            out["charge_time_remaining_s"] = (
                raw * self._charge_time_scale_s
                if type(raw) is int and 0 < raw <= 2_147_483_647 // self._charge_time_scale_s else None
            )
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
                if self._last_power_ts is not None:
                    dt_h = (now - self._last_power_ts) / 3600.0
                    if power_kw > 0:
                        self._consumed_kwh += power_kw * dt_h
                    else:
                        self._regen_kwh += -power_kw * dt_h
                self._last_power_ts = now
                out["consumed_kwh"] = self._consumed_kwh
                out["regen_kwh"] = self._regen_kwh
        # `gear` already shares its name on the wire; the bare update(**clean)
        # call above writes it directly. Nothing to do here.
        return out

    # --- jsonl logger -----------------------------------------------------

    def _log_jsonl(self, msg: dict) -> None:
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
                if last and time.time() - last > self._stale_after_s:
                    if not self._shared.get("aaos_stale"):
                        if not self._resume_battery:
                            last_battery = self._shared.snapshot()
                            self._resume_battery = {
                                wire: value for wire, attr in BATTERY_SETTINGS.items()
                                if (value := getattr(last_battery, attr)) is not None
                            }
                        self._shared.update(aaos_stale=True, **EMPTY_BATTERY_SESSION)
                        self._clear_nav()
                        logger.info("AAOS source marked stale (>%.0fs idle)", self._stale_after_s)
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
    ap.add_argument("--charge-time-unit", choices=("seconds", "minutes"), default="seconds",
                    help="Unit reported by the head unit (standalone protocol default: seconds)")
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
        charge_time_in_minutes=args.charge_time_unit == "minutes",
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
