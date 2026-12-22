"""An opt-in, read-only EX30 experiment. Never publishes to VehicleData.

The existing poller is the sole serial-port owner. It forwards its three
battery replies and grants at most one extra read after each normal cycle.
The experimental interpretations of 4801 and 4803 deliberately live here,
separate from the production gauge and energy integrators.
"""

from __future__ import annotations

import json
import logging
import math
import os
import re
import threading
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Callable

from obd2.pids import BECM, ECU_F
from obd2.protocol import ELMProtocol
from shared.vehicle_data import SharedVehicleData, VehicleData

logger = logging.getLogger(__name__)

_BASE = {"4801", "4802", "491B"}
# Alternate voltage with one item from this fixed list. Nothing on the
# network or in the log can supply an ECU, DID, or adapter command.
_MOTOR = ("E303", "E304", "E306")
_EXTRA = ("4945", "496D", "ATRV", "4907", "4908", "4804", *_MOTOR,
          "495E", "495F", "496A", "497C", "49A1", "4B2C", "EE83", "EE13", "EE14")
_INTERVAL = 0.5
_TTL = {"4801": 4.0, "4802": 3.0, "4803": 3.0, "491B": 20.0}
_MAX_LOG_BYTES = 2 * 1024 * 1024


@dataclass(frozen=True)
class _Sample:
    at: float
    data: bytes


def _payload(raw: str, did: str) -> bytes | None:
    """Accept a single positive UDS response or numbered ATH0 ELM frames."""
    if len(raw) > 1024:
        return None
    lines = raw.upper().replace(" ", "").strip().splitlines()
    lines = [line for line in lines if line]
    if not lines:
        return None
    if len(lines) == 1:
        message = lines[0]
    else:
        if not re.fullmatch(r"[0-9A-F]{3}", lines[0]):
            return None
        size = int(lines[0], 16)
        frames = lines[1:]
        if any(not line.startswith(f"{i % 16:X}:") for i, line in enumerate(frames)):
            return None
        message = "".join(line[2:] for line in frames)
        if len(message) != size * 2:
            return None
    if not re.fullmatch(rf"62{did}(?:[0-9A-F]{{2}})+", message):
        return None
    return bytes.fromhex(message[6:])


def _fresh(s: VehicleData) -> bool:
    return (not s.aaos_stale and s.aaos_last_msg_ts > 0
            and 0 <= time.time() - s.aaos_last_msg_ts < 8)


def _park_checks(s: VehicleData) -> dict[str, bool]:
    return {
        "aaos_fresh": _fresh(s),
        "park_gear": bool(s.gear_known and s.gear == "P"
                          and s.gear_selected in ("", "P", "UNKNOWN")),
        "zero_speed": bool(s.speed_known and s.speed == 0
                           and s.speed_display_aaos == 0 and s.speed_aaos == 0),
        "awake": s.ignition_state not in ("LOCK", "OFF", "ACC") or s.charge_port_connected is True,
    }


def parked_for_lab(s: VehicleData) -> bool:
    return all(_park_checks(s).values())


def _decode(samples: dict[str, _Sample]) -> dict[str, int | float | str]:
    # Raw DID keys hold only the data bytes, never the UDS header.
    out: dict[str, int | float | str] = {
        k: v.data[:12].hex().upper() for k, v in samples.items() if k != "ATRV"
    }

    def word(did: str, size: int = 2) -> int | None:
        sample = samples.get(did)
        if sample and len(sample.data) == size:
            return int.from_bytes(sample.data, "big")
        return None

    soc = word("4801")
    if soc is not None and soc <= 50000:
        out["bms_soc"] = soc / 500
    amps = word("4802")
    if amps is not None and 6384 <= amps <= 26384:
        out["amps"] = (amps - 16384) / 10
    volts = word("4803")
    if volts is not None and 20000 <= volts <= 55000:
        out["volts"] = volts / 100
    if (volts is not None and amps is not None and "volts" in out and "amps" in out
            and abs(samples["4802"].at - samples["4803"].at) <= 1.25):
        out["kw"] = round((volts / 100) * ((amps - 16384) / 10) / 1000, 4)

    avg = word("491B")
    if avg is not None and avg <= 16000:
        out["avg_c"] = round(avg / 100 - 50, 2)
    peak = word("4945", 3)
    if peak is not None and peak >> 16 != 255 and (peak & 0xffff) <= 16000:
        out["max_c"] = round((peak & 0xffff) / 100 - 50, 2)
        out["sensor"] = peak >> 16
    soh = word("496D", 4)
    if soh is not None and 0 < soh <= 10000:
        out["soh"] = soh / 100
    aux = word("ATRV")
    if aux is not None:
        out["aux_v"] = aux / 100
    coolant = word("4804", 1)
    if coolant is not None and coolant <= 190:
        out["coolant_c"] = coolant - 50

    high, low = word("4907", 3), word("4908", 3)
    if (high is not None and low is not None
            and 0 <= samples["4908"].at - samples["4907"].at <= 3
            and max(high >> 16, low >> 16) < 255):
        hi_mv, lo_mv = high & 0xffff, low & 0xffff
        if 1500 <= lo_mv <= hi_mv <= 4800:
            out.update(cell_hi=hi_mv / 1000, cell_lo=lo_mv / 1000,
                       hi_id=high >> 16, lo_id=low >> 16, delta_mv=hi_mv - lo_mv)
    return out


class BatteryLab:
    """Single poller writer and any number of snapshot readers."""

    def __init__(self, log_path: Path | None = Path("logs/battery_lab.jsonl")):
        self._lock = threading.Lock()
        self._samples: dict[str, _Sample] = {}
        self._log_path = log_path
        self._log_checks = os.environ.get("EX30_TEST35") == "1"
        self._next_log = self._next_read = 0.0
        self._slot = 0

    def clear(self) -> None:
        """Called after the polling thread stops, including on standby."""
        with self._lock:
            self._samples.clear()
        self._slot = 0

    def _recent(self, now: float) -> dict[str, _Sample]:
        with self._lock:
            return {did: s for did, s in self._samples.items()
                    if 0 <= now - s.at <= _TTL.get(did, 45.0)}

    def snapshot(self) -> dict[str, int | float | str]:
        return _decode(self._recent(time.monotonic()))

    def _leave_park(self) -> None:
        with self._lock:
            for did in self._samples.keys() - _BASE:
                del self._samples[did]
        self._slot = 0

    def observe(self, command: str, raw: str) -> None:
        """Mirror existing BECM responses even while driving. Empty means failed."""
        if command.startswith("22") and command[2:] in _BASE:
            self._store(command[2:], raw)

    def _store(self, did: str, raw: str) -> bool:
        if did == "ATRV":
            match = re.fullmatch(r"(\d{1,2}\.\d{1,2})\s*V", raw.strip(), re.I)
            v = float(match[1]) if match else 0.0
            data = round(v * 100).to_bytes(2, "big") if 6 <= v <= 16 else None
        else:
            data = _payload(raw, did)
        with self._lock:
            if did == "4907":
                # Never combine the first half of this pass with an older low.
                self._samples.pop("4908", None)
            if data is None:
                self._samples.pop(did, None)
                return False
            self._samples[did] = _Sample(time.monotonic(), data)
        return True

    def after_cycle(self, protocol: ELMProtocol, shared: SharedVehicleData,
                    running: Callable[[], bool]) -> None:
        now = time.monotonic()
        s = shared.snapshot()
        attempted = None
        success = False
        if not parked_for_lab(s):
            self._leave_park()
        elif now >= self._next_read and running() and "amps" in self.snapshot():
            attempted = "4803" if self._slot % 2 == 0 else _EXTRA[self._slot // 2]
            self._slot = (self._slot + 1) % (2 * len(_EXTRA))
            self._next_read = now + _INTERVAL
            ecu = None if attempted == "ATRV" else ECU_F if attempted in _MOTOR else BECM
            command = "ATRV" if ecu is None else "22" + attempted
            raw = ""
            try:
                # Recheck after switching headers, which can block on serial I/O.
                if protocol.switch_ecu(ecu) and running() and parked_for_lab(shared.snapshot()):
                    self._next_read = time.monotonic() + _INTERVAL
                    response, ok = protocol.query_raw_logged(command)
                    if ok:
                        raw = response
            except Exception:
                logger.warning("Lab read failed for %s", attempted, exc_info=True)
            # No adapter health stamps, production callbacks or shared writes.
            s = shared.snapshot()
            if not running() or not parked_for_lab(s):
                self._leave_park()
                return
            success = self._store(attempted, raw)
        if attempted or now >= self._next_log:
            self._next_log = now + 1.0
            self._log(s, attempted, success)

    def _log(self, s: VehicleData, attempted: str | None, success: bool) -> None:
        path = self._log_path
        if path is None:
            return
        now = time.monotonic()
        recent = self._recent(now)
        row = {"unix_ms": round(time.time() * 1000), "mono_ms": round(now * 1000),
               "values": _decode(recent),
               "age_ms": {did: round((now - v.at) * 1000) for did, v in recent.items()}}
        if attempted:
            row.update(read=attempted, ok=success)
            if attempted != "ATRV" and attempted in recent:
                # Preserve the full response of a long module array locally.
                row["payload_hex"] = recent[attempted].data.hex().upper()
        checks = _park_checks(s)
        if self._log_checks:
            row["checks"] = dict(checks, current_ok="amps" in row["values"])
            row["source"] = (s.aaos_source if checks["aaos_fresh"]
                             and s.aaos_source in ("tcp", "ble") else "none")
        if checks["aaos_fresh"]:
            # Derive reference SoC from live AAOS Wh only, never the display
            # fallback or the production OBD power estimate.
            aaos = {"remaining_wh": s.soc_aaos, "nominal_wh": s.nominal_pack_capacity_wh,
                    "usable_wh": s.current_pack_capacity_wh,
                    "kw": -s.battery_power_mw / 1e6 if s.charge_power_known else None}
            capacity = s.current_pack_capacity_wh or s.nominal_pack_capacity_wh
            if capacity and capacity > 0 and s.soc_aaos is not None:
                aaos["soc_pct"] = round(100 * s.soc_aaos / capacity, 3)
            row["aaos"] = {k: v for k, v in aaos.items() if v is not None and math.isfinite(v)}
            row["parked"] = all(checks.values())
            row["plugged"] = s.charge_port_connected
        try:
            line = (json.dumps(row, separators=(",", ":"), allow_nan=False) + "\n").encode()
            path.parent.mkdir(parents=True, exist_ok=True)
            if path.exists() and path.stat().st_size + len(line) > _MAX_LOG_BYTES:
                path.replace(path.with_name(path.name + ".1"))
            with path.open("ab") as stream:
                stream.write(line)
        except OSError:
            logger.warning("Battery lab logging disabled after write failure", exc_info=True)
            self._log_path = None
