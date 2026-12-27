"""Version 1 vehicle fields shared by TCP and the optional BLE transport."""

import math


# Keep this order in sync with the Android BLE client. The TCP schema uses
# the same names, with display_prefs and trip outside the vehicle fields.
VEHICLE_FIELDS = (
    "speed_aaos", "speed_display_aaos", "soc_aaos", "battery_power_mw",
    "range_m_aaos", "gear", "gear_selected", "parking_brake", "ignition_state",
    "charge_port_connected", "ambient_temp_aaos", "night_mode", "pack_capacity_wh",
    "current_pack_capacity_wh", "charge_time_remaining_s", "charge_percent_limit_pct",
    "charge_current_limit_a",
)
GEARS = {"P", "R", "N", "D", "UNKNOWN"}
IGNITIONS = {"LOCK", "OFF", "ACC", "ON", "START", "UNKNOWN"}
INT_MAX = 2_147_483_647


def valid_field(name: str, value: object) -> bool:
    if name in ("gear", "gear_selected"):
        return type(value) is str and value in GEARS
    if name == "ignition_state":
        return type(value) is str and value in IGNITIONS
    if name in ("parking_brake", "night_mode", "charge_port_connected"):
        return type(value) is bool
    if name == "charge_time_remaining_s":
        return type(value) is int and 0 <= value <= INT_MAX
    if type(value) not in (float, int) or not -2**31 <= value <= 2**31:
        return False
    if name in ("speed_aaos", "speed_display_aaos"):
        return -100 <= value <= 100  # same m/s range as the AAOS producer
    return math.isfinite(value)


def trip_values(value: object) -> dict | None:
    """Validate one complete charge/distance extension, never a partial counter."""
    if not isinstance(value, list) or len(value) != 6:
        return None
    precise, charge, epoch, seq, mm, gaps = value
    if type(precise) is not int or precise not in (0, 1):
        return None
    if charge is not None and (type(charge) is not int or not 0 <= charge <= 4):
        return None
    counters = (epoch, seq, mm, gaps)
    if any(n is not None for n in counters):
        if not all(type(n) is int and 0 <= n <= INT_MAX for n in counters) or epoch == 0:
            return None
    return dict(distance_source="precise" if precise else "odo", charge_state=charge,
                distance_epoch=epoch, distance_seq=seq, distance_mm=mm, distance_gaps=gaps)


def active_sources(metrics: dict, channel: str) -> list[int]:
    """Non-sensitive status for the AAOS settings page. Zero means unavailable."""
    source = {"aaos": 1, "bms": 2}
    return [
        source.get(metrics.get("soc_active"), 0),
        source.get(metrics.get("consumption_active"), 0),
        {"odo": 1, "precise": 2}.get(metrics.get("distance_active"), 0),
        {"tcp": 1, "ble": 2}.get(channel, 0),
    ]
