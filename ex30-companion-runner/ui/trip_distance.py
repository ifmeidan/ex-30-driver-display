"""Reconcile the AAOS cumulative speed integral with coarse DD01 kilometres.

One cursor for both transports. A missing packet does not imply missing metres:
the next counter covers the entire interval unless AAOS reports a gap. Distances
are relative to one charge period. Neither input is used to change the odometer.
"""
from __future__ import annotations

import math
from dataclasses import dataclass, field

# Initial tuning for road testing. The first DD01 tick has unknown phase.
# Use differences between widely separated subsequent ticks and only correct
# a fraction of the drift. A single extra/missing tick is not evidence of drift.
WINDOW_KM = 10
CORRECTION_WEIGHT = .25
MAX_DRIFT_KM = 1.5


@dataclass
class TripDistance:
    km: float = 0.
    fill_km: float = 0.
    correction_km: float = 0.
    gaps: int = 0
    cursor: tuple[int, int, int, int] | None = None  # epoch, seq, mm, gaps
    retired: list[int] = field(default_factory=list)
    last_odo: int | None = None
    window_odo: int | None = None
    window_km: float = 0.
    scale: float = 1.
    reason: str = "waiting"

    @classmethod
    def restore(cls, data):
        if isinstance(data, dict):
            try:
                state = cls(**data)
                integers = [state.gaps, *state.retired]
                if state.cursor is not None:
                    if len(state.cursor) != 4:
                        return cls()
                    state.cursor = tuple(state.cursor)
                    integers.extend(state.cursor)
                integers.extend(i for i in (state.last_odo, state.window_odo) if i is not None)
                if (all(type(i) is int and i >= 0 for i in integers)
                        and all(math.isfinite(v) for v in
                                (state.km, state.fill_km, state.window_km, state.correction_km))
                        and state.km >= 0 and state.fill_km >= 0 and .5 <= state.scale <= 1.5
                        and isinstance(state.reason, str) and isinstance(state.retired, list)):
                    return state
            except (TypeError, ValueError, OverflowError):
                pass
        return cls()

    def _restart(self, odo_km: int, reason: str) -> bool:
        """Reset the calibration window and report whether we can keep tracking."""
        self.gaps += 1
        self.window_odo = None
        self.window_km = 0.
        if odo_km != self.last_odo:
            # Late start or actual DD01 advance. Fill only the uncovered part.
            missing = max(0., odo_km - self.km)
            self.km += missing
            self.fill_km += missing
        elif reason in ("epoch_changed", "speed_gap") and abs(self.km - odo_km) <= MAX_DRIFT_KM:
            # The fractional offset at an unchanged DD01 tick can predate the
            # interruption. Keep the total and scale, but start a new window.
            return True
        self.scale = 1.
        return False

    def update(self, odo_km: int | None, sample: tuple) -> tuple[bool, str]:
        """Return whether the precise distance is usable on this frame and why."""
        if odo_km is None:
            return False, "no_dd01"
        if self.last_odo is not None and odo_km < self.last_odo:
            return False, "dd01_regressed"
        if len(sample) != 4 or any(type(n) is not int or n < 0 for n in sample):
            return False, "no_counter"
        epoch, seq, mm, gaps = sample
        # A delayed BLE snapshot can arrive after a newer TCP sample.
        # Ignore that observation without making the display jump to DD01.
        hold = self.reason == "tracking" and abs(self.km - odo_km) <= MAX_DRIFT_KM
        if epoch in self.retired:
            return hold, "old_epoch"
        if self.cursor == sample:
            if abs(self.km - odo_km) > MAX_DRIFT_KM:
                return False, "counter_stalled"
            return self.reason == "tracking", self.reason

        previous = self.cursor
        reason = "tracking"
        delta = 0.
        if previous is None:
            if odo_km:
                reason = "late_start"
        elif epoch != previous[0]:
            self.retired = self.retired[-3:] + [previous[0]]
            reason = "epoch_changed"
        elif seq <= previous[1] or mm < previous[2] or gaps < previous[3]:
            return hold, "out_of_order"
        else:
            # Within one epoch AAOS skips the unknown interval but retains
            # measured millimetres on either side of a speed gap.
            delta = (mm - previous[2]) / 1_000_000.
            speed_gap = gaps > previous[3]
            drift = abs(self.km + delta * self.scale - odo_km) > MAX_DRIFT_KM
            if drift and (not speed_gap or odo_km == self.last_odo):
                reason = "counter_drift"
            elif speed_gap:
                reason = "speed_gap"

        tracking = reason == "tracking"
        if not tracking:
            tracking = self._restart(odo_km, reason)
        elif previous is not None and odo_km != self.last_odo:
            self._calibrate(odo_km, mm / 1_000_000.)
        if tracking:
            self.km += delta * self.scale
            self.correction_km += delta * (self.scale - 1.)
        self.cursor = sample
        self.last_odo = odo_km
        # Report the interruption once, and keep duplicate frames on the same source.
        self.reason = "tracking" if tracking else reason
        return tracking, reason

    def _calibrate(self, odo_km: int, raw_km: float):
        # Compare DD01 tick to tick. Blend the scale, not the distance, so a
        # correction cannot add distance at a stop or move the total backward.
        if self.window_odo is not None:
            interval = odo_km - self.window_odo
            if interval < WINDOW_KM:
                return
            measured = raw_km - self.window_km
            if measured > 0 and abs(interval - measured) <= MAX_DRIFT_KM:
                scale = interval / measured
                self.scale += (scale - self.scale) * CORRECTION_WEIGHT
        self.window_odo, self.window_km = odo_km, raw_km
