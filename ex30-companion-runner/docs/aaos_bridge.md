# AAOS Bridge

Companion 1.0.19 (build 41) sends AAOS vehicle properties to the Pi by Wi-Fi TCP, [Bluetooth LE](battery_ble.md) or both. The [bridge protocol](../../ex30-companion-aaos/pi_bridge/protocol.md) describes schema 1 and includes example frames.

## Receiver

`main.py` starts `AaosBridgeReceiver` on `0.0.0.0:7878`. The server handles one TCP connection at a time, replacing the previous socket on connect. Each newline-delimited UTF-8 JSON frame allows 4 KiB including the newline, or 192 KiB for navigation. The optional GATT service passes authenticated snapshots to the same receiver.

- After a telemetry `hello`, Companion queues all available readings immediately. The Pi treats the first valid vehicle batch as full even from older senders. Later `full: true` batches and BLE snapshots also withdraw missing values. TCP deltas keep omitted fields. A JSON `null` withdraws an optional energy value.
- A socket, `hello`, heartbeat, preference change or Maps message cannot make vehicle data current. A new TCP connection must deliver valid vehicle readings to take ownership. While BLE leads, ordered TCP changes such as an unplug or gear change stay private to that socket until its counter catches up. Only that socket's own on-change values can resume on a later delta. Speed, power and the charge estimate need fresh readings. Each update publishes source, freshness and values together in `SharedVehicleData`.
- Fresh TCP telemetry has priority. The receiver also keeps the latest authenticated BLE snapshot in memory. On TCP closure or replacement, an eligible snapshot takes over immediately. If an open socket stops progressing, a newer BLE sample can take over after 0.5 s of TCP silence. This allows about five raw speed samples at 10 Hz. The receiver checks both on arrival and on a 0.2 s watchdog. Single-source TCP readings expire after 15 s, BLE snapshots after 3 s from receipt. Navigation has an independent 15 s timeout.
- The receiver rejects regressing distance counters from either transport and remembers four retired AAOS epochs. A frozen sequence cannot keep a speed live. The speed readout expires after 3 s without motion samples even if other vehicle readings continue. At a parked socket transition an older BLE counter cannot replace a newer TCP value. Only the Trip panel may remain visible for up to 1.25 s if both sources recently confirmed P and zero speed at the same distance.
- The `AAOS vehicle TCP -> BLE` and `AAOS vehicle BLE -> TCP` log lines timestamp source transitions. `last_tcp_ms_ago` measures the age of the previous TCP reading and `ble_sample_ms_ago` the age of the BLE snapshot at the transition. These use the Pi's monotonic clock. A missing timestamp reads −1. Log timestamps describe receiver decisions, not display refresh times.
- The receiver filters incoming fields against [`telemetry.py`](../aaos_bridge/telemetry.py). Accepted TCP telemetry and connection events go to `logs/aaos_bridge_YYYYMMDD.jsonl`. This log excludes `trip` and navigation. Enable `--battery-lab` for separate [trip diagnostics](pid_map.md#trip-diagnostics).
- The `dashboard()` callback in `main.py` supplies numeric battery readings and optional [`_active` feedback](../../ex30-companion-aaos/pi_bridge/protocol.md#battery-source-feedback) to both transports. This reports the effective charge, consumption, distance and vehicle feed sources to Companion. A BLE battery reply can therefore identify TCP as the vehicle feed.

## Field mapping

The original 13 readings have four nullable extensions for usable capacity, time to target, charge percentage limit and charging current limit. A separate `trip` array carries charge state, the distance preference and cumulative raw-speed counter. Older senders can omit it. The Pi then uses DD01 for distance.

| Wire field | Pi field or use | Conversion |
|---|---|---|
| `speed_display_aaos` | `speed` | Rounded m/s × 3.6 in km/h |
| `speed_aaos` | Raw speed | Signed m/s. TCP `speed_ns` gives VHAL sample time in nanoseconds when available. |
| `soc_aaos` | `soc` | 100 × remaining Wh / selected capacity, capped at 100% |
| `ambient_temp_aaos` | `ambient_temp` | °C |
| `gear` | `gear` | `UNKNOWN` clears the known flag |
| `charge_port_connected` | `is_charging` | Plug presence controls the charging screen |
| `charge_time_remaining_s` | `charge_time_remaining_s` | The EX30 dashboard converts raw minutes to seconds once, for both TCP and BLE. |
| `battery_power_mw` | `charge_power_kw` | Divide by 1,000,000. Positive means charging or regen. |
| `battery_power_mw` | `power_kw` | Negate and divide by 1,000,000. Positive means discharge. |

AAOS charge uses current usable capacity, falling back to nominal capacity reported by the car. Without either, the gauge stays blank. For example, 41,665 Wh yields 65% with 64,100 Wh usable capacity and about 63% with 66,000 Wh nominal capacity. On the same TCP socket, unchanged capacity, plug and target settings can resume after silence. Charge percentage requires live energy and remaining time requires a fresh estimate.

## Dashboard and OBD readings

- Only calibrated speed drives the speedometer. Companion build 40 includes the current calibrated speed when available alongside raw speed on TCP. The Pi accepts each speed in the range −100 to 100 m/s. A stale vehicle feed blanks speed, car range and live charging power, pauses charge-curve sampling and switches the day/night theme to local time.
- A live connected port enables the reported charge target and positive time estimate. The EX30 dashboard interprets a raw value of `126` as **2 h 6 min**. Logging and standby caches retain the wire value. Use `main.py --charge-time-unit seconds` for an emulator or a car reporting standard AAOS seconds. Zero, invalid or withdrawn values and unplugging clear the estimate. The [charge period rules](pid_map.md#charge-periods) determine when to reset the trip.
- The main gauge always uses AAOS. For the trip average, the driver can choose AAOS or BMS. BMS uses DID `4801` and the nominal capacity reported by the vehicle. A missing BMS estimate can fall back to AAOS. Missing values show a dash. [Energy, range and distance calculations](pid_map.md#charge-and-consumption)
- OBD polling continues for brakes, pack readings and odometer. While AAOS is fresh, the poller suppresses writes to shared AAOS power and session counters. When AAOS expires, OBD voltage and current can supply power and session energy. The OBD speed and VCFRONT `D901` dashboard percentage remain outside the polling lanes.

## Standalone / debugging

```
python -m aaos_bridge.receiver --port 7878 --log-dir logs
```

Prints a snapshot summary every 5 s. The standalone receiver and Python API default to seconds for bench testing. Pass `--charge-time-unit minutes` or `charge_time_in_minutes=True` for EX30 readings.

### Google Maps notification forwarding (`nav` frames)

Navigation sharing starts disabled on both ends. Enable it while parked or on the bench.

1. **On the head unit**, open **Wi-Fi settings** and set the local Pi host.
   Turn on **Google Maps navigation** and grant Android Notification Access
   when prompted. The same switch turns sharing off. When upgrading from the token-only format used before Companion 1.0.9, enable sharing again.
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

An offline Pi can start with an incorrect clock. `ClockSyncer` uses wall-clock `ts` in epoch milliseconds from accepted TCP vehicle and connection frames. BLE, navigation updates and monotonic `speed_ns` values do not set the clock.

Install the optional helper with `bash scripts/install_clock_sync.sh`. The installer validates the sudoers change with `visudo -c`. Without the executable helper, sync stays off. For drift of at least five seconds, the receiver runs `sudo -n /usr/local/sbin/aaos-set-time <epoch>` at most once every five minutes, before recording telemetry freshness. The helper validates epoch seconds. Configure the time zone separately with `sudo timedatectl set-timezone <your/timezone>`.

## Pi-as-AP transport

`scripts/install_pi_ap.sh` recreates the NetworkManager profile `ex30-pi-ap` on `wlan0`. It defaults to SSID `ex30-pi`, channel 6 on 2.4 GHz, WPA2-PSK, shared IPv4 at `192.168.4.1/24` and autoconnect priority 100. Set `AP_COUNTRY` and your own `AP_PASS` of at least eight characters. Use `AP_SSID` to override the name. Enabling the AP replaces any Wi-Fi client connection on that radio.

Save the network in the car and enable auto-connect. In Companion, use **Save profile** to store the host and optional network name. A named profile checks SSID and security type. A blank name follows the Wi-Fi selected in car settings. In builds with targeted reconnection, an awake named profile watches for Android auto-join and schedules scans at 20, 30, 60 and 120 seconds after wake or Wi-Fi loss, then every 45 seconds while disconnected. Only **Connect now** can open the manual connection picker while parked.

A usable Wi-Fi route triggers an immediate TCP attempt. Companion retries one second after an established session ends. Failed attempts back off for two seconds, then three, then five seconds while the same route is available.

## Tests

From the runner directory, run the socket, transport, source selection and trip tests with the project’s Python environment.

```sh
python3 -m pytest -q tests/test_aaos_bridge.py tests/test_aaos_obd_priority.py tests/test_clock_sync.py \
  tests/test_battery_bridge.py tests/test_ble_battery.py tests/test_bms_trip.py tests/test_trip_distance.py \
  tests/test_charge_time_units.py tests/test_charge_telemetry.py tests/test_vehicle_handoff.py
```
