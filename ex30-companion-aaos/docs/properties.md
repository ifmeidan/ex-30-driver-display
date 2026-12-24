# AAOS vehicle properties

Companion 1.0.18 (build 40) checks permissions and the head unit’s configuration for each property independently. Available readings are mapped to the [bridge fields](../pi_bridge/protocol.md#field-map). Source selection for the gauge and trip calculations happens on the Pi.

## Original 13 properties

| Access | Permission | Properties |
|---|---|---|
| Install | `Car.PERMISSION_POWERTRAIN` | `CURRENT_GEAR`, `GEAR_SELECTION`, `IGNITION_STATE`, `PARKING_BRAKE_ON` |
| Install | `Car.PERMISSION_EXTERIOR_ENVIRONMENT` | `ENV_OUTSIDE_TEMPERATURE`, `NIGHT_MODE` |
| Install | `Car.PERMISSION_CAR_INFO` | `INFO_EV_BATTERY_CAPACITY` |
| Install | `Car.PERMISSION_ENERGY_PORTS` | `EV_CHARGE_PORT_CONNECTED` |
| Runtime | `Car.PERMISSION_ENERGY` | `EV_BATTERY_INSTANTANEOUS_CHARGE_RATE`, `EV_BATTERY_LEVEL`, `RANGE_REMAINING` |
| Runtime | `Car.PERMISSION_SPEED` | `PERF_VEHICLE_SPEED`, `PERF_VEHICLE_SPEED_DISPLAY` |

## Optional energy properties

Each uses `Car.PERMISSION_ENERGY`. The first four map to nullable fields. Charge state travels in the [trip extension](../pi_bridge/protocol.md#trip-and-speed-extensions). Older head units can continue supplying the original fields.

| Property | Accepted readings and purpose |
|---|---|
| `EV_CURRENT_BATTERY_CAPACITY` | Positive usable Wh for the AAOS charge gauge. The BMS consumption calculation uses nominal capacity from `INFO_EV_BATTERY_CAPACITY`. |
| `EV_CHARGE_TIME_REMAINING` | Raw time to target. The EX30 Pi runner interprets this as minutes. Positive estimates are sent while connected. Zero means no estimate. |
| `EV_CHARGE_PERCENT_LIMIT` | Charge target from 0 to 100%. |
| `EV_CHARGE_CURRENT_DRAW_LIMIT` | Configured limit from 0 to 200 A. |
| `EV_CHARGE_STATE` | Integer 0–4, or unavailable. The Pi uses this separately from plug presence to identify charge periods. |

## Sampling

Static properties are read once per registration. On-change properties use callbacks. For continuous properties, `CarPropertyService` requests the lower of the following cap and the head unit’s maximum, subject to its minimum rate.

| Property | Requested cap (Hz) |
|---|---|
| `PERF_VEHICLE_SPEED`, `PERF_VEHICLE_SPEED_DISPLAY` | 10 |
| `EV_BATTERY_INSTANTANEOUS_CHARGE_RATE` | 30 |
| `EV_BATTERY_LEVEL`, `EV_CHARGE_TIME_REMAINING`, `RANGE_REMAINING`, `ENV_OUTSIDE_TEMPERATURE` | 0.5 |
| Other continuous properties | 1 |

The distance counter uses raw speed and VHAL timestamps before the 33 ms TCP coalescing step. Equal speeds at different timestamps still advance the counter. Both speed properties accept finite readings from −100 to 100 m/s. Only the calibrated display property drives the Pi speedometer.

When the bridge sleeps, only ignition and charge-port subscriptions remain active. Companion clears transient speed, gear, range, energy, power and charge-state readings along with the optional energy fields. [Android vehicle property reference](https://developer.android.com/reference/android/car/VehiclePropertyIds)
