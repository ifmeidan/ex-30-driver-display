"""Python↔QML bridge for the modern display.

VehicleModel pulls a SharedVehicleData snapshot on a 30 Hz QTimer and pushes
it into QML-visible properties. Setters are change-guarded so a notify (and
therefore a binding re-evaluation) only fires when a value actually moved —
the QML side owns all smoothing/animation on top of these raw updates.

ConnectionStatus is a tiny thread-safe store the OBD connector thread writes
into; the model polls it on the same tick so the loading screen can render
live connection state without any cross-thread Qt signalling.
"""

import logging
import math
import sys
import time
from datetime import datetime

from PySide6.QtCore import Property, QObject, QTimer, Signal

from ui.modern.navigation import NavigationArtwork, dashboard_guidance
from ui.trip import TripTracker

logger = logging.getLogger(__name__)

# Local-clock day window, used as the day/night fallback when AAOS is down.
DAY_START_HOUR = 7
NIGHT_START_HOUR = 19

# Sample the charging curve at most this often (seconds) while charging.
CHARGE_SAMPLE_INTERVAL_S = 2.0

# Allow missed slow-lane OBD polls before expiring a reading.
SLOW_OBD_MAX_AGE_S = 60.0


class ConnectionStatus:
    """Thread-safe OBD connection state: idle → connecting → connected/failed."""

    def __init__(self):
        import threading
        self._lock = threading.Lock()
        self._obd = "idle"

    def set_obd(self, state: str) -> None:
        with self._lock:
            self._obd = state

    def obd(self) -> str:
        with self._lock:
            return self._obd


# (qml name, qt type, default) — one QML property per row, notify-guarded.
_FIELDS = [
    # drive
    ("speed",        float, 0.0),    # km/h
    ("speedAvailable", bool, False),
    ("gearAvailable",  bool, False),
    ("gear",         str,   ""),     # P/R/N/D or "" (unknown)
    ("powerKw",      float, 0.0),    # + draw / − regen
    ("brakePct",     float, 0.0),    # 0..1
    ("throttlePct",  float, 0.0),    # 0..1
    ("regenPct",     float, 0.0),    # 0..1
    ("blindLeft",    bool,  False),
    ("blindRight",   bool,  False),
    ("blinkerLeft",  bool,  False),
    ("blinkerRight", bool,  False),
    # battery / environment
    ("socPct",       float, 0.0),
    ("socAvailable",   bool, False),
    ("batteryTemp",  float, 0.0),
    ("batteryTempAvailable", bool, False),
    ("ambientTempAvailable", bool, False),
    ("ambientTemp",  float, 0.0),
    ("odometer",     int,   0),
    ("odometerAvailable", bool, False),
    ("rangeKm",      float, -1.0),   # −1 = unknown (AAOS stale)
    # charging
    ("isCharging",     bool,  False),
    ("chargePowerAvailable", bool, False),
    ("chargePowerKw",  float, 0.0),
    ("chargeHistory",  "QVariantList", []),   # [[soc%, kW], ...]
    # session energy integrals (poller-owned)
    ("consumedKwh",  float, 0.0),
    ("regenKwh",     float, 0.0),
    # trip metrics (charge-to-charge, TripTracker) — −1 = not available yet
    ("tripKm",         float, -1.0),
    ("tripKwhUsed",    float, -1.0),
    ("tripEfficiency", float, -1.0),  # kWh/100km
    ("tripRegenKwh",   float, -1.0),
    ("rangeTo10Km",    float, -1.0),
    ("guidance", "QVariantMap", {"title": "", "street": "", "summary": "", "details": [], "artwork": 0}),
    # links / theme
    ("obdState",      str,  "idle"),  # idle/connecting/connected/failed
    ("aaosConnected", bool, False),
    ("aaosEverSeen",  bool, False),
    ("isDay",         bool, True),
]


def _build_base():
    """Build a QObject subclass with a notify-guarded Property per field."""
    ns = {}
    for name, qt_type, _default in _FIELDS:
        signal = Signal()
        ns[name + "Changed"] = signal

        def _getter(self, _n=name):
            return self._values[_n]

        ns[name] = Property(qt_type, _getter, notify=signal)
    return type("_VehicleModelBase", (QObject,), ns)


class VehicleModel(_build_base()):
    """Owns the UI-side tick: snapshot → trip metrics → charge curve → QML."""

    def __init__(self, shared_data, conn_status=None, *,
                 trip_state_path: str = "state/trip.json",
                 fps: int = 30, parent=None):
        super().__init__(parent)
        self._values = {name: default for name, _t, default in _FIELDS}
        self._shared = shared_data
        self.artwork = NavigationArtwork()
        self._last_navigation_display = None
        self._conn = conn_status
        self._trip = TripTracker(trip_state_path)

        # Charge-curve sampler state.
        self._charge_history: list[tuple[float, float]] = []
        self._charge_capacity_wh: float | None = None
        self._was_in_charge = False
        self._last_charge_sample_t = 0.0

        # Demo/test override: None = automatic (AAOS night_mode, clock fallback).
        self.force_day: bool | None = None

        self._timer = QTimer(self)
        self._timer.timeout.connect(self._tick)
        self._timer.start(1000 // fps)

    # --- internals ---------------------------------------------------------

    def _set(self, name, value):
        if self._values[name] != value:
            self._values[name] = value
            getattr(self, name + "Changed").emit()

    @staticmethod
    def _display_soc(d, obd, now):
        if (obd == "connected" and d.soc_display is not None and d.soc_display_at is not None
                and now - d.soc_display_at <= SLOW_OBD_MAX_AGE_S):
            return d.soc_display
        if not d.aaos_stale:
            if d.soc_aaos is not None and d.usable_capacity_wh > 0:
                return min(100.0, d.soc_aaos / d.usable_capacity_wh * 100.0)
            if d.soc_known:
                return d.soc
        return None

    def _sample_charge_history(self, d) -> list:
        """Seed from shared charge_history on each charge-start transition,
        then append a (soc, charging kW) sample at most every CHARGE_SAMPLE_INTERVAL_S."""
        if d.is_charging and not self._was_in_charge:
            self._charge_capacity_wh = None
            self._charge_history = list(d.charge_history)
            self._last_charge_sample_t = 0.0
        self._was_in_charge = d.is_charging

        # Charging power comes from AAOS. Keep the trace still during an outage.
        if d.is_charging and not d.aaos_stale and d.charge_power_known and d.soc_known:
            now = time.monotonic()
            if now - self._last_charge_sample_t >= CHARGE_SAMPLE_INTERVAL_S:
                soc = d.soc
                if d.soc_aaos is not None and d.soc_capacity_wh > 0:
                    # Keep the x axis on one energy scale for this charge.
                    self._charge_capacity_wh = self._charge_capacity_wh or d.soc_capacity_wh
                    soc = min(100.0, d.soc_aaos / self._charge_capacity_wh * 100.0)
                self._charge_history.append((soc, max(0.0, float(d.charge_power_kw))))
                self._last_charge_sample_t = now

        return self._charge_history if self._charge_history else d.charge_history

    def _is_day(self, d) -> bool:
        if self.force_day is not None:
            return self.force_day
        if not d.aaos_stale:
            return not d.night_mode
        h = datetime.now().hour
        return DAY_START_HOUR <= h < NIGHT_START_HOUR

    def _tick(self):
        d = self._shared.snapshot()
        display = self._shared.navigation_display()
        if display is not self._last_navigation_display:
            # Renewals can replace the immutable object while keeping identical bytes.
            if display != self._last_navigation_display:
                self._set("guidance", dashboard_guidance(display, self.artwork))
            self._last_navigation_display = display

        range_m = d.range_m_aaos
        if (d.aaos_stale or not d.range_known or type(range_m) not in (int, float)
                or not 0 <= range_m <= sys.float_info.max):
            range_m = None
        trip = self._trip.update(
            odometer=d.odometer,
            soc=d.soc if d.soc_known else None,
            energy_wh=d.soc_aaos,
            fallback_capacity_wh=d.soc_capacity_wh,
            regen_kwh=d.regen_kwh,
            is_charging=d.is_charging,
            range_m_aaos=range_m or 0.0,
            aaos_stale=d.aaos_stale,
            pack_capacity_wh=d.pack_capacity_wh,
        )
        now = time.monotonic()
        obd = self._conn.obd() if self._conn else "idle"
        display_soc = self._display_soc(d, obd, now)
        history = self._sample_charge_history(d)

        self._set("gearAvailable", d.gear_known and not d.aaos_stale)
        self._set("speedAvailable", d.speed_known and not d.aaos_stale)
        self._set("speed", float(d.speed))
        self._set("gear", d.gear or "")
        self._set("powerKw", float(d.power_kw))
        self._set("brakePct", max(0.0, min(1.0, float(d.brake_pct))))
        self._set("throttlePct", max(0.0, min(1.0, float(d.throttle_pct))))
        self._set("regenPct", max(0.0, min(1.0, float(d.regen_pct))))
        self._set("blindLeft", bool(d.blind_spot_left))
        self._set("blindRight", bool(d.blind_spot_right))
        self._set("blinkerLeft", bool(d.blinker_left))
        self._set("blinkerRight", bool(d.blinker_right))

        self._set("socAvailable", display_soc is not None)
        self._set("socPct", display_soc if display_soc is not None else 0.0)
        fresh_battery = d.battery_temp_at is not None and now - d.battery_temp_at <= SLOW_OBD_MAX_AGE_S
        self._set("batteryTempAvailable", fresh_battery and obd == "connected")
        self._set("ambientTempAvailable", d.ambient_temp_known and (obd == "connected" or not d.aaos_stale))
        self._set("batteryTemp", float(d.battery_temp))
        self._set("ambientTemp", float(d.ambient_temp))
        self._set("odometer", int(d.odometer))
        self._set("odometerAvailable", d.odometer_known)
        range_km = range_m / 1000.0 if range_m is not None else -1.0
        reserve_km = -1.0
        if range_km == 0 or (display_soc is not None and 0 <= display_soc <= 10):
            reserve_km = 0.0
        elif display_soc is not None and 10 < display_soc <= 100:
            if range_km > 0:
                reserve_km = range_km * (1 - 10 / display_soc)
            elif (not d.aaos_stale and trip.range_to_10_km is not None
                  and math.isfinite(trip.range_to_10_km)):
                reserve_km = trip.range_to_10_km
        self._set("rangeKm", range_km)
        self._set("rangeTo10Km", reserve_km)

        self._set("isCharging", bool(d.is_charging))
        self._set("chargePowerAvailable", d.charge_power_known and not d.aaos_stale)
        self._set("chargePowerKw", float(d.charge_power_kw))

        old = self._values["chargeHistory"]
        if len(old) != len(history) or (history and old and old[-1] != list(history[-1])):
            self._set("chargeHistory", [[float(s), float(k)] for s, k in history])

        self._set("consumedKwh", float(d.consumed_kwh))
        self._set("regenKwh", float(d.regen_kwh))

        def _f(v):
            return float(v) if v is not None else -1.0
        self._set("tripKm", _f(trip.km))
        self._set("tripKwhUsed", _f(trip.kwh_used))
        self._set("tripEfficiency", _f(trip.efficiency_kwh_per_100km))
        self._set("tripRegenKwh", _f(trip.regen_kwh))

        self._set("obdState", obd)
        self._set("aaosConnected", not d.aaos_stale)
        self._set("aaosEverSeen", d.aaos_last_msg_ts > 0)
        self._set("isDay", self._is_day(d))
