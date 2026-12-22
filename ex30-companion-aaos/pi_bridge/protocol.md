# AAOS ↔ Pi Bridge Protocol

**Navigation format**: complete Maps notification presentations in Companion 1.0.9. The vehicle telemetry `hello.schema_version` remains `1`.
Companion 1.0.15 can use Wi-Fi TCP, [Bluetooth LE GATT](../../ex30-companion-runner/docs/battery_ble.md) or both. The Pi returns battery measurements when requested. Only TCP carries Maps notifications.

### Telemetry and battery settings in build 37

- On TCP, a telemetry `hello` with `battery_return: 1` opts into newline-delimited Pi responses of the form `{"type":"battery","v":1,"fields":{"bms_soc":36.31}}` about once per second. Only numeric values go to Companion. Missing readings expire.
- For BLE telemetry with Maps enabled, the separate TCP connection sends `nav_only: true` in its hello, an empty subscription list and no battery request. Only Maps and connection maintenance use that socket. TCP heartbeats on it cannot refresh vehicle data.
- `display_prefs` is a top-level integer in telemetry hello and when changed in state, even with an empty fields object. Bit 0 selects BMS charge and bit 1 selects BMS average consumption. Zero selects AAOS for both. On BLE this is optional array element 18 after the original 17 fields. The sender omits it for zero.
- In Both mode the Pi takes fresh TCP telemetry first, and the AAOS battery dashboard uses a fresh BLE return first. Each endpoint can use the other active link when its preferred source is stale.

---

## Connection

- Pi runs a TCP server on port **7878** bound to `0.0.0.0`.
- The AAOS app uses the configured Wi-Fi network for its Pi connection.
- One connection at a time. Server drops the previous connection if a new one
  arrives.
- When a usable Wi-Fi route appears, the awake bridge tries the receiver immediately. After an established session closes, it retries after one second. From build 38, failed TCP attempts back off for 2, 3 and then 5 seconds, continuing at that interval while the route is available. A route change starts a fresh attempt.
- The car shows **Connected** after TCP connects and the `hello` write succeeds. The Pi sends no application-level acknowledgment. The bridge watches for socket closure and requests a 15-second TCP timeout on unacknowledged data so it can also detect a silent link failure. Head units that reject this option use their platform TCP timeout.

## Framing

Frames are UTF-8 JSON objects terminated by a newline. Including that newline, a navigation frame can use up to 192 KiB. The limit for other frames is 4 KiB.

## Backpressure

Each TCP session queues up to 192 telemetry and heartbeat frames. When the queue fills, the producers wait for the writer. New vehicle samples continue to coalesce by property. The next connection starts with a fresh snapshot. The navigation publisher separately coalesces changes and renewals to send the latest notification state.

## Message types

### `hello` — first message after connect

```json
{
  "type": "hello",
  "ts": 1714723200000,
  "app_version": "1.0.9",
  "schema_version": 1,
  "fields_subscribed": ["speed_aaos", "soc_aaos", "gear"]
}
```

`fields_subscribed` lists properties with an available, mappable vehicle sample at the time of the handshake. A property can first appear later in a `state` frame, including after the driver grants vehicle access.

VIN/make/model are not included — the v1 cut does not include
`CAR_IDENTIFICATION` and adding it just for `hello` is out of scope.

### `state` — property update batch

Emitted on every 33 ms tick that has at least one field changed since the last
`state` frame. Coalesces multiple updates within the tick window: the latest
value per field wins. A display preference change also triggers a state frame. If nothing changed in the tick, no `state` is sent.

```json
{
  "type": "state",
  "ts": 1714723200123,
  "src": "aaos",
  "fields": {
    "speed_aaos": 13.4,
    "speed_display_aaos": 13.0,
    "soc_aaos": 72.5,
    "gear": "D",
    "gear_selected": "D",
    "parking_brake": false,
    "ignition_state": "ON",
    "charge_port_connected": false
  }
}
```

The `"src": "aaos"` tag is mandatory. Pi receiver uses it to distinguish from
OBD2-sourced updates and to log into `aaos_bridge_YYYYMMDD.jsonl` separately.

The sender stages all available values after `hello`. Later batches carry changes and the first reading after a property becomes available again. The Pi keeps the last value for fields omitted from a batch. If a previously available `charge_time_remaining_s`, `charge_percent_limit_pct` or `current_pack_capacity_wh` becomes unavailable, a delta explicitly carries JSON `null` for that field. A new connection begins with a fresh snapshot of the available properties, including unchanged values. No fields are required to run a receiver from an earlier release.

### `heartbeat` — when nothing changed for 5s

```json
{ "type": "heartbeat", "ts": 1714723205000 }
```

After 15 seconds without an accepted telemetry or connection frame, the Pi marks the AAOS vehicle feed stale. The dashboard shows a dash for speed, vehicle-reported range and live charging power, and pauses charge-curve sampling. Each field's behavior is documented in the [receiver guide](../../ex30-companion-runner/docs/aaos_bridge.md).

### `nav` — the current Google Maps navigation notification

The driver chooses a local Pi host, turns on **Google Maps navigation** and grants Android Notification Access. The Pi receiver enables this feature with `--aaos-nav`. Pair Companion 1.0.9 with the matching Pi runner. The switch authorizes sending notification content to that host, including road and destination names, distance, ETA and imagery. Upgrading from token-only directions requires a fresh opt-in.

Each active frame replaces the previous presentation in its entirety. Field names preserve where each value appeared in the Android notification. For example, if the posted title is a distance and the route summary is in subtext, the receiver gets both original strings:

```json
{"type":"nav","src":"aaos","ts":1714723202500,"active":true,"notification":{"title":"0.8 mi","text":"Exit 399 Shoreline Blvd","subText":"4 min · 1.6 mi · 1:12 PM ETA"}}
```

- `title`, `text`, `subText`, `summaryText`, `bigTitle`, `bigText`, `infoText`, `ticker`, `settingsText`, `pictureDescription`, `carTitle` and `carText` hold posted text when available. `textLines`, `renderedTexts`, `descriptions` and `actionLabels` preserve lists. An ETA can appear within the original localized summary string.
- `images` contains displayable PNGs with `source`, `width`, `height`, base64 `png` and, when available, a `resource` name. Sources include the maneuver image view, large and small icons, car-specific versions, expanded pictures, visible view images and action artwork. Each image retains its aspect ratio within 128 × 128 pixels. A receiver can draw the supplied artwork directly.
- Optional `whenMillis`, `number` and `color` preserve the notification timestamp, badge count and Android accent color. `whenMillis` describes the notification itself. Maps may publish the route ETA separately in its text.
- `extras` carries other portable scalar fields, bounded scalar lists, or nested bundles supplied by Maps. Executable Android actions, binders and private object handles stay in the Android process. A notification can supply only text, only an image, or an empty object.
- Text is limited to 1,024 UTF-16 units per value, with up to 16 items per list and 12 images. The presentation has a 175 KiB sender budget. The optional `truncated` flag marks data that exceeded a limit or could not be read. The sender reserves space for text and portable extras before adding pictures.
- Companion forwards only ongoing, non-group-summary navigation notifications from Google Maps. Removal or a change to a dismissible or non-navigation notification sends `{"type":"nav","src":"aaos","ts":1714723210000,"active":false}` when no other current route remains. An inactive frame clears the Pi presentation, regardless of whether guidance ended through arrival or cancellation.
- Maps can continue posting a current-road notification after the user exits turn-by-turn navigation. This replaces the previous step and drops its ETA and turn image. `active` describes the presence of a qualifying Maps notification.
- The sender forwards the latest complete snapshot, coalescing updates when necessary. It rechecks live notifications on reconnect and every five seconds during navigation. The Pi clears its in-memory copy on disconnect, a new session, a clear frame or 15 seconds without navigation renewal. Vehicle heartbeats do not renew it.
- The Qt drive screen displays the available distance, road, summary and guidance artwork. Selecting P shows trip and session statistics. [Dashboard examples](../../ex30-companion-runner/docs/navigation_display.md)
- Read the presentation on the Pi with `shared.navigation_display()`. It returns `None` when inactive. Otherwise `.as_dict()` returns a detached copy of the notification. Pi bridge JSONL, diagnostics and drive CSV exclude the notification.


To rerun the local protocol tests, run `python3 -m pytest tests/test_aaos_bridge.py` from `ex30-companion-runner` and `./gradlew :app:testDebugUnitTest` from `ex30-companion-aaos`. With an AAOS emulator connected, `./gradlew :app:connectedDebugAndroidTest` also exercises Android notification text, accessibility labels and bitmap capture. The receiver tests use real TCP sockets, compare text and image bytes and check the receiver logs and drive CSV for notification content.

### `goodbye` — clean disconnect (best effort)

```json
{ "type": "goodbye", "ts": 1714723210000, "reason": "parked_screen_off" }
```

The sender uses `app_destroyed`, `parked_ignition_ACC`, `parked_ignition_OFF`, `parked_ignition_LOCK` or `parked_screen_off`. When a connection breaks, the receiver may observe only the socket closing.

---

## Parked mode

The bridge goes quiet when the driver leaves, so the app never holds WiFi
or CPU awake for a locked car — and so the Pi's OBD polling (which the Pi
stops on the same signal) can't keep the vehicle network awake.

EX30 retail VHAL ignition semantics: `ON` = car unlocked/opened, `ACC` = car locked but the
vehicle network still awake, `OFF`/`LOCK` = never delivered before the
head unit suspends. So ACC is the "driver left" edge.

Enter parked when ignition ∈ {ACC, OFF, LOCK}, or — backup, VHAL-glitch
insurance — when the head-unit display turns off with no ignition change
(in that case the app first synthesizes a `state` frame with
`ignition_state: "OFF"` so the Pi still gets an explicit signal).
Exception: while `charge_port_connected` is true the bridge stays up so
the Pi can render the charging screen.

On entering parked, in order: flush the final ignition `state` frame,
send `goodbye` with a `parked_*` reason, close the socket, release the
WiFi network request, and unsubscribe every VHAL property except
IGNITION_STATE and EV_CHARGE_PORT_CONNECTED.

Ignition ON/START, screen on, or charge-port connection can wake the bridge.
On wake the bridge requests Wi-Fi and resumes monitoring the configured route. Once the receiver accepts a connection, the bridge sends `hello` and a fresh snapshot.

---

## Field map

Companion discovers each property's configuration on the running head unit. Three energy properties are optional extensions to schema 1. Older senders omit them and an older receiver can ignore them. [Vehicle properties](../docs/properties.md)

The `_aaos` suffix is appended to fields where OBD2 is also a source on the Pi
side, so the Pi can keep both streams distinct and the UI can show divergence
if it occurs. Fields without an OBD2 counterpart use the bare name.

| AAOS property | Wire field | Type | Encoding |
|---|---|---|---|
| `PERF_VEHICLE_SPEED` | `speed_aaos` | float | m/s, signed (negative = reverse) |
| `PERF_VEHICLE_SPEED_DISPLAY` | `speed_display_aaos` | float | m/s, calibrated to dash speedo |
| `EV_BATTERY_LEVEL` | `soc_aaos` | float | Wh; Pi converts to % using pack capacity |
| `EV_BATTERY_INSTANTANEOUS_CHARGE_RATE` | `battery_power_mw` | float | mW, sign-flipped from VHAL: positive = charging/regen, negative = discharging |
| `RANGE_REMAINING` | `range_m_aaos` | float | meters |
| `CURRENT_GEAR` | `gear` | string | `P`, `R`, `N`, `D`, or `UNKNOWN` |
| `GEAR_SELECTION` | `gear_selected` | string | `P`, `R`, `N`, `D`, or `UNKNOWN` |
| `PARKING_BRAKE_ON` | `parking_brake` | bool | — |
| `IGNITION_STATE` | `ignition_state` | string | `LOCK`, `OFF`, `ACC`, `ON`, `START`, `UNKNOWN` |
| `EV_CURRENT_BATTERY_CAPACITY` | `current_pack_capacity_wh` | float or null | positive current usable capacity in Wh |
| `EV_CHARGE_TIME_REMAINING` | `charge_time_remaining_s` | int or null | estimated seconds to the charge target while plugged in; zero means no estimate |
| `EV_CHARGE_PERCENT_LIMIT` | `charge_percent_limit_pct` | float or null | user-selected charge target, from 0 to 100 inclusive |
| `EV_CHARGE_PORT_CONNECTED` | `charge_port_connected` | bool | — |
| `ENV_OUTSIDE_TEMPERATURE` | `ambient_temp_aaos` | float | °C |
| `NIGHT_MODE` | `night_mode` | bool | — |
| `INFO_EV_BATTERY_CAPACITY` | `pack_capacity_wh` | float | Wh, **STATIC** — sent in the first `state` after each connect, never resent unless the head unit reboots into a different car |

Enums come over the wire as strings (the AOSP enum constant name without
prefix), not the int. Easier to debug, no version drift if AOSP renumbers.
`UNKNOWN` covers any int value the AAOS build emits that the app doesn't have
a name for (forward-compatible — Pi doesn't crash on a future enum addition).

`soc_aaos` carries the remaining energy in Wh. The sender retains `pack_capacity_wh` as the nominal capacity, sampled from the static property and included after each connect. For a head unit exposing current usable capacity, the Pi divides the remaining energy by `current_pack_capacity_wh`. It falls back to the nominal capacity when usable capacity is unavailable.

Charge duration and the user's configured charge target are independent. A sender can report either. The sender publishes a positive duration once the port is connected and withdraws it on unplug. A valid zero charge target is distinct from an unavailable target. The Pi clears session data on disconnect, and the sender stages the latest readings again after each handshake.

---

## Pi receiver responsibilities

- Bind TCP server on `0.0.0.0:7878`.
- One connection at a time; on new connect, drop old.
- Per-line JSON parse; bad lines dropped with `WARNING` log.
- Dispatch supported frame types. Apply allowlisted vehicle fields from the `state.fields` object. Validate the navigation source, active flag and notification fields before publishing a navigation update.
- Write accepted vehicle telemetry and connection events to
  `logs/aaos_bridge_YYYYMMDD.jsonl`. Keep navigation entirely in memory.
- `state.fields` → `SharedVehicleData.update(**fields)`. The Pi side is
  responsible for mapping the wire field names onto its internal schema; this
  protocol does not require Pi-side suffix stripping.
- Set `vehicle_data.aaos_stale = True` after 15 seconds without a vehicle telemetry or connection frame. The navigation timeout runs independently.

## Pi-side wall-clock sync (informative)

The Pi has no RTC battery and is offline outside the car, so it relies on
frame `ts` (epoch ms, `System.currentTimeMillis` on the sender) to discipline
its own system clock. The sender doesn't need to do anything special — just
keep emitting wall-clock `ts` in every frame. The receiver uses the timestamps from vehicle and connection frames for clock sync. [Pi clock implementation](../../ex30-companion-runner/docs/aaos_bridge.md#wall-clock-sync)

## Security notes

The bridge uses **plain TCP** over the user's local Wi-Fi network. With Nav
enabled, this connection also carries road names, ETA and notification images.
Set your own Pi access-point passphrase during installation.

Implemented:

- App-side host validation: the app refuses to connect to anything that
  isn't a private-range (RFC1918) or loopback address — checked in
  `BridgeClient` before every connect (see `docs/safety_warranty.md`).

Deferred until a future release:

- TLS with cert pinning. Cert is generated on the Pi at first boot, fingerprint
  shown on the Pi's display, user enters it once in the AAOS app's pairing screen.
- Replay protection: monotonic `ts` enforced on receiver.
