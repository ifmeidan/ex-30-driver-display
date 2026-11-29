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


@dataclass
class VehicleData:
    """All vehicle state consumed by the display."""

    # ── Shared ─────────────────────────────────────────────
    battery_temp: float = 0.0       # °C  (HV battery)
    soc: float = 0.0                # AAOS Wh / nominal capacity, kept for trip baselines
    soc_capacity_wh: float = 0.0   # nominal or configured capacity used for soc
    soc_display: float | None = None  # VCFRONT D901, dashboard-calibrated integer %
    soc_display_at: float | None = None  # monotonic time of last valid D901
    hv_soc: float = 0.0             # %   (raw BMS SoC)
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
    speed_aaos: float = 0.0                # m/s (signed; negative = reverse)
    speed_display_aaos: float = 0.0        # m/s, dash-calibrated
    soc_aaos: float | None = None          # remaining energy in Wh, including a genuine zero
    usable_capacity_wh: float = 0.0        # EV_CURRENT_BATTERY_CAPACITY, optional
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
    charge_port_connected: bool = False
    ambient_temp_aaos: float = 0.0         # °C
    night_mode: bool = False
    pack_capacity_wh: float = 0.0          # Wh, INFO_EV_BATTERY_CAPACITY,
                                           # STATIC — populated once on connect,
                                           # used by receiver for soc% conversion.

    battery_temp_at: float | None = None  # monotonic time of the last OBD temperature reading
    gear_known: bool = False
    speed_known: bool = False
    soc_known: bool = False
    range_known: bool = False
    charge_power_known: bool = False
    odometer_known: bool = False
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
            if "soc_display" in kwargs:
                self._data.soc_display_at = time.monotonic() if kwargs["soc_display"] is not None else None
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
