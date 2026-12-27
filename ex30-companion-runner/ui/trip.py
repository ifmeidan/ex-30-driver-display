"""Two independent SoC estimates for a single charge-to-charge period.

AAOS keeps its existing nominal-scale baseline. BMS energy uses only DID 4801
and the first real INFO_EV_BATTERY_CAPACITY of the period. The dashboard
selectors affect presentation only. Both estimates survive a Pi power cut.
"""
from __future__ import annotations

import json
import logging
import math
import os
import time
from dataclasses import asdict, dataclass, field

from shared.vehicle_data import BMS_MAX_GAP_S
from ui.trip_distance import TripDistance

logger = logging.getLogger(__name__)
MIN_KM_FOR_EFFICIENCY = 1.0
_DISTANCE_EPS_KM = 1e-9
DEFAULT_STATE_PATH = "state/trip.json"
CHARGE_SOC_JUMP_PCT = 5.0
CHARGE_JUMP_MAX_KM = 3
_SAVE_MIN_INTERVAL_S = 60.0
_STATE_VERSION = 2


def _valid(value, high=math.inf):
    return type(value) in (int, float) and 0 <= value <= high and value < math.inf


def _odo(value):
    return value if type(value) is int and 0 <= value <= 0xFFFFFF else None


@dataclass
class TripMetrics:
    km: float | None = None
    kwh_used: float | None = None
    efficiency_kwh_per_100km: float | None = None
    range_to_10_km: float | None = None
    range_to_0_km: float | None = None
    regen_kwh: float | None = None
    aaos_efficiency: float | None = None
    bms_efficiency: float | None = None
    bms_km: float | None = None
    uses_bms: bool = False
    partial: bool = False
    diagnostics: dict = field(default_factory=dict)


@dataclass
class _BmsTrip:
    start_odo: int | None = None
    start_soc: float | None = None
    start_precise_km: float = 0.
    nominal_wh: float | None = None
    last_soc: float | None = None
    last_odo: int | None = None
    partial: bool = False

    @classmethod
    def restore(cls, data):
        # Never reinterpret build 38's integrated Wh counters as SoC samples.
        if isinstance(data, dict):
            try:
                state = cls(**data)
                if ((state.start_soc is None or _valid(state.start_soc, 100)
                     and _odo(state.start_odo) is not None)
                        and (state.last_soc is None or _valid(state.last_soc, 100)
                             and _odo(state.last_odo) is not None)
                        and _valid(state.start_precise_km)
                        and (state.nominal_wh is None or _valid(state.nominal_wh) and state.nominal_wh > 0)):
                    return state
            except TypeError:
                pass
        return cls()


@dataclass
class _Charge:
    """The charging screen follows the plug. Trip resets follow energy input."""
    active: bool = False
    plugged: bool = False
    finished: bool = False
    started: bool = False
    plug_wh: float | None = None
    plug_bms: float | None = None
    input_seen: bool = False
    evidence: str = "none"
    phase: str = "unplugged"

    def update(self, port, state, power, wh, pack_wh, bms):
        if port is None:
            self.phase = "paused" if self.active and state == 3 else "unknown"
            return
        if not port:
            self.active = self.plugged = self.finished = self.input_seen = self.started = False
            self.plug_wh = self.plug_bms = None
            self.phase = "unplugged"
            return
        if not self.plugged:
            self.evidence = "none"
        self.plugged = True
        if self.plug_wh is None:
            self.plug_wh = wh
        if self.plug_bms is None:
            self.plug_bms = bms
        if power is not None and power > 0:
            self.input_seen = True
        rising = ((pack_wh is not None and wh is not None and wh - self.plug_wh >= .005 * pack_wh)
                  or (bms is not None and bms - self.plug_bms >= .05))
        if state == 2:
            self.active = False
            self.finished = True
            self.phase = "full"
        elif state == 1:
            self.active = self.started = True
            self.finished = False
            self.evidence, self.phase = "charge_state", "charging"
        elif state in (None, 0) and not self.finished and self.input_seen and rising:
            self.active = self.started = True
            self.evidence = "power_and_soc"
            self.phase = "charging" if power and power > 0 else "paused"
        else:
            self.phase = "error" if state == 4 else "paused" if self.active else "waiting"


class TripTracker:
    def __init__(self, state_path: str = DEFAULT_STATE_PATH) -> None:
        self._state_path = state_path
        self._start_odo = self._start_soc = None
        self._start_wh = self._last_wh = None
        self._trip_regen_kwh = 0.
        self._session_regen_prev = None
        self._bms = _BmsTrip()
        self._charge = _Charge()
        self._distance = TripDistance()
        self._last_soc = self._last_odo = None
        self._last_save_t = 0.
        self._period_id = 1
        self._reason = "initial"
        self._uncertain = False
        self._aaos_partial = False
        self._aaos_gap = self._bms_gap = True
        self._charging_bms_at = None
        self._bms_ready_until = None
        self._restored = False
        self._load()

    @property
    def baseline(self):
        return self._start_odo, self._start_soc, self._trip_regen_kwh

    def _load(self):
        try:
            with open(self._state_path, encoding="utf-8") as f:
                data = json.load(f)
        except FileNotFoundError:
            return
        except (OSError, ValueError) as exc:
            logger.warning("trip state unreadable (%s), starting fresh", exc)
            return
        if not isinstance(data, dict):
            return
        self._restored = True
        self._start_odo = _odo(data.get("start_odo"))
        self._last_odo = _odo(data.get("last_odo"))
        if _valid(data.get("start_soc"), 100):
            self._start_soc = data["start_soc"]
        if _valid(data.get("last_soc"), 100):
            self._last_soc = data["last_soc"]
        if _valid(data.get("start_wh")):
            self._start_wh = data["start_wh"]
        if _valid(data.get("last_wh")):
            self._last_wh = data["last_wh"]
        if _valid(data.get("trip_regen_kwh")):
            self._trip_regen_kwh = data["trip_regen_kwh"]
        self._charge.active = data.get("was_charging") is True
        self._aaos_partial = data.get("aaos_partial") is True
        if data.get("version") != _STATE_VERSION:
            self._reason = "migration"
            self._bms.partial = self._start_odo is not None
            self._aaos_partial = (self._start_odo is not None and self._start_soc is None
                                  and self._start_wh is None and not self._charge.active)
            return
        self._bms = _BmsTrip.restore(data.get("bms"))
        self._distance = TripDistance.restore(data.get("distance"))
        self._period_id = _odo(data.get("period_id")) or 1
        self._reason = data.get("period_reason", "restored")
        if self._reason == "departure_after_gap":
            self._aaos_partial = True
        self._uncertain = data.get("uncertain") is True
        try:
            charge = _Charge(**data["charge"])
            if ((charge.plug_wh is None or _valid(charge.plug_wh))
                    and (charge.plug_bms is None or _valid(charge.plug_bms, 100))):
                self._charge = charge
        except (KeyError, TypeError):
            pass
        if self._charge.active:
            self._uncertain = True

    def _save(self):
        payload = {
            "version": _STATE_VERSION, "period_id": self._period_id,
            "period_reason": self._reason, "uncertain": self._uncertain,
            "aaos_partial": self._aaos_partial,
            "start_odo": self._start_odo, "start_soc": self._start_soc,
            "start_wh": self._start_wh, "last_wh": self._last_wh,
            "trip_regen_kwh": self._trip_regen_kwh,
            "was_charging": self._charge.active, "charge": asdict(self._charge),
            "bms": asdict(self._bms), "distance": asdict(self._distance),
            "last_soc": self._last_soc, "last_odo": self._last_odo,
        }
        try:
            parent = os.path.dirname(self._state_path)
            if parent:
                os.makedirs(parent, exist_ok=True)
            tmp = self._state_path + ".tmp"
            with open(tmp, "w", encoding="utf-8") as f:
                json.dump(payload, f, allow_nan=False)
            os.replace(tmp, self._state_path)
            self._last_save_t = time.monotonic()
        except (OSError, ValueError) as exc:
            logger.warning("trip state save failed: %s", exc)

    def flush(self):
        if self._start_odo is not None or self._charge.plugged:
            self._save()

    def _new_period(self, odo, reason, *, resumed=False):
        if not resumed:
            self._restored = False
            self._period_id += 1
            self._uncertain = reason == "inferred_charge"
        self._reason = reason
        self._aaos_partial = False
        self._bms_ready_until = None
        self._start_odo, self._start_soc = odo, None
        self._start_wh = self._last_wh = None
        self._trip_regen_kwh = 0.
        self._last_odo = self._last_soc = None
        self._distance = TripDistance()
        self._bms = _BmsTrip()

    def update(
        self, *, odometer: int, soc: float, regen_kwh: float,
        is_charging: bool | None = None, range_m_aaos: float, aaos_stale: bool,
        pack_capacity_wh: float | None, usable_capacity_wh: float | None = None,
        aaos_energy_wh: float | None = None, soc_available: bool = True,
        consumption_source: str = "aaos",
        odometer_available: bool = True, bms_soc: float | None = None,
        bms_at: float | None = None, nominal_pack_capacity_wh: float | None = None,
        charge_state: int | None = None, charge_power_kw: float | None = None,
        charge_port_connected: bool | None = None, driving: bool = False,
        distance_source: str = "odo",
        distance_epoch: int | None = None, distance_seq: int | None = None,
        distance_mm: int | None = None, distance_gaps: int | None = None,
    ) -> TripMetrics:
        """Advance from one snapshot. Missing AAOS data never signals unplug."""
        odo = _odo(odometer) if odometer_available else None
        if odo is not None and any(last is not None and odo < last
                                   for last in (self._last_odo, self._start_odo, self._bms.last_odo)):
            odo = None
            odo_reason = "dd01_regressed"
        else:
            odo_reason = "no_dd01"
        soc_available = soc_available and not aaos_stale and _valid(soc, 100)
        # AAOS may publish a real nominal capacity after first publishing Wh.
        # Preserve absolute energy across that change, including after a reboot.
        pack_wh = pack_capacity_wh if _valid(pack_capacity_wh) and pack_capacity_wh else None
        usable = usable_capacity_wh if _valid(usable_capacity_wh) and usable_capacity_wh else None
        capacity = pack_wh or usable
        energy = aaos_energy_wh if not aaos_stale and _valid(aaos_energy_wh) else None
        if energy is None and soc_available and capacity is not None:
            energy = soc / 100. * capacity
        if not _valid(bms_soc, 100):
            bms_soc = None
        was_active, was_plugged = self._charge.active, self._charge.plugged
        was_finished, started = self._charge.finished, self._charge.started
        moved = (odo is not None and self._start_odo is not None and odo > self._start_odo)
        # Some vehicles report charge state but no port. STOPPED alone can be
        # a short pause. Positive motion rules out a continuing plug session.
        departed = (was_plugged and (was_active or was_finished)
                    and (charge_port_connected is None or aaos_stale)
                    and (moved or driving and not aaos_stale))
        # Older direct callers supply an explicit charging boolean. In the car
        # a port connection on its own is only evidence that a plug is present.
        if aaos_stale:
            charge_port_connected = None
        elif charge_port_connected is None and charge_state in (1, 2):
            charge_port_connected = True
        elif charge_port_connected is None and charge_state is None and is_charging is not None:
            charge_port_connected = is_charging
            if is_charging and charge_state is None:
                charge_state = 1
        self._charge.update(False if departed else charge_port_connected, charge_state,
                            charge_power_kw, energy, capacity, bms_soc)
        active = self._charge.active
        changed = was_plugged != self._charge.plugged or was_active != active
        if aaos_stale and active:
            self._uncertain = True
        if active:
            if self._start_odo is None and odo is not None:
                self._start_odo = odo
                changed = True
            self._charging_bms_at = bms_at
        elif self._charging_bms_at is not None and bms_at == self._charging_bms_at:
            bms_soc = None
        else:
            self._charging_bms_at = None
        if was_plugged and started and not self._charge.plugged and self._bms.start_soc is None:
            # AAOS can announce unplug before the next DID 4801 poll. Allow
            # one freshness window for that first reading while stationary.
            self._bms_ready_until = time.monotonic() + BMS_MAX_GAP_S
        # Session regen is independent of SoC delta. Do not count grid input.
        if not aaos_stale and not self._charge.plugged and _valid(regen_kwh):
            if self._session_regen_prev is not None and regen_kwh > self._session_regen_prev:
                self._trip_regen_kwh += regen_kwh - self._session_regen_prev
            self._session_regen_prev = regen_kwh
        else:
            self._session_regen_prev = None

        if active and not was_active:
            # A top-up at the same plug supersedes the provisional FULL
            # baseline. It does not create a second charge period.
            self._new_period(odo, "charging", resumed=started)
        elif was_active and not active:
            # Preserve the last charge position if DD01 is temporarily missing
            # or the first observation after charging is already down the road.
            if self._start_odo is None:
                self._start_odo = odo
            self._reason = "target_reached" if self._charge.finished else "unplugged"
            # An explicit unplug can arrive after departure but before
            # the next whole-kilometre DD01 tick.
            if departed or moved or driving:
                self._reason = "departure_after_gap"
                self._uncertain = self._aaos_partial = self._bms.partial = True
        elif not active and odo is not None:
            # Only a discontinuity permits an inferred charge. A climbing SoC
            # during uninterrupted driving must not reset a downhill trip.
            prior_soc = self._last_soc
            if self._last_wh is not None and capacity:
                prior_soc = self._last_wh * 100. / capacity
            current_soc = energy * 100. / capacity if energy is not None and capacity else None
            for gap, current, prior, last in (
                (self._aaos_gap, current_soc, prior_soc, self._last_odo),
                (self._bms_gap, bms_soc, self._bms.last_soc, self._bms.last_odo),
            ):
                if not gap or current is None or prior is None or last is None:
                    continue
                if current - prior >= CHARGE_SOC_JUMP_PCT and odo - last <= CHARGE_JUMP_MAX_KM:
                    self._new_period(odo, "inferred_charge")
                    changed = True
                    break
                if current - prior > .5 and not self._uncertain:
                    self._uncertain = changed = True

        first_aaos = self._start_soc is None and self._start_wh is None
        if not active and odo is not None:
            # FULL can arrive before the final battery callbacks. Accept the
            # delayed higher readings through unplug, but retain any parked
            # consumption after charging stops.
            if started and was_finished and not moved and not driving:
                if energy is not None and self._start_wh is not None and energy > self._start_wh:
                    self._start_soc, self._start_wh = soc if soc_available else None, energy
                    changed = True
                if bms_soc is not None and self._bms.start_soc is not None and bms_soc > self._bms.start_soc:
                    self._bms.start_soc = bms_soc
                    changed = True
            if self._start_odo is None:
                self._start_odo = odo
                changed = True
            if energy is not None and energy > 0:
                if first_aaos:
                    self._start_soc, self._start_wh = soc if soc_available else None, energy
                    changed = True
                elif self._start_wh is None and pack_wh:
                    # An old nominal percentage needs the vehicle's nominal basis.
                    self._start_wh = self._start_soc * pack_wh / 100.
                    changed = True
                elif self._start_soc is None and pack_wh:
                    # Raw Wh can arrive before the first capacity sample.
                    self._start_soc = min(100., self._start_wh * 100. / pack_wh)
                    changed = True
                # A reconnect may deliver Wh before either capacity. Preserve
                # the previous observation until we can check for a charge.
                if not self._aaos_gap or self._last_odo is None or capacity is not None:
                    self._last_soc = soc if soc_available else None
                    self._last_odo, self._last_wh = odo, energy
                    self._aaos_gap = False
        if energy is None:
            self._aaos_gap = True
        if bms_soc is None:
            self._bms_gap = True

        odo_km = odo - self._start_odo if odo is not None and self._start_odo is not None else None
        sample = (distance_epoch, distance_seq, distance_mm, distance_gaps)
        precise, reason = self._distance.update(
            odo_km, (None,) * 4 if aaos_stale or active else sample,
        )
        use_precise = distance_source == "precise" and precise
        km = self._distance.km if use_precise else odo_km

        b = self._bms
        if not active:
            # Movement may precede the first DD01 tick. Neither a late Wh
            # reading nor late BMS SoC can cover kilometres already recorded.
            travelled = bool(odo_km or self._distance.km > _DISTANCE_EPS_KM)
            if first_aaos and travelled and not self._aaos_partial:
                self._aaos_partial = changed = True
            # A service restart can restore a charge in progress and see FULL
            # before OBD is ready. Keep the baseline pending until a fresh
            # reading, departure or the end of the short post-unplug window.
            if b.start_soc is None and self._start_odo is not None and not b.partial:
                if self._bms_ready_until is not None:
                    late = driving or time.monotonic() >= self._bms_ready_until
                elif self._charge.started and self._charge.finished:
                    late = driving
                else:
                    late = bms_soc is None or odo is None
                if travelled or late:
                    b.partial = changed = True
            if (b.nominal_wh is None and not aaos_stale and _valid(nominal_pack_capacity_wh)
                    and nominal_pack_capacity_wh > 0):
                b.nominal_wh = nominal_pack_capacity_wh
                changed = True
            if bms_soc is not None and odo is not None:
                if b.start_soc is None:
                    b.start_odo, b.start_soc = odo, bms_soc
                    b.start_precise_km = self._distance.km if precise else odo_km
                    self._bms_ready_until = None
                    changed = True
                b.last_soc, b.last_odo = bms_soc, odo
                self._bms_gap = False

        if changed or time.monotonic() - self._last_save_t >= _SAVE_MIN_INTERVAL_S:
            self._save()
        return self._metrics(
            km, odo_km, use_precise, reason if odo is not None else odo_reason,
            distance_source, energy, usable or pack_wh, bms_soc, consumption_source,
            range_m_aaos if not aaos_stale else 0.,
        )

    def _metrics(self, km, odo_km, precise, reason, distance_source, energy, gauge_capacity_wh,
                 bms_soc, source, range_m):
        aaos_net = aaos_avg = None
        if energy is not None and self._start_wh is not None:
            aaos_net = max(0., (self._start_wh - energy) / 1000.)
            if (not self._aaos_partial and km is not None
                    and km + _DISTANCE_EPS_KM >= MIN_KM_FOR_EFFICIENCY and aaos_net > 0):
                aaos_avg = aaos_net * 100. / km

        b, d = self._bms, self._distance
        bms_km = bms_net = bms_avg = delta = None
        if bms_soc is not None and b.start_soc is not None:
            delta = b.start_soc - bms_soc
            if b.nominal_wh is not None and km is not None:
                bms_net = delta * b.nominal_wh / 100_000.
                bms_km = max(0., (km - b.start_precise_km if precise else
                                  km - (b.start_odo - self._start_odo)))
                if bms_km + _DISTANCE_EPS_KM >= MIN_KM_FOR_EFFICIENCY:
                    # Keep the signed value for diagnostics. Negative rates
                    # must not turn into a range projection or the UI sentinel.
                    bms_avg = max(0., bms_net) * 100. / bms_km

        # Build 39 can restore a BMS baseline taken partway through the
        # period. Retain that interval for diagnostics only. Both dashboard
        # consumers must use the same charge-to-charge distance and energy.
        partial = b.partial or (b.start_soc is not None and (
            b.start_odo != self._start_odo or b.start_precise_km > _DISTANCE_EPS_KM))
        use_bms = source == "bms" and not partial and bms_net is not None
        displayed_net = None if self._aaos_partial else aaos_net
        if use_bms:
            displayed_net = max(0., bms_net)
        efficiency = bms_avg if use_bms else aaos_avg
        above = ((energy - .10 * gauge_capacity_wh) / 1000.
                 if energy is not None and gauge_capacity_wh else 0.)
        range_to_10 = above * 100. / efficiency if efficiency and above > 0 else None
        active_source = "precise" if precise else "odo" if odo_km is not None else "none"
        observed = d.km - d.correction_km
        diagnostics = {
            "distance_source": distance_source, "distance_active": active_source,
            "odo_km": odo_km, "precise_km": d.km if d.cursor is not None else None,
            "distance_delta_km": d.km - odo_km if d.cursor is not None and odo_km is not None else None,
            "distance_correction_km": d.correction_km, "distance_gaps": d.gaps,
            "distance_coverage_pct": max(0., 100. * (1. - d.fill_km / observed)) if observed > 0 else None,
            "distance_reason": reason, "period_id": self._period_id, "period_reason": self._reason,
            "charge_phase": self._charge.phase, "charge_evidence": self._charge.evidence,
            "period_restored": self._restored, "bms_partial": partial,
            "aaos_partial": self._aaos_partial,
            "distance_fill_km": d.fill_km, "distance_scale": d.scale,
            "bms_nominal_wh": b.nominal_wh, "bms_delta_pct": delta, "bms_net_kwh": bms_net,
            "aaos_net_kwh": aaos_net, "uncertain": self._uncertain,
        }
        return TripMetrics(
            km=km,
            kwh_used=displayed_net,
            efficiency_kwh_per_100km=efficiency,
            range_to_10_km=range_to_10,
            range_to_0_km=range_m / 1000. if range_m > 0 else None,
            regen_kwh=self._trip_regen_kwh,
            aaos_efficiency=aaos_avg, bms_efficiency=bms_avg, bms_km=bms_km,
            uses_bms=use_bms, partial=source == "bms" and partial,
            diagnostics=diagnostics,
        )
