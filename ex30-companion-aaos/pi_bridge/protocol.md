# AAOS ↔ Pi Bridge Protocol

Companion **1.0.19 (build 41)** uses schema **1** over Wi-Fi TCP, [Bluetooth LE GATT](../../ex30-companion-runner/docs/battery_ble.md) or both. Only TCP carries Maps notifications. The build 39 extensions leave the original vehicle field names and BLE slot order intact.

## Transport selection

- **Wi-Fi** carries vehicle telemetry and battery replies. A telemetry `hello` with `battery_return: 1` requests a snapshot about once per second. A typical response is `{"type":"battery","v":1,"_trip":1,"fields":{"bms_soc":36.31,"_active":[2,1,2,1]}}`. The optional `_trip` flag advertises trip support. Companion displays only recognized numeric readings in range.
- **Bluetooth LE** carries full vehicle snapshots and battery replies. When Maps sharing is on, a separate TCP `hello` sets `nav_only: true`, leaves `fields_subscribed` empty and omits battery and display options. That socket cannot refresh vehicle data.
- **Both** gives fresh TCP vehicle data priority on the Pi. A new connection needs a valid vehicle field in a `state` before taking over from BLE. A `hello`, heartbeat or settings change alone leaves BLE in control. On the head unit, each battery reply replaces that link’s previous snapshot. Companion prefers BLE and falls back to Wi-Fi. Replies expire after 4.5 seconds.

### Battery source feedback

The runner’s `dashboard()` supplies the same numeric battery readings and optional `_active` array on both links. TCP places `_active` inside `fields`, with `_trip` at the frame root. BLE places both at the root of the decoded reply. The four integers report the Pi’s active sources in order. Zero means unavailable in any position.

| Position | 1 | 2 |
|---|---|---|
| Main charge gauge | AAOS | BMS (legacy receivers only) |
| Average consumption | AAOS | BMS |
| Distance | Odometer | Precise |
| Pi vehicle feed | TCP | BLE |

For example, `[1,2,2,1]` reports AAOS charge, BMS consumption, precise distance and TCP telemetry. A BLE battery reply can report TCP as the active vehicle feed. Companion hides the source summary for missing or malformed feedback. The driver’s saved preferences remain unchanged.

## Connection

- Pi runs a TCP server on port **7878** bound to `0.0.0.0`.
- The AAOS app uses the configured Wi-Fi network for its Pi connection.
- One connection at a time. Server drops the previous connection if a new one
  arrives.
- When a usable Wi-Fi route appears, the awake bridge tries the receiver immediately. After an established session closes, it retries after one second. Failed TCP attempts back off for 2, 3 and then 5 seconds, continuing at that interval while the route is available. A route change starts a fresh attempt.
- The car shows **Connected** after TCP connects and the `hello` write succeeds. The Pi sends no application-level acknowledgment. The bridge watches for socket closure and requests a 15-second TCP timeout on unacknowledged data so it can also detect a silent link failure. Head units that reject this option use their platform TCP timeout.

## Framing

Frames are UTF-8 JSON objects terminated by a newline. Including that newline, a navigation frame can use up to 192 KiB. Other frames from Companion allow 4 KiB including the newline. Pi battery replies allow 2,048 bytes before the newline.

## Backpressure

Each TCP session queues up to 192 telemetry and heartbeat frames. When the queue fills, the producers wait for the writer. New vehicle samples continue to coalesce by property. The next connection starts with a fresh snapshot. The navigation publisher separately coalesces changes and renewals to send the latest notification state.

## Message types

### `hello` — first message after connect

```json
{
  "type": "hello",
  "ts": 1714723200000,
  "app_version": "1.0.19",
  "schema_version": 1,
  "battery_return": 1,
  "display_prefs": 0,
  "fields_subscribed": ["speed_aaos", "speed_display_aaos", "soc_aaos", "gear", "charge_port_connected"]
}
```

`fields_subscribed` lists properties with an available, mappable vehicle sample at the time of the handshake. A property can first appear later in a `state` frame, including after the driver grants vehicle access.

The sender omits VIN, make and model. Build 41 sends `display_prefs` as 0 for AAOS consumption or 2 for BMS consumption. The updated Pi accepts 0–3 for compatibility and ignores the legacy gauge bit (bit 0). The charge gauge always follows AAOS. A change sends the new value at the top level of a `state`, including an explicit zero.

### `state` — property update batch

After `hello`, Companion immediately queues available vehicle data ahead of heartbeats and gives it priority over navigation for the first 33 ms. The first snapshot has `full: true`. If no fields are available yet, the snapshot waits for data. The Wi-Fi log measures the first nonempty vehicle write from writer startup.

Later batches coalesce to the latest sample per field every 33 ms. A new raw speed timestamp counts even at constant speed. A preference or trip change can produce an empty `fields` object.

```json
{
  "type": "state",
  "ts": 1714723200123,
  "src": "aaos",
  "full": true,
  "speed_ns": 4123456789000,
  "trip": [1, 3, 71354, 205, 128400, 0],
  "fields": {
    "speed_aaos": 13.4,
    "speed_display_aaos": 13.0,
    "soc_aaos": 47850,
    "gear": "D",
    "charge_port_connected": false
  }
}
```

Companion tags batches with `"src":"aaos"`. The Pi treats the first valid vehicle batch on a socket as a complete snapshot even when an older sender omits `full`. A full snapshot withdraws missing readings. A later delta keeps omitted readings on that socket. When returning from BLE on an existing socket, TCP can restore its own retained settings and readings. Speed, power and remaining charge time require fresh samples.

Losing a regular vehicle property triggers another full snapshot. A delta can explicitly withdraw `current_pack_capacity_wh`, `charge_time_remaining_s`, `charge_percent_limit_pct` or `charge_current_limit_a` with JSON `null`. After the last property disappears, an empty full snapshot clears the seeded TCP readings.

### Trip and speed extensions

Earlier TCP receivers can ignore these top-level additions. The current receiver uses the odometer when a full snapshot lacks a valid `trip`. The [BLE exchange](../../ex30-companion-runner/docs/battery_ble.md#wire-format) negotiates the same trip array.

- `speed_ns` accompanies `speed_aaos` on TCP when a positive VHAL sample timestamp is available. It measures monotonic nanoseconds on the head unit. Wall-clock synchronization uses `ts` in epoch milliseconds.
- `trip` is `[precise, charge, epoch, seq, mm, gaps]`. The first integer selects odometer (0, default) or precise distance (1). `charge` carries `EV_CHARGE_STATE` as unknown (0), charging (1), full (2), stopped (3), error (4) or `null` if unavailable. Plug presence remains separate.
- The last four slots are either all `null` or all nonnegative 32-bit signed integers. A positive random `epoch` identifies the accumulator. Each accepted sample advances `seq`. The cumulative millimetres `mm` and interruption count `gaps` are shared across TCP and BLE.
- Companion integrates absolute raw speed between VHAL samples, splitting reversals at zero. It ignores duplicate or older positive timestamps. Missing or invalid speed, missing timing or an interval over two seconds breaks continuity. The Pi uses counter differences and [checks distance against DD01](../../ex30-companion-runner/docs/pid_map.md#distance-and-calibration).

### `heartbeat` — when nothing changed for 5s

```json
{ "type": "heartbeat", "ts": 1714723205000 }
```

Since build 40, Companion resends the available display speed alongside raw speed deltas. Only the timestamped raw value contributes to the cumulative distance.

With both transports enabled, the Pi keeps the latest authenticated BLE snapshot in memory. A fresh eligible sample can take over on TCP closure or after 0.5 seconds without TCP progress. A frozen speed expires after three seconds. Other TCP telemetry expires after 15 seconds of silence. BLE snapshots expire after three seconds. Navigation and settings-only updates cannot renew these timers. The dashboard shows a dash for speed, vehicle-reported range and live charging power, and pauses charge-curve sampling. Each field's behavior is documented in the [receiver guide](../../ex30-companion-runner/docs/aaos_bridge.md).

### `nav` — the current Google Maps navigation notification

The driver chooses a local Pi host, turns on **Google Maps navigation** and grants Android Notification Access. The Pi receiver enables this feature with `--aaos-nav`. Complete notification presentations were introduced in Companion 1.0.9. The switch authorizes sending notification content to that host, including road and destination names, distance, ETA and imagery. Upgrading from token-only directions requires a fresh opt-in.

Each active frame replaces the previous presentation in its entirety. Field names preserve where each value appeared in the Android notification. This example carries the distance in the title and the route summary in subtext.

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

Run `python3 -m pytest tests/test_aaos_bridge.py tests/test_battery_bridge.py tests/test_ble_battery.py` from `ex30-companion-runner` and `./gradlew :app:testDebugUnitTest` from `ex30-companion-aaos`. With an AAOS emulator connected, `./gradlew :app:connectedDebugAndroidTest` also exercises Android notification text, accessibility labels and bitmap capture. The receiver tests use real TCP sockets, compare text and image bytes and check the receiver logs and drive CSV for notification content.

### `goodbye` — clean disconnect (best effort)

```json
{ "type": "goodbye", "ts": 1714723210000, "reason": "parked_screen_off" }
```

The sender uses `app_destroyed`, `parked_ignition_ACC`, `parked_ignition_OFF`, `parked_ignition_LOCK` or `parked_screen_off`. When a connection breaks, the receiver may observe only the socket closing.

---

## Parked mode

On the tested EX30, unlocking produced ignition `ON` and locking produced `ACC` before the head unit suspended. Companion parks the bridge on `ACC`, `OFF`, `LOCK` or screen-off. A connected charge port takes precedence and keeps the bridge active while the head unit allows it.

On entering parked mode, Companion allows a final ignition update, attempts `goodbye`, closes TCP and releases its Wi-Fi request. For a screen-off transition it first attempts a synthetic `ignition_state: "OFF"` on telemetry sockets. Only ignition and charge-port subscriptions remain. Transient readings and optional energy samples are cleared.

Once awake, Companion resumes the selected transports. A new telemetry socket starts with `hello` and a fresh snapshot.

---

## Field map

Companion discovers each property's configuration on the running head unit. Four optional energy fields extend the original 13. Charge state travels separately in `trip`. [Vehicle properties](../docs/properties.md)

The `_aaos` suffix is appended to fields where OBD2 is also a source on the Pi
side, so the Pi can keep both streams distinct and the UI can show divergence
if it occurs. Fields without an OBD2 counterpart use the bare name.

| AAOS property | Wire field | Type | Encoding |
|---|---|---|---|
| `PERF_VEHICLE_SPEED` | `speed_aaos` | float | m/s, signed (negative = reverse) |
| `PERF_VEHICLE_SPEED_DISPLAY` | `speed_display_aaos` | float | m/s, calibrated to dash speedo |
| `EV_BATTERY_LEVEL` | `soc_aaos` | float | remaining energy in Wh |
| `EV_BATTERY_INSTANTANEOUS_CHARGE_RATE` | `battery_power_mw` | float | mW, inverted from the tested EX30 VHAL. Positive indicates charging or regen, negative indicates discharge |
| `RANGE_REMAINING` | `range_m_aaos` | float | meters |
| `CURRENT_GEAR` | `gear` | string | `P`, `R`, `N`, `D`, or `UNKNOWN` |
| `GEAR_SELECTION` | `gear_selected` | string | `P`, `R`, `N`, `D`, or `UNKNOWN` |
| `PARKING_BRAKE_ON` | `parking_brake` | bool | — |
| `IGNITION_STATE` | `ignition_state` | string | `LOCK`, `OFF`, `ACC`, `ON`, `START`, `UNKNOWN` |
| `EV_CURRENT_BATTERY_CAPACITY` | `current_pack_capacity_wh` | float or null | positive current usable capacity in Wh |
| `EV_CHARGE_TIME_REMAINING` | `charge_time_remaining_s` | int or null | Raw estimate while plugged in. The legacy name is retained. The EX30 runner converts minutes once on receipt. Use `--charge-time-unit seconds` for a sender reporting seconds. Zero means no estimate |
| `EV_CHARGE_PERCENT_LIMIT` | `charge_percent_limit_pct` | float or null | user-selected charge target, from 0 to 100 inclusive |
| `EV_CHARGE_CURRENT_DRAW_LIMIT` | `charge_current_limit_a` | float or null | configured current limit, 0–200 A |
| `EV_CHARGE_PORT_CONNECTED` | `charge_port_connected` | bool | — |
| `ENV_OUTSIDE_TEMPERATURE` | `ambient_temp_aaos` | float | °C |
| `NIGHT_MODE` | `night_mode` | bool | — |
| `INFO_EV_BATTERY_CAPACITY` | `pack_capacity_wh` | float | nominal Wh, included in full snapshots when available |

Gear and ignition use string names. Unrecognized values map to `UNKNOWN`. The speedometer uses only `speed_display_aaos`. The Pi calculates AAOS charge percentage from `soc_aaos` in Wh divided by usable capacity, falling back to vehicle-reported nominal capacity. Missing energy or both capacities leaves the charge gauge unavailable. [Charge and consumption calculations](../../ex30-companion-runner/docs/pid_map.md#charge-and-consumption)

Charge duration and the user's configured charge target are independent. A sender can report either. The sender publishes a positive duration once the port is connected and withdraws it on unplug. A valid zero charge target is distinct from an unavailable target. The Pi clears session data on disconnect, and the sender stages the latest readings again after each handshake.

---

## Pi receiver responsibilities

The receiver validates vehicle fields against the [shared schema](../../ex30-companion-runner/aaos_bridge/telemetry.py) and publishes readings, validity and source together. It logs accepted TCP telemetry and connection events to `logs/aaos_bridge_YYYYMMDD.jsonl`, omitting `trip` and navigation. The separate optional [battery diagnostics](../../ex30-companion-runner/docs/pid_map.md#trip-diagnostics) include the counter and charge state.

## Pi-side wall-clock sync (informative)

The Pi uses the wall-clock `ts` in accepted TCP vehicle and connection frames to correct its clock. Navigation and BLE snapshots do not supply clock updates. [Pi clock implementation](../../ex30-companion-runner/docs/aaos_bridge.md#wall-clock-sync)

## Security notes

The bridge uses **plain TCP** over the user's local Wi-Fi network. With Nav
enabled, this connection also carries road names, ETA and notification images.
Set your own Pi access-point passphrase during installation.

Companion resolves the host on the selected route and accepts only site-local or loopback addresses. TCP has no TLS or replay protection. The [BLE link](../../ex30-companion-runner/docs/battery_ble.md#wire-format) authenticates each exchange.
