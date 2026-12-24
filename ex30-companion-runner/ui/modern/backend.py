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
import os
import time
from datetime import datetime

from PySide6.QtCore import Property, QCoreApplication, QObject, QTimer, Signal, Slot

from shared.vehicle_data import BMS_MAX_GAP_S
from ui.modern.navigation import NavigationArtwork, dashboard_guidance
from ui.trip import TripTracker

logger = logging.getLogger(__name__)

# Local-clock day window, used as the day/night fallback when AAOS is down.
DAY_START_HOUR = 7
NIGHT_START_HOUR = 19

# Sample the charging curve at most this often (seconds) while charging.
CHARGE_SAMPLE_INTERVAL_S = 2.0

# Temperature is on the slow OBD lane; allow missed cycles before hiding it.
TEMPERATURE_MAX_AGE_S = 60.0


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
    ("parkedTripReady", bool, False),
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
    ("socUsesBms", bool, False),
    ("socFallback", bool, False),
    ("consumptionUsesBms", bool, False),
    ("consumptionFallback", bool, False),
    ("bmsComparison", bool, False),
    ("bmsAvg66", float, -1.0),
    ("bmsAvg69", float, -1.0),
    ("bmsKwh66", float, -1.0),
    ("bmsKwh69", float, -1.0),
    ("preciseDistance", bool, False),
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
    ("chargeTimeRemainingS", int, 0),   # zero hides the estimate
    ("chargeTargetPct", float, -1.0),   # a reported 0% target is valid
    ("chargeHistory",  "QVariantList", []),   # [[BMS SoC %, AAOS charging kW], ...]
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
        self._compare_capacity = os.environ.get("EX30_TEST35") == "1"
        self.artwork = NavigationArtwork()
        self._last_navigation_display = None
        self._conn = conn_status
        self._trip = TripTracker(trip_state_path)
        self._was_driving = False
        app = QCoreApplication.instance()
        if app is not None:
            app.aboutToQuit.connect(self._flush_trip)

        # Charge-curve sampler state.
        self._charge_history: list[tuple[float, float]] = []
        self._was_in_charge = False
        self._last_charge_sample_t = None
        self._last_curve_bms_at = None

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

    def _sample_charge_history(self, d, now, fresh_bms) -> list:
        """Pair distinct DID 4801 observations with incoming AAOS power."""
        if d.is_charging and not self._was_in_charge:
            # Only demo presets provide a pre-existing trace.
            self._charge_history = list(d.charge_history)
            self._last_charge_sample_t = None
        elif not d.is_charging and self._was_in_charge:
            self._charge_history = []
        self._was_in_charge = d.is_charging

        # A held BMS sample can still be fresh enough for the main gauge.
        # It must not be plotted twice or replaced by a coarser AAOS percent.
        if (d.is_charging and not d.aaos_stale and d.charge_power_known and fresh_bms
                and (self._last_curve_bms_at is None or d.hv_soc_at > self._last_curve_bms_at)
                and (self._last_charge_sample_t is None
                     or now - self._last_charge_sample_t >= CHARGE_SAMPLE_INTERVAL_S)):
            self._charge_history.append((float(d.hv_soc), max(0.0, float(d.charge_power_kw))))
            self._last_charge_sample_t = now
            self._last_curve_bms_at = d.hv_soc_at
        return self._charge_history

    def _is_day(self, d) -> bool:
        if self.force_day is not None:
            return self.force_day
        if not d.aaos_stale:
            return not d.night_mode
        h = datetime.now().hour
        return DAY_START_HOUR <= h < NIGHT_START_HOUR

    @Slot()
    def _flush_trip(self):
        self._trip.flush()

    def _tick(self):
        d = self._shared.snapshot()
        display = self._shared.navigation_display()
        if display is not self._last_navigation_display:
            # Renewals can replace the immutable object while keeping identical bytes.
            if display != self._last_navigation_display:
                self._set("guidance", dashboard_guidance(display, self.artwork))
            self._last_navigation_display = display

        now = time.monotonic()
        obd = self._conn.obd() if self._conn else "idle"
        fresh_odo = (d.odometer_known and d.odometer_at is not None
                     and 0 <= now - d.odometer_at <= TEMPERATURE_MAX_AGE_S)
        fresh_bms = (obd == "connected" and d.hv_soc_at is not None
                     and 0 <= now - d.hv_soc_at <= BMS_MAX_GAP_S and 0 <= d.hv_soc <= 100)
        use_bms_soc = d.soc_source == "bms" and fresh_bms
        soc = d.hv_soc if use_bms_soc else d.soc
        # A held gauge can outlive a TCP session. Never use that held value
        # for trip accounting or as a fallback from BMS. Local simulations
        # populate only the canonical percentage, without a nominal basis.
        fresh_aaos_soc = (d.soc_known and not d.aaos_stale
                          and (d.soc_aaos is not None or d.nominal_soc_pct is None))
        soc_available = use_bms_soc or fresh_aaos_soc

        trip = self._trip.update(
            odometer=d.odometer,
            soc=d.nominal_soc_pct if d.nominal_soc_pct is not None else d.soc,
            regen_kwh=d.regen_kwh,
            driving=(d.gear_known and d.gear in ("D", "R", "N")
                     and d.speed_known and abs(d.speed_aaos) > .5),
            charge_port_connected=d.charge_port_connected,
            charge_state=d.charge_state,
            charge_power_kw=d.charge_power_kw if d.charge_power_known else None,
            range_m_aaos=d.range_m_aaos,
            aaos_stale=d.aaos_stale,
            pack_capacity_wh=d.pack_capacity_wh,
            usable_capacity_wh=d.current_pack_capacity_wh,
            soc_available=fresh_aaos_soc,
            aaos_energy_wh=d.soc_aaos,
            bms_soc=d.hv_soc if fresh_bms else None,
            bms_at=d.hv_soc_at,
            nominal_pack_capacity_wh=d.nominal_pack_capacity_wh,
            distance_source=d.distance_source,
            distance_epoch=d.distance_epoch,
            distance_seq=d.distance_seq,
            distance_mm=d.distance_mm,
            distance_gaps=d.distance_gaps,
            consumption_source=d.consumption_source,
            odometer_available=fresh_odo,
        )
        if d.gear_known and not d.aaos_stale:
            if self._was_driving and d.gear == "P":
                self._trip.flush()
            self._was_driving = d.gear in ("D", "R", "N")
        history = self._sample_charge_history(d, now, fresh_bms)

        self._set("gearAvailable", d.gear_known and not d.aaos_stale)
        # Publish the new value before revealing the numeral after a gap.
        speed_available = d.speed_known and not d.aaos_stale
        if not speed_available:
            self._set("speedAvailable", False)
        self._set("speed", float(d.speed))
        if speed_available:
            self._set("speedAvailable", True)
        self._set("gear", d.gear or "")
        # The receiver can corroborate Park across a handoff even when the
        # standby packet is too old to advance the trip counter. Keep only the
        # existing summary stable until its short monotonic deadline. Speed,
        # gear, live battery readings and range still follow normal freshness.
        panel_gear = d.gear if d.gear_known and not d.aaos_stale else None
        hold_trip = (self.parkedTripReady and d.aaos_stale and d.aaos_source == "none"
                     and not d.is_charging and now < d.parked_transition_until)
        self._set("parkedTripReady", hold_trip or (panel_gear == "P" and not d.is_charging))
        self._set("powerKw", float(d.power_kw))
        self._set("brakePct", max(0.0, min(1.0, float(d.brake_pct))))
        self._set("throttlePct", max(0.0, min(1.0, float(d.throttle_pct))))
        self._set("regenPct", max(0.0, min(1.0, float(d.regen_pct))))
        self._set("blindLeft", bool(d.blind_spot_left))
        self._set("blindRight", bool(d.blind_spot_right))
        self._set("blinkerLeft", bool(d.blinker_left))
        self._set("blinkerRight", bool(d.blinker_right))

        self._set("socAvailable", soc_available)
        self._set("socPct", float(soc))
        self._set("socUsesBms", use_bms_soc)
        self._set("socFallback", d.soc_source == "bms" and not use_bms_soc and fresh_aaos_soc)
        fresh_battery = d.battery_temp_at is not None and now - d.battery_temp_at <= TEMPERATURE_MAX_AGE_S
        self._set("batteryTempAvailable", fresh_battery and obd == "connected")
        self._set("ambientTempAvailable", d.ambient_temp_known and (obd == "connected" or not d.aaos_stale))
        self._set("batteryTemp", float(d.battery_temp))
        self._set("ambientTemp", float(d.ambient_temp))
        self._set("odometer", int(d.odometer))
        self._set("odometerAvailable", d.odometer_known)
        self._set("rangeKm",
                  d.range_m_aaos / 1000.0
                  if (not d.aaos_stale and d.range_known and d.range_m_aaos >= 0) else -1.0)

        self._set("isCharging", bool(d.is_charging))
        self._set("chargePowerAvailable", d.charge_power_known and not d.aaos_stale)
        self._set("chargePowerKw", float(d.charge_power_kw))
        plugged = d.is_charging and d.charge_port_connected is True and not d.aaos_stale
        self._set("chargeTimeRemainingS", (d.charge_time_remaining_s or 0) if plugged else 0)
        target = d.charge_percent_limit_pct
        self._set("chargeTargetPct", target if plugged and target is not None else -1.0)

        old = self._values["chargeHistory"]
        if len(old) != len(history) or (history and old and old[-1] != list(history[-1])):
            self._set("chargeHistory", [[float(s), float(k)] for s, k in history])

        self._set("consumedKwh", float(d.consumed_kwh))
        self._set("regenKwh", float(d.regen_kwh))
        active = "bms" if trip.uses_bms else "aaos" if trip.kwh_used is not None else "none"

        def _f(v):
            return float(v) if v is not None else -1.0

        comparison = {}
        if self._compare_capacity:
            # Same complete charge period and distance as the primary result.
            # Neither hypothetical capacity feeds back into the tracker or range.
            delta = trip.diagnostics["bms_delta_pct"] if trip.uses_bms else None
            for capacity in (66, 69):
                net = delta * capacity / 100.0 if delta is not None else None
                avg = None
                if net is not None and trip.bms_efficiency is not None and trip.bms_km:
                    avg = max(0., net) * 100. / trip.bms_km
                comparison[f"bms_{capacity}_net_kwh"] = net
                comparison[f"bms_{capacity}_kwh_per_100km"] = avg
                if not hold_trip:
                    self._set(f"bmsKwh{capacity}", max(0., net) if net is not None else -1.)
                    self._set(f"bmsAvg{capacity}", _f(avg))
            if not hold_trip:
                self._set("bmsComparison", delta is not None)

        if not hold_trip:
            self._set("preciseDistance", trip.diagnostics["distance_active"] == "precise")
            self._set("consumptionFallback", d.consumption_source == "bms" and active == "aaos")
            self._set("consumptionUsesBms", trip.uses_bms)
            self._set("tripKm", _f(trip.km))
            self._set("tripKwhUsed", _f(trip.kwh_used))
            self._set("tripEfficiency", _f(trip.efficiency_kwh_per_100km))
            self._set("tripRegenKwh", _f(trip.regen_kwh))
        self._set("rangeTo10Km", _f(trip.range_to_10_km))

        # Numeric diagnostics only. Source fields describe preference vs. the
        # fallback actually rendered, so headless checks require no test page.
        metrics = {
            "soc_source": d.soc_source,
            "consumption_source": d.consumption_source,
            "soc_active": "bms" if use_bms_soc else "aaos" if soc_available else "none",
            "consumption_active": active,
            "panel_gear": panel_gear,
            "trip_panel_hold": hold_trip,
            "charge_curve_points": len(history),
            "charge_curve_bms_pct": history[-1][0] if history else None,
            "soc_pct": soc if soc_available else None,
            "aaos_kwh_per_100km": trip.aaos_efficiency,
            "bms_kwh_per_100km": trip.bms_efficiency,
            "bms_km": trip.bms_km,
            "partial": trip.partial,
            **trip.diagnostics,
            **comparison,
        }
        if d.display_metrics != metrics:
            self._shared.update(display_metrics=metrics)

        self._set("obdState", obd)
        self._set("aaosConnected", not d.aaos_stale)
        self._set("aaosEverSeen", d.aaos_last_msg_ts > 0)
        self._set("isDay", self._is_day(d))
