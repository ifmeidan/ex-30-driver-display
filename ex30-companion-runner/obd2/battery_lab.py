"""Read-only dashboard measurements and bounded local diagnostics.

The poller mirrors the normal lane's BMS replies. While the vehicle is
parked, it also grants at most one optional read after a normal cycle.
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

from obd2.pids import BECM, pack_current, pack_soc, pack_voltage
from obd2.protocol import ELMProtocol
from shared.vehicle_data import BMS_MAX_GAP_S, BMS_MAX_SKEW_S, SharedVehicleData, VehicleData

logger = logging.getLogger(__name__)

_BASE = {"4801", "4802", "4803", "491B"}
# The two cell extrema must be read in order within one round.
_EXTRA = ("4945", "496D", "ATRV", "4907", "4908", "4804")
_INTERVAL = 0.5
_TTL = {"4801": BMS_MAX_GAP_S, "4802": 3.0, "4803": 3.0, "491B": 20.0}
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

    soc = pack_soc(word("4801"))
    if soc is not None:
        out["bms_soc"] = soc
    amps = pack_current(word("4802"))
    if amps is not None:
        out["amps"] = amps
    volts = pack_voltage(word("4803"))
    if volts is not None:
        out["volts"] = volts
    if (volts is not None and amps is not None
            and 0 <= samples["4802"].at - samples["4803"].at <= BMS_MAX_SKEW_S):
        out["kw"] = round(volts * amps / 1000, 4)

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
            attempted = _EXTRA[self._slot]
            self._slot = (self._slot + 1) % len(_EXTRA)
            self._next_read = now + _INTERVAL
            ecu = None if attempted == "ATRV" else BECM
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
        if s.odometer_known:
            row["dd01_km"] = s.odometer
            if s.odometer_at is not None:
                row["dd01_age_ms"] = round((now - s.odometer_at) * 1000)
        if s.display_metrics:
            row["display"] = s.display_metrics
        if attempted:
            row.update(read=attempted, ok=success)
        checks = _park_checks(s)
        if self._log_checks:
            row["checks"] = dict(checks, current_ok="amps" in row["values"])
            row["source"] = (s.aaos_source if checks["aaos_fresh"]
                             and s.aaos_source in ("tcp", "ble") else "none")
        if checks["aaos_fresh"]:
            # Derive reference SoC from live AAOS Wh only, never the display
            # fallback or the production OBD power estimate.
            aaos = {"remaining_wh": s.soc_aaos, "nominal_wh": s.nominal_pack_capacity_wh,
                    "usable_wh": s.current_pack_capacity_wh, "charge_state": s.charge_state,
                    "speed_mps": s.speed_aaos if s.speed_ns or s.distance_epoch else None,
                    "speed_ns": s.speed_ns, "epoch": s.distance_epoch,
                    "seq": s.distance_seq, "mm": s.distance_mm, "gaps": s.distance_gaps,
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
