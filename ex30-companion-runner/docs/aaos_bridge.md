# AAOS Bridge

The EX30 head unit runs the Android Automotive companion app
(`ex30-companion-aaos/` in this repository) that subscribes to vehicle
properties via the `CarPropertyManager` API and pushes them to the Pi
over TCP. This is the Pi-side receiver.

The sender and receiver use the [AAOS bridge protocol](../../ex30-companion-aaos/pi_bridge/protocol.md).

## Module

`aaos_bridge/receiver.py` — `AaosBridgeReceiver(shared, host, port,
log_dir, stale_after_s, pack_capacity_wh)`. Started by `main.py`; runs in a
daemon thread.

- TCP server on `0.0.0.0:7878`, single connection (drops the previous on
  a new connect — matches protocol).
- Line-delimited UTF-8 JSON. Each telemetry frame accepts up to 4 KiB including its newline. Navigation frames accept up to 192 KiB to carry Maps imagery.
- Whitelist of allowed wire fields enforced before any `setattr` on
  `VehicleData`, so a future schema bump can never silently set arbitrary
  attributes.
- Accepted vehicle telemetry is appended to
  `logs/aaos_bridge_YYYYMMDD.jsonl` for offline replay.
- After 15s without a telemetry frame (heartbeat, state, etc.), `aaos_stale`
  flips back to `True`.

## Field mapping — AAOS is the live source when connected

Schema 1 telemetry includes the original 13 fields plus three optional readings for current usable capacity, charging time and charge target. The receiver stores the original readings and derives display values in `SharedVehicleData`.

1. **Raw `_aaos`-suffixed fields** for divergence diagnostics:
   `speed_aaos`, `soc_aaos` (Wh), `ambient_temp_aaos`, etc. These mirror
   the wire schema 1:1 in their native units.

2. **Canonical OBD-shared fields** — the receiver also writes the same
   data, unit-converted, onto the fields the UI was already binding to:

   | Wire field                                       | Canonical field      | Conversion                          |
   |--------------------------------------------------|----------------------|-------------------------------------|
   | `speed_display_aaos` (m/s), display-only         | `speed` (km/h)       | `round(m/s × 3.6)`                  |
   | `soc_aaos` (Wh)                                  | `soc` (%)            | `100 × Wh / selected capacity`       |
   | `ambient_temp_aaos`                              | `ambient_temp`       | identity (both °C)                  |
   | `gear`                                           | `gear`               | identity                            |
   | `charge_port_connected` (bool)                   | `is_charging`        | identity (drives the charging UI)   |
   | `battery_power_mw` (signed mW)                   | `charge_power_kw`    | mW ÷ 1e6 (signed; + = charging/regen) |

   The dashboard first uses `current_pack_capacity_wh` (`EV_CURRENT_BATTERY_CAPACITY`),
   then `pack_capacity_wh` (`INFO_EV_BATTERY_CAPACITY`), then the configured
   fallback (66,000 Wh by default). Energy or capacity updates can recalculate
   SoC. Only energy from the same live session can trigger a calculation.
   For example, 41,665 Wh ÷ 64,100 Wh displays 65%. An older Companion
   supplying only the 66,000 Wh nominal capacity displays 63% for that energy.
   The runner holds the last displayed SoC through an outage. On the same
   socket, unchanged measurements of capacity, plug state and charge target
   can resume with the next battery message. The receiver requires fresh
   energy to calculate SoC and a fresh estimate to show remaining charge
   time. A new connection starts with no observations.

   Trip energy continues to use nominal-normalized SoC so earlier persisted
   trip baselines remain comparable. A change in usable capacity alone can
   move the displayed SoC but cannot consume trip energy. The reserve distance
   subtracts 10% of the usable pack when available.

   Notes:
   - **Speed is display-only (no fallback)**: AOSP's `PERF_VEHICLE_SPEED`
     is the raw wheel-speed value; `PERF_VEHICLE_SPEED_DISPLAY` is the
     calibrated number the dashboard speedometer shows (slightly higher
     than truth, by Volvo's own bias). The displayed `speed` is fed
     **only** from `speed_display_aaos` so the screen always matches the
     car's own speedometer. The raw `speed_aaos` is recorded in the
     `_aaos` namespace for divergence diagnostics but **must never** drive
     the display — it arrives at a higher cadence than the calibrated copy,
     so any fallback makes the digits bounce between sources. A frame that
     omits the calibrated value just leaves the last shown speed in place.
     (This fallback was intentionally removed; do not re-add it.) If the
     bridge goes stale entirely, the UI blanks the numeral to `–` rather
     than leave a frozen value on screen.
   - **Charging trigger**: the screen swap (drive ↔ charging) is driven by
     `is_charging`, which AAOS sets from `charge_port_connected`. Plug in
     the cable → screen flips, regardless of whether the car is actively
     drawing power yet.

### UI bindings driven by AAOS

- **Speed numeral**: `d.speed` (canonical, fed from `speed_display_aaos`).
- The charge percentage and horizontal bar use `d.soc`, derived from `soc_aaos`.
- The footer shows the car’s range to 0% alongside the trip computer’s estimate to 10%. A stale or missing car range appears as a dash.
- **Theme** (`_is_day`): when the bridge is fresh, `night_mode` from the
  head unit is the source of truth. When the bridge is stale, falls back
  to the local clock (`DAY_START_HOUR..NIGHT_START_HOUR`).
- **Drive ↔ charging screen swap**: `d.is_charging` (canonical, fed from
  `charge_port_connected`).
- The EX30 dashboard interprets the raw `charge_time_remaining_s` value as whole minutes. A wire value of `153` stays `153` in the bridge JSONL and appears as **2 h 33 min remaining** on the charging screen. For a head unit or emulator that supplies AAOS-standard seconds, launch the dashboard with `--charge-time-unit seconds`. The standalone receiver defaults to seconds and accepts `--charge-time-unit minutes` for an EX30.
- A valid `charge_percent_limit_pct` shows the car's target. The target and time are optional and visible only with a confirmed plug and live cabin link. A zero duration clears the estimate.
- Charging power comes from `d.charge_power_kw`, derived from `battery_power_mw`. It shows a dash and pauses curve sampling while the cabin feed is stale.

The UI never branches on AAOS vs OBD — it just reads the canonical
field. The receiver and the poller cooperate via `aaos_stale` to make
sure exactly one of them is the writer at any moment.

## OBD2 suppression while AAOS is fresh — and what "takeover" really covers

The poller (`obd2/poller._push_to_shared`) consults `aaos_stale` and skips
writes for fields AAOS provides — so the slower OBD path doesn't clobber a
freshly-arrived bridge value between ticks. Fields with no AAOS
counterpart (`battery_temp`, `hv_voltage`, `hv_current`, `odometer`,
`brake_pct`) keep flowing from OBD2 unchanged regardless of bridge state.

When AAOS goes stale (no frames for 15 s) the suppression lifts, but that
only matters for fields the poller is actually polling. Be precise about
what happens per field:

- **Power / regen gauge + session energy — real hot standby.** The poller
  reads HV current and voltage (BECM, MEDIUM lane) the whole time and
  keeps its own energy integrators running, so when the bridge goes stale
  it takes over within a poll cycle, without a discontinuity.
- **Speed — no fallback, by design.** The OBD speed DID is registered but
  parked at `PollGroup.NONE` and never polled. On staleness the UI blanks
  the speed numeral to `–` (see `SpeedCluster.qml`) instead of freezing
  the last value or substituting the raw wheel speed.
- **SoC — dormant fallback only.** The dash-SoC DID (`D901` on VCFRONT)
  is confirmed and registered, but also `PollGroup.NONE`; on staleness the
  SoC display simply holds its last value. Promoting the DID back into a
  lane is a one-line `poll_group` change if you want a live OBD2 SoC.
- The car range shows a dash while stale. The last gear remains on the indicator. The parked summary requires a P reading on the current feed.

## Standalone / debugging

```
python -m aaos_bridge.receiver --port 7878 --log-dir logs
```

Prints a snapshot summary every 5s. Useful when bench-testing the
Android sender without the full UI.

### Google Maps notification forwarding (`nav` frames)

Off by default on both ends. To test in a parked car or on the bench:

1. **On the head unit**, open **Wi-Fi settings** and set the local Pi host.
   Turn on **Google Maps navigation** and grant Android Notification Access
   when prompted. The same switch turns sharing off. Use Companion 1.0.9 with its matching Pi runner and enable sharing again when upgrading from 1.0.8.
2. **On the Pi**
   - Pass `--aaos-nav` to `main.py` (or `python -m aaos_bridge.receiver --aaos-nav`)
     to enable processing of `type: "nav"` frames.
   - Navigation updates, clears and notification contents remain outside the Pi logs.
   - `scripts/launch.sh` forwards all CLI arguments (`exec python main.py "$@"`),
     so on an installed Pi you can opt in under systemd by appending `--aaos-nav`
     to `ExecStart` in
     `/etc/systemd/system/driver-display.service` (e.g.
     `ExecStart=/usr/bin/cage -- /path/to/scripts/launch.sh --aaos-nav`).
3. **Reading the notification**
   - AAOS forwards the current eligible Google Maps notification, including
     posted text, accessible presentation fields, portable extras and PNG images.
     Use `shared.navigation_display()` to read the latest received notification,
     or `None` when guidance clears. Call `.as_dict()` on the returned object
     for a detached copy. Each image carries its source, dimensions and standard
     base64-encoded PNG. A notification carries only the fields Maps supplied.
   - `nav` frames never write to `logs/aaos_bridge_YYYYMMDD.jsonl` or
     `DriveLogger` CSVs, never trigger wall-clock sync, and never refresh
     vehicle telemetry staleness (`aaos_stale`).
   - Companion checks the current notification every five seconds. The Pi clears
     its copy when the session closes, guidance clears, or renewals stop for 15 seconds.
     A Maps notification with only a road name replaces any earlier turn image and ETA.
   - The Qt drive screen reads the current notification from this same API. Its right panel shows the available Maps text and guidance artwork. Selecting P shows trip and session totals. [Dashboard guide](modern_ui.md) · [Notification examples](navigation_display.md)

## Wall-clock sync

The Pi has no RTC battery and is offline outside the car, so its system
clock is wrong on every boot. Every bridge frame already carries `ts`
(epoch ms, wall-clock UTC from `System.currentTimeMillis` in the AAOS
app), so the head unit's GPS-disciplined time is a free time source —
the receiver pulls from it instead of relying on NTP.

`aaos_bridge/clock_sync.py` — `ClockSyncer.consider(frame_ts_ms)`:
- If `|frame_ts - now| > 5s` AND it's been ≥ 5 min since the last sync
  attempt, shells out to `sudo -n /usr/local/sbin/aaos-set-time <epoch>`.
- Auto-disabled (no-op) if the helper isn't installed; logs once at
  startup so it's obvious why the clock isn't moving.
- Sync runs **before** marking the cabin feed fresh so a forward-jump in wall-clock
  doesn't make the staleness watchdog immediately mark the source stale.

Privileged surface is intentionally minimal: a single root-owned shell
script (`scripts/aaos-set-time`) that validates the arg is a sane
epoch-seconds integer (1.7e9..4.0e9), plus a sudoers drop-in
(`scripts/aaos-set-time.sudoers`) granting NOPASSWD only for that path.
Install with `bash scripts/install_clock_sync.sh` on the Pi (one-shot).
The installer runs `visudo -c` and rolls back on failure so you can't
brick sudo.

Note: this only fixes the wall-clock offset. Timezone is a separate
config; set it once with `sudo timedatectl set-timezone <your/timezone>`.

## Pi-as-AP transport

In the car the Pi has no internet, and the EX30 head unit may or may
not be on the same network as the Pi. Solution: the Pi runs a WiFi AP
on `wlan0`, the head unit joins it, and the bridge socket targets the
Pi's AP IP. OBD link is Bluetooth so the WiFi radio is free.

`scripts/install_pi_ap.sh` — one-shot installer:
- Creates a NetworkManager connection `ex30-pi-ap` (idempotent: drops
  any prior version first).
- AP mode on `wlan0`, channel 6 / 2.4 GHz, WPA2-PSK.
- SSID defaults to `ex30-pi` (override with `AP_SSID=…`). `AP_PASS` is
  required and has no default — it must be ≥ 8 chars. Shipping a
  passphrase here would be no protection: anyone in range who joins the
  AP can reach the bridge port and feed the display fabricated values.
- Static address `192.168.4.1/24`, `ipv4.method shared` so
  NetworkManager's built-in dnsmasq hands out DHCP leases to clients.
  IPv6 ignored. No internet upstream — DNS is dnsmasq-local-only.
- Sets the WiFi regulatory domain (`AP_COUNTRY=…`, required — it's
  per-country) so the radio is allowed to TX. Unmasks `wpa_supplicant`
  if it was masked — NM uses it for AP-mode auth.
- `connection.autoconnect-priority 100` so the AP wins over any
  remembered client SSIDs at boot.

Save the Pi network in the head unit's Wi-Fi settings and enable auto-connect.
Use **Wi-Fi settings → Save and connect** during initial setup. Companion
automatically tries the receiver when the Wi-Fi link becomes available.
While awake it retries on the same link if the runner starts late or restarts,
with up to 30 seconds between attempts.
A named profile must match the joined SSID and security type. Leaving the SSID
empty uses the Wi-Fi selected in car settings.

If the head unit ever refuses to keep an internet-less network up
despite the user tapping "Stay connected," the fallback would be a tiny
captive-portal responder on the Pi answering `GET /generate_204` with
`204 No Content`. Not implemented — it has not been needed in practice.

## Tests

- `tests/test_aaos_bridge.py` — end-to-end socket tests:
  whitelist filtering, JSON tolerance, log file written, stale flag,
  drop-old-on-new connection, canonical alias writes with unit conversion.
- `tests/test_aaos_obd_priority.py` — verifies the poller suppresses
  AAOS-covered fields when fresh and resumes when stale.
- `tests/test_clock_sync.py` — drift threshold, cooldown, bogus-ts
  rejection, helper-failure handling, disabled-when-missing.
