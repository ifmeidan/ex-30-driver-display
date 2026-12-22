"""Trip-Log state machine.

A trip spans **charge-to-charge**: it begins when the car finishes charging
and accumulates km, energy and regen until the next plug-in. Baselines live
in a small JSON file on disk (`state/trip.json` by default) so power-cycling
the Pi mid-drive doesn't re-anchor the trip — only the next charge does.

Re-anchoring is driven by three independent triggers so the reset survives
the common case where the Pi is powered off for the whole charge (overnight
AC charging) and never observes a charging edge:

1. **Charge start** (`is_charging` rising edge) — anchor the odometer now and
   mark the start SoC *pending* (`None`); the car is still filling so we don't
   yet know the level the upcoming trip will begin at.
2. **Charge end** (`is_charging` falling edge) — fill the pending start SoC
   with the post-charge level.
3. **Missed-charge detector** — on boot, a large SoC jump with the odometer
   essentially unchanged means a charge happened while the app was off;
   re-anchor as if we'd caught the plug-out.

A pending start SoC that never got filled (caught plug-in, missed plug-out)
falls back to the latest known SoC — never 0, which just means the source
hasn't reported yet.

Trip regen is a **persisted accumulator**, not a baseline against the live
session integrator: the poller/receiver `regen_kwh` restarts at 0 on every
power cycle, so "session minus baseline" zeroes out whenever the screen
loses power mid-trip. Instead each frame's positive session delta is added
to `trip_regen_kwh`, which rides along in the same JSON file (60s throttled
save) and only resets on charge events.

The math is kept out of the Qt widgets so it can be exercised by plain
Python tests.
"""

from __future__ import annotations

import json
import logging
import math
import os
import time
from dataclasses import dataclass
from typing import Optional

from config.settings import DEFAULT_PACK_WH
from shared.vehicle_data import BMS_MAX_GAP_S, BmsEnergy

logger = logging.getLogger(__name__)

# Minimum trip distance before efficiency stabilizes enough to display.
MIN_KM_FOR_EFFICIENCY = 1.0
# Default location for the persisted baseline.
DEFAULT_STATE_PATH = "state/trip.json"

# Missed-charge detector: a SoC rise of at least this many points with the
# odometer moving no more than CHARGE_JUMP_MAX_KM means a charge session
# happened while the app wasn't running. Normal driving only *drops* SoC;
# a >5-point *gain* needs either a charger or a very long downhill (which
# would move the odometer well past the km guard).
CHARGE_SOC_JUMP_PCT = 5.0
CHARGE_JUMP_MAX_KM = 3
# Throttle for persisting the last-seen soc/odo used by the jump detector.
# 60 s keeps SD-card writes rare while staying fresh enough that a shutdown
# loses at most a fraction of a percent of SoC.
_SAVE_MIN_INTERVAL_S = 60.0


@dataclass
class TripMetrics:
    """Snapshot of the values rendered into the Trip Log box."""
    km: Optional[float] = None
    kwh_used: Optional[float] = None
    efficiency_kwh_per_100km: Optional[float] = None
    range_to_10_km: Optional[float] = None
    range_to_0_km: Optional[float] = None
    regen_kwh: Optional[float] = None
    aaos_efficiency: float | None = None
    bms_efficiency: float | None = None
    bms_km: float | None = None
    uses_bms: bool = False
    partial: bool = False


@dataclass
class _BmsTrip:
    """Accumulate independent session deltas across restarts and source changes.

    On a mid-trip upgrade or a gap with unobserved distance, start at the
    first measured km. Dividing partial energy by the full AAOS trip distance
    would understate consumption. Both baselines reset on the next charge.
    """

    start_odo: int | None = None
    last_odo: int | None = None
    consumed: float = 0.0
    recovered: float = 0.0
    previous: BmsEnergy | None = None  # per-process session cursor, never persisted

    @classmethod
    def restore(cls, data: object) -> _BmsTrip:
        if isinstance(data, dict):
            start, last = data.get("start_odo"), data.get("last_odo")
            draw, regen = data.get("consumed"), data.get("recovered")
            if (type(start) is int and type(last) is int and 0 <= start <= last
                    and all(type(x) in (int, float) and 0 <= x < math.inf for x in (draw, regen))):
                return cls(start, last, draw, regen)
        return cls()

    def state(self) -> dict:
        return dict(start_odo=self.start_odo, last_odo=self.last_odo,
                    consumed=self.consumed, recovered=self.recovered)

    def sample(self, odo: int, reading: BmsEnergy | None) -> bool:
        """Return true when the distance baseline changes."""
        previous, self.previous = self.previous, reading
        if reading is None:
            return False
        continuous = (previous is not None
                      and 0 <= reading.at - previous.at <= BMS_MAX_GAP_S
                      and reading.consumed_kwh >= previous.consumed_kwh
                      and reading.recovered_kwh >= previous.recovered_kwh)
        reset = (self.last_odo is None or odo < self.last_odo
                 or (not continuous and odo != self.last_odo))
        if reset:
            self.start_odo = odo
            self.consumed = self.recovered = 0.0
        elif continuous:
            self.consumed += reading.consumed_kwh - previous.consumed_kwh
            self.recovered += reading.recovered_kwh - previous.recovered_kwh
        self.last_odo = odo
        return reset


class TripTracker:
    """Holds trip baselines and produces TripMetrics from each snapshot.

    Baselines persist across app restarts via a JSON file written every
    time a baseline field changes — i.e. on charge-end transitions and on
    cold-start initialization. Loads from the same file on construction.
    """

    def __init__(self, state_path: str = DEFAULT_STATE_PATH) -> None:
        self._state_path = state_path
        self._start_odo: Optional[int] = None
        self._start_soc: Optional[float] = None
        # Charge-to-charge regen accumulator (kWh). Persisted; survives the
        # session integrator restarting at 0 on every power cycle.
        self._trip_regen_kwh: float = 0.0
        # Last session regen_kwh seen this app run — in-memory on purpose:
        # a fresh process must not diff against a stale pre-reboot value.
        self._session_regen_prev: Optional[float] = None
        self._bms = _BmsTrip()
        self._was_charging: bool = False
        # Last-seen observation, persisted so the missed-charge detector can
        # compare across an app restart / power cycle.
        self._last_soc: Optional[float] = None
        self._last_odo: Optional[int] = None
        self._last_save_t: float = 0.0
        self._load()

    # Test/debug accessors.
    @property
    def baseline(self) -> tuple[Optional[int], Optional[float], float]:
        return self._start_odo, self._start_soc, self._trip_regen_kwh

    # --- persistence -----------------------------------------------------

    def _load(self) -> None:
        try:
            with open(self._state_path, "r", encoding="utf-8") as f:
                d = json.load(f)
        except FileNotFoundError:
            return
        except (OSError, json.JSONDecodeError) as exc:
            logger.warning("trip state unreadable (%s); starting fresh", exc)
            return
        if not isinstance(d, dict):
            return
        self._start_odo = d.get("start_odo")
        self._start_soc = d.get("start_soc")
        try:
            self._trip_regen_kwh = float(d.get("trip_regen_kwh") or 0.0)
        except (TypeError, ValueError):
            self._trip_regen_kwh = 0.0
        self._bms = _BmsTrip.restore(d.get("bms"))
        self._was_charging = bool(d.get("was_charging", False))
        self._last_soc = d.get("last_soc")
        self._last_odo = d.get("last_odo")
        logger.info(
            "loaded trip baseline odo=%s soc=%s regen=%.3f (last soc=%s odo=%s)",
            self._start_odo, self._start_soc, self._trip_regen_kwh,
            self._last_soc, self._last_odo,
        )

    def _save(self) -> None:
        payload = {
            "start_odo": self._start_odo,
            "start_soc": self._start_soc,
            "trip_regen_kwh": self._trip_regen_kwh,
            "was_charging": self._was_charging,
            "bms": self._bms.state(),
            "last_soc": self._last_soc,
            "last_odo": self._last_odo,
        }
        try:
            parent = os.path.dirname(self._state_path)
            if parent:
                os.makedirs(parent, exist_ok=True)
            tmp = self._state_path + ".tmp"
            with open(tmp, "w", encoding="utf-8") as f:
                json.dump(payload, f)
            os.replace(tmp, self._state_path)
            self._last_save_t = time.monotonic()
        except OSError as exc:
            logger.warning("trip state save failed: %s", exc)

    def flush(self) -> None:
        """Keep the last measured kilometre on orderly shutdown or parking."""
        if self._start_odo is not None or self._bms.start_odo is not None:
            self._save()

    def _maybe_save_last_seen(self) -> None:
        """Persist last-seen soc/odo, throttled to spare the SD card."""
        if time.monotonic() - self._last_save_t >= _SAVE_MIN_INTERVAL_S:
            self._save()

    # --- main update -----------------------------------------------------

    def update(
        self,
        *,
        odometer: int,
        soc: float,
        regen_kwh: float,
        is_charging: bool,
        range_m_aaos: float,
        aaos_stale: bool,
        pack_capacity_wh: float,
        usable_capacity_wh: float | None = None,
        soc_available: bool = True,
        consumption_source: str = "aaos",
        bms_energy: BmsEnergy | None = None,
        odometer_available: bool = True,
    ) -> TripMetrics:
        """Advance the state machine and return the metrics for this frame."""

        baseline_changed = False
        if aaos_stale:
            # Old cabin observations must not reset a charge or move its
            # baseline. The independent BMS lane can still be recording.
            is_charging = self._was_charging
            soc_available = False

        # Fold this frame's session-integrator movement into the trip
        # accumulator BEFORE the charge edges below get a chance to reset it —
        # regen earned on the way to the charger belongs to the ending trip.
        # A drop in the session value (integrator restarted, or an AAOS↔OBD
        # source handover) is never subtracted; we just re-sync the cursor.
        if (not aaos_stale and not is_charging and self._session_regen_prev is not None
                and regen_kwh > self._session_regen_prev):
            self._trip_regen_kwh += regen_kwh - self._session_regen_prev
        # An OBD counter during an AAOS outage is a different session.
        self._session_regen_prev = None if aaos_stale or is_charging else regen_kwh

        charge_started = is_charging and not self._was_charging
        charge_ended = self._was_charging and not is_charging
        self._was_charging = is_charging

        if charge_started:
            # A charge session began → the current trip is over. Anchor the
            # odometer now (the car won't move while plugged in) and leave the
            # start SoC pending; we don't know the post-charge level yet.
            self._start_odo = odometer if odometer_available else None
            self._start_soc = None
            self._trip_regen_kwh = 0.0
            baseline_changed = True

        if charge_ended:
            # Charge finished while we were watching: the post-charge SoC is
            # the trip's starting SoC. A 0 here means the source is silent on
            # this frame — leave SoC pending for the fallback below to fill.
            self._start_odo = odometer if odometer_available else None
            self._start_soc = soc if soc_available and soc > 0 else None
            self._trip_regen_kwh = 0.0
            baseline_changed = True

        jumped = False
        if not is_charging:
            # Missed-charge detector: the app was off for the whole charge, so
            # we saw no edge. A large SoC gain with the odometer barely moved
            # means a charge happened while we weren't looking — re-anchor as
            # if we'd caught the plug-out.
            jumped = (
                odometer_available and soc_available and self._last_soc is not None and soc > 0
                and (soc - self._last_soc) >= CHARGE_SOC_JUMP_PCT
                and (self._last_odo is None
                     or abs(odometer - self._last_odo) <= CHARGE_JUMP_MAX_KM)
            )
            if jumped:
                self._start_odo = odometer if odometer_available else None
                self._start_soc = soc
                self._trip_regen_kwh = 0.0
                baseline_changed = True

            # Pending start SoC (caught plug-in, missed plug-out) — adopt the
            # latest known SoC. Never 0: that just means the source is silent.
            if self._start_soc is None and soc_available and soc > 0:
                self._start_soc = soc
                baseline_changed = True

            # Cold-start init (first ever run, empty state file).
            if self._start_odo is None and odometer_available:
                self._start_odo = odometer
                baseline_changed = True

        if charge_started or charge_ended or jumped:
            self._bms = _BmsTrip()
        if not is_charging and odometer_available:
            if self._bms.sample(odometer, bms_energy):
                baseline_changed = True

        # Remember this frame for the next boot's jump detector. Guard against
        # transient zero reads (source not yet reporting) clobbering good data.
        if soc > 0 and soc_available and odometer_available:
            self._last_soc = soc
            self._last_odo = odometer

        if baseline_changed:
            self._save()
        else:
            self._maybe_save_last_seen()

        pack_kwh = (pack_capacity_wh or DEFAULT_PACK_WH) / 1000.0

        km: Optional[float] = None
        if odometer_available and self._start_odo is not None and odometer >= self._start_odo:
            km = float(odometer - self._start_odo)

        kwh_used: Optional[float] = None
        if soc_available and self._start_soc is not None:
            kwh_used = max(0.0, (self._start_soc - soc) / 100.0 * pack_kwh)

        efficiency: Optional[float] = None
        if (km is not None and km >= MIN_KM_FOR_EFFICIENCY
                and kwh_used is not None and kwh_used > 0):
            efficiency = kwh_used / km * 100.0

        aaos_efficiency = efficiency
        bms_km = bms_efficiency = bms_net = None
        recovered = self._trip_regen_kwh
        if (bms_energy is not None and odometer_available and not is_charging
                and self._bms.start_odo is not None):
            bms_km = float(odometer - self._bms.start_odo)
            bms_net = max(0.0, self._bms.consumed - self._bms.recovered)
            if bms_km >= MIN_KM_FOR_EFFICIENCY:
                bms_efficiency = bms_net / bms_km * 100

        # The preference only changes presentation, never either accumulator.
        use_bms = consumption_source == "bms" and bms_km is not None
        partial = use_bms and self._bms.start_odo != self._start_odo
        if use_bms:
            km, kwh_used, efficiency = bms_km, bms_net, bms_efficiency
            recovered = self._bms.recovered

        range_to_10: Optional[float] = None
        # Baselines and input soc use the same nominal basis across software
        # versions. The 10% reserve, however, is 10% of today's usable energy.
        reserve_kwh = 0.10 * (usable_capacity_wh / 1000.0 if usable_capacity_wh else pack_kwh)
        above_reserve_kwh = soc / 100.0 * pack_kwh - reserve_kwh
        if soc_available and efficiency is not None and efficiency > 0 and above_reserve_kwh > 0:
            range_to_10 = above_reserve_kwh / efficiency * 100.0

        range_to_0: Optional[float] = None
        if not aaos_stale and range_m_aaos > 0:
            range_to_0 = range_m_aaos / 1000.0

        return TripMetrics(
            km=km,
            kwh_used=kwh_used,
            efficiency_kwh_per_100km=efficiency,
            range_to_10_km=range_to_10,
            range_to_0_km=range_to_0,
            regen_kwh=recovered,
            aaos_efficiency=aaos_efficiency,
            bms_efficiency=bms_efficiency,
            bms_km=bms_km,
            uses_bms=use_bms,
            partial=partial,
        )
