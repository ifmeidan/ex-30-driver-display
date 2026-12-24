"""Shared vehicle data model — written by the poller, read by the UI.

Thread safety: all access goes through snapshot() / update() which hold
a lightweight threading.Lock.  The poller writes individual fields via
update(); the UI grabs an immutable snapshot on each paint frame.
"""

from __future__ import annotations

import copy
import threading
import time
from dataclasses import dataclass, field
from typing import TYPE_CHECKING

if TYPE_CHECKING:
    from aaos_bridge.navigation_display import NavigationDisplay


# Reject separated voltage/current readings and avoid extending power
# estimates through a Bluetooth outage or a sleep/wake transition.
BMS_MAX_SKEW_S = 1.25
BMS_MAX_GAP_S = 6.0


@dataclass(frozen=True)
class BmsEnergy:
    """Session counters from the single OBD poller, independent of AAOS."""
    at: float
    consumed_kwh: float
    recovered_kwh: float


@dataclass
class VehicleData:
    """All vehicle state consumed by the display."""

    # ── Shared ─────────────────────────────────────────────
    battery_temp: float = 0.0       # °C  (HV battery)
    soc: float = 0.0                # %   (display SoC)
    hv_soc: float = 0.0             # %   (raw BMS SoC)
    hv_soc_at: float | None = None  # monotonic time, including a valid 0%
    bms_energy: BmsEnergy | None = None
    soc_source: str = "aaos"        # retained for compatibility with legacy display status
    consumption_source: str = "aaos"
    distance_source: str = "odo"  # preference only. DD01 remains the fallback.
    charge_state: int | None = None  # EV_CHARGE_STATE, independent of plug presence
    distance_epoch: int | None = None  # random AAOS accumulator session
    distance_seq: int | None = None
    distance_mm: int | None = None  # cumulative, never a per-packet increment
    distance_gaps: int | None = None
    display_metrics: dict = field(default_factory=dict)  # immutable by convention, local diagnostics
    ambient_temp: float = 0.0       # °C
    odometer: int = 0               # km
    is_charging: bool = False

    # ── Drive ──────────────────────────────────────────────
    speed: int = 0                  # km/h
    gear: str = ''                  # R / P / N / D / '' (empty = unknown)
    brake_pct: float = 0.0          # 0.0–1.0
    throttle_pct: float = 0.0       # 0.0–1.0  (derived from power_kw)
    regen_pct: float = 0.0          # 0.0–1.0  (derived from power_kw)
    power_kw: float = 0.0           # kW  (positive = draw, negative = regen)
    consumed_kwh: float = 0.0       # trip kWh consumed (integrated)
    regen_kwh: float = 0.0          # trip kWh recovered (integrated)
    blind_spot_left: bool = False
    blind_spot_right: bool = False
    blinker_left: bool = False
    blinker_right: bool = False

    # ── Charging ───────────────────────────────────────────
    charge_power_kw: float = 0.0
    charge_history: list = field(default_factory=list)  # [(soc_pct, kw), ...]

    # ── HV system ──────────────────────────────────────────
    hv_voltage: float = 0.0         # V
    hv_current: float = 0.0         # A

    # ── AAOS bridge ──────────────────────────────────────
    # Populated by aaos_bridge.receiver from AAOS app frames per
    # ex30-companion-aaos/pi_bridge/protocol.md. Field names mirror the wire schema 1:1
    # so the receiver can call update(**fields) directly. _aaos suffix
    # marks fields with an OBD2 counterpart (kept distinct so divergence
    # is observable); bare names have no OBD2 source.
    aaos_stale: bool = True                # True until first frame; flipped
                                           # back to True after >15s silence.
    aaos_last_msg_ts: float = 0.0          # epoch seconds, last frame received
    aaos_source: str = "none"              # receiver-owned metadata, never accepted on the wire
    parked_transition_until: float = 0.0   # monotonic, parked Trip summary only
    speed_aaos: float = 0.0                # m/s (signed; negative = reverse)
    speed_ns: int | None = None            # VHAL raw speed measurement time, TCP only
    speed_display_aaos: float = 0.0        # m/s, dash-calibrated
    soc_aaos: float | None = None          # reported remaining energy (Wh) in the current session
    battery_power_mw: float = 0.0          # raw VHAL mW: +charge/regen, -discharge
                                           # (AAOS v0.1.6 flips Volvo's inverted sign
                                           # so this matches the VHAL spec). The
                                           # receiver derives canonical `power_kw`,
                                           # throttle/regen pct, and energy integrals
                                           # from this.
    range_m_aaos: float = 0.0              # m
    gear_selected: str = ''                # P/R/N/D/UNKNOWN
    parking_brake: bool = False
    ignition_state: str = ''               # LOCK/OFF/ACC/ON/START/UNKNOWN
    # charge_port_open dropped — retail VHAL never flips it on the real EX30.
    charge_port_connected: bool | None = None
    charge_time_remaining_s: int | None = None
    charge_percent_limit_pct: float | None = None
    charge_current_limit_a: float | None = None  # user-selected AC limit
    ambient_temp_aaos: float = 0.0         # °C
    night_mode: bool = False
    nominal_pack_capacity_wh: float | None = None   # INFO_EV_BATTERY_CAPACITY sample
    current_pack_capacity_wh: float | None = None   # EV_CURRENT_BATTERY_CAPACITY sample
    pack_capacity_wh: float | None = None  # vehicle-reported basis for the trip percentage
    nominal_soc_pct: float | None = None  # keep existing charge-to-charge trip baselines on their original basis

    battery_temp_at: float | None = None  # monotonic time of the last OBD temperature reading
    gear_known: bool = False
    speed_known: bool = False
    soc_known: bool = False
    range_known: bool = False
    charge_power_known: bool = False
    odometer_known: bool = False
    odometer_at: float | None = None
    ambient_temp_known: bool = False     # AAOS sends changes only, including the initial value


class SharedVehicleData:
    """Thread-safe wrapper around VehicleData.

    Poller thread calls update() to set fields.
    UI thread calls snapshot() to get a frozen copy for rendering.
    """

    def __init__(self):
        self._data = VehicleData()
        self._lock = threading.Lock()
        # Kept outside vehicle snapshots so telemetry exporters never see route details.
        self._navigation_display: NavigationDisplay | None = None

    def navigation_display(self) -> NavigationDisplay | None:
        """Read the latest Maps notification. None means no current presentation."""
        with self._lock:
            return self._navigation_display

    def replace_navigation_display(self, display: NavigationDisplay | None) -> None:
        with self._lock:
            self._navigation_display = display

    def update(self, **kwargs) -> None:
        """Set one or more fields atomically."""
        with self._lock:
            if "hv_soc" in kwargs:
                self._data.hv_soc_at = time.monotonic()
            if "battery_temp" in kwargs:
                self._data.battery_temp_at = time.monotonic()
            if "gear" in kwargs:
                self._data.gear_known = True
            if "speed" in kwargs:
                self._data.speed_known = True
            if "soc" in kwargs:
                self._data.soc_known = True
            if "range_m_aaos" in kwargs:
                self._data.range_known = True
            if "charge_power_kw" in kwargs:
                self._data.charge_power_known = True
            if "odometer" in kwargs:
                self._data.odometer_known = True
                self._data.odometer_at = time.monotonic()
            if "ambient_temp" in kwargs:
                self._data.ambient_temp_known = True
            for key, value in kwargs.items():
                setattr(self._data, key, value)

    def snapshot(self) -> VehicleData:
        """Return a shallow copy for the UI to read without holding the lock."""
        with self._lock:
            return copy.copy(self._data)

    def get(self, field_name: str):
        """Read a single field (for poller-internal use like energy integration)."""
        with self._lock:
            return getattr(self._data, field_name)
