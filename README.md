# EX30 Driver Display

A Raspberry Pi drives an 8.8″ display behind the Volvo EX30’s steering wheel. It combines read-only OBD2 measurements with speed, range and gear from EX30 Companion on Android Automotive. Choose Wi-Fi, Bluetooth LE or both for vehicle and battery data. Optional Google Maps guidance uses Wi-Fi. [Setup guide](SETUP.md) · [Version history](CHANGELOG.md)

**Internal candidate · 1.0.19 (41)** — [Field results, compatibility and review checklist](ex30-companion-aaos/docs/release-41.md) · [Türkçe test rehberi](TEST-41-TR.md). Features on this branch may be ahead of the closed testing track.

![Driving at 72 km/h with 68% battery and a right exit in 0.6 mi for Shoreline Blvd](ex30-companion-runner/docs/screenshots/v1.0.9/drive-day-freeway-exit.png)

The 1920 × 480 drive screen puts the battery and range on the left, speed and gear in the center, and the current Maps instruction on the right. The 1.0.9 capture above pairs a real public-route notification from stock Google Maps on Android Automotive 15 with simulated vehicle readings. [Updated dashboard before and after](ex30-companion-runner/docs/dashboard_comparison/README.md) · [Live emulator comparison and six route examples](ex30-companion-runner/docs/navigation_display.md)

| Night guidance | Parked trip summary |
|---|---|
| ![Roundabout artwork and a 500-foot instruction beside the speedometer in night mode](ex30-companion-runner/docs/screenshots/v1.0.9/drive-night-roundabout.png) | ![Trip and session energy totals beside the stationary speedometer in P](ex30-companion-runner/docs/screenshots/v1.0.9/parked-trip-summary.png) |

| Charging | Critical battery temperature |
|---|---|
| ![Charging at 65%, with a vehicle target of 80% and 1 h 17 min remaining](ex30-companion-runner/docs/screenshots/closed-beta/charging-target-time.png) | ![62 °C pack warning with driving speed, charge level and gear visible](ex30-companion-runner/docs/screenshots/v1.0.9/drive-critical-battery-temperature.png) |

Selecting P opens the trip summary. Plugging in shows the charging curve and live power. Above 50 °C the pack temperature indicator pulses amber. Above 60 °C a centered warning keeps the driving or charging readings visible. [Dashboard and temperature warning screens](ex30-companion-runner/docs/modern_ui.md)

## Why

The EX30 moved everything — including the speedometer — to the center
touchscreen. This project puts a glanceable, driver-oriented display back
where your eyes expect it, without touching a single vehicle system:
everything is **read-only**, powered from an ignition-switched 12 V
accessory circuit, and invisible to the car.

## Project scope

What the project set out to do, and where each item landed:

| Scope item | Status |
|---|---|
| Speed, matching the car's own speedometer exactly | ✅ live (AAOS `PERF_VEHICLE_SPEED_DISPLAY`; AAOS-only — blanks to `–` if the cabin link drops) |
| Battery SoC + range | AAOS supplies both readings. |
| Live power / regen gauge (kW) | ✅ live (AAOS battery power; OBD2 HV V×I fallback) |
| Brake-pressure gauge | ✅ live (OBD2, 4-channel multi-DID read) |
| HV battery temperature | ✅ live (OBD2 BECM) |
| Gear (PRND), parking brake, ignition | ✅ live (AAOS) |
| Odometer, ambient temperature | ✅ live (OBD2 / AAOS) |
| Trip computer (distance, kWh, efficiency, regen, range-to-10 %) | ✅ live, persists across power cycles |
| Charging screen | Live kW, charging curve, and the vehicle's charge target and time estimate when available |
| Day / night theme | ✅ live (follows the car's own `NIGHT_MODE`) |
| Google Maps guidance | The Pi’s drive screen shows the current notification’s distance, road, ETA and artwork when Maps supplies them. The parked screen shows trip and session totals. [Setup and upgrade instructions](SETUP.md#share-google-maps-navigation) |
| TPMS (4 wheels) | ✅ read out successfully during research; not on-screen |
| 12 V battery voltage | Available on the Companion battery screen in Park (adapter `ATRV`) |
| Turn signals | ⬜ open — not exposed on OBD2 gateway or granted AAOS property |
| Blind-spot (BLIS) indicators | ⬜ open — same blocker; UI exists, driven only in the demo |
| Zero battery drain when parked | ✅ standby/sleep protection on all three links (see below) |

## How it works

```mermaid
flowchart LR
    subgraph CAR["Volvo EX30"]
        OBD["OBD2 port"]
        HU["Head unit (AAOS)\nEX30 Companion app"]
    end
    subgraph PI["Raspberry Pi 4"]
        RX["aaos_bridge/receiver\nTCP :7878"]
        POLL["obd2/poller\n(ELM327 over BT)"]
        SVD["SharedVehicleData"]
        UI["Qt Quick dashboard\n1920×480 @ 60 FPS"]
    end
    DISP["Waveshare 8.8″ display"]
    OBD -- "Bluetooth RFCOMM\nvLinker MC+" --> POLL
    HU -- "WiFi (Pi's own AP)\nline-delimited JSON" --> RX
    HU <-->|"Optional BLE GATT"| RX
    POLL --> SVD
    RX --> SVD
    SVD --> UI
    UI --> DISP
```

Two independent data paths feed one shared model:

- **AAOS companion app** ([`ex30-companion-aaos/`](ex30-companion-aaos/))
  reads up to 16 vehicle properties through the public `android.car` API and
  streams them over the selected local links. It is the live source
  for speed, SoC, range, gear, charging state, and day/night — the values
  the head unit itself trusts.
- **OBD2** ([`ex30-companion-runner/obd2/`](ex30-companion-runner/obd2/))
  covers what AAOS can't grant: brake pressure, HV battery temperature,
  HV voltage/current, odometer — via reverse-engineered UDS DIDs on the
  Geely SEA platform ECUs.

### Who provides what

| Value on screen | Live source | If vehicle readings stop |
|---|---|---|
| Speed | AAOS `PERF_VEHICLE_SPEED_DISPLAY` | numeral blanks to `–` after three seconds without a fresh speed sample |
| Power / regen gauge + session energy | AAOS battery power | OBD2 takes over automatically (HV V×I, polled in the background as a hot standby) |
| SoC % | AAOS remaining energy and vehicle-reported capacity | Unavailable or expired charge readings show a dash. |
| Average consumption | AAOS remaining energy or BMS SoC drop × AAOS nominal capacity | Both use DD01 by default, with optional calibrated raw-speed distance. [Calculation details](ex30-companion-runner/docs/pid_map.md) |
| Range to 0% | AAOS | shown as a dash |
| Gear, parking brake, ignition | AAOS | last value holds |
| Day / night theme | AAOS `NIGHT_MODE` | falls back to the local clock |
| Ambient temperature | AAOS | last reading remains available while OBD is connected |
| Brake gauge | OBD2 (4-channel multi-DID) | unaffected — always OBD2 |
| HV battery temperature, odometer | OBD2 | measured independently. A disconnected OBD link or a temperature older than 60 seconds clears the temperature and its alert |
| Charging screen | AAOS charge port, power, target and EX30 time in minutes. The curve uses fresh BMS SoC | holds the charging screen, blanks kW, hides the target and time, and pauses the curve |

With both links active, the Pi can switch to fresh authenticated BLE data when TCP closes or stalls. Other TCP telemetry expires after 15 seconds and BLE snapshots expire after 3 seconds. A partial BMS baseline can fall back to a complete AAOS period for the last-charge summary.

While the bridge is fresh, the OBD2 poller suppresses its own writes for
AAOS-covered fields so the two sources never fight over the same value.
The one field with a true hot standby is the power gauge: the poller
keeps reading HV voltage × current in the background, so when the bridge
goes stale it takes over without a discontinuity. Speed has no OBD2
fallback **by design** — the dash-calibrated value exists only on the
AAOS side, and a raw wheel-speed substitute would visibly disagree with
the car's own speedometer, so the display blanks the numeral rather than
show a lookalike number.

The head unit's GPS-disciplined clock even sets the Pi's wall clock,
since the Pi has no RTC and no internet in the car.

## Repository structure

| Path | What it is |
|---|---|
| [`ex30-companion-runner/`](ex30-companion-runner/) | The Raspberry Pi app: OBD2 stack, AAOS bridge receiver, Qt Quick dashboard, Pi setup scripts |
| [`ex30-companion-aaos/`](ex30-companion-aaos/) | The Android Automotive companion app (published as a methodology reference; install via Google Play) |
| [`SETUP.md`](SETUP.md) | Full end-to-end build & install guide |
| `ex30-companion-runner/docs/` | Research & design docs (see below) |
| `ex30-companion-aaos/docs/` | AAOS property/permission research, protocol, safety invariants |

## Materials

| Part | Role | Notes |
|---|---|---|
| Raspberry Pi 4B (2 GB) | Compute | Enough for 60 FPS Qt Quick at 1920×480 |
| Waveshare 8.8″ 1920×480 IPS | Display | Ultra-wide bar panel; fits behind the wheel |
| vLinker MC+ (Bluetooth) | OBD2 adapter | Fast, reliable ELM327-compatible; has auto-sleep |
| High-endurance microSD | Storage | Survives cabin temperatures |
| Passive aluminum case | Cooling | Fanless, silent |
| 12 V→5 V step-down (3 A, USB-C) | Power | Dashcam hardwire kit on an **ignition-switched** fuse |
| FPC micro-HDMI ribbon + right-angle USB cables | Cabling | Thin enough to route behind trim |

## Demo — try it without a car

The full dashboard runs on any desktop with mock data — this is the same
UI the car gets, driven by a built-in simulator:

```bash
cd ex30-companion-runner
python3 -m venv .venv && .venv/bin/pip install -r requirements.txt
.venv/bin/python demo_modern.py               # full boot → loading → dashboard
.venv/bin/python demo_modern.py --charge      # charging screen + taper sim
.venv/bin/python demo_modern.py --night       # night theme
```

Hotkeys: number keys load drive/charging presets, `F` cycles day/night,
`A` toggles the auto-drive simulator, `B`/`N` blinkers, `L`/`R` blind
spots, `Space` skips boot. Use `demo_modern.py --capture DIR` to save native-size startup and dashboard images.

| Startup | Connections |
|---|---|
| ![Startup wordmark](ex30-companion-runner/docs/screenshots/v1.0.9/startup-volvo-wordmark.png) | ![Cabin link connected while the runner waits for OBD vehicle data](ex30-companion-runner/docs/screenshots/v1.0.9/connections-cabin-ready.png) |

## Parked-car power & sleep protection

A device that keeps the vehicle network awake can drain an EV's 12 V
battery. This project protects against that on all three links:

- **AAOS app**: detects "driver left" from ignition state (with a
  screen-off backup signal), sends a clean `goodbye`, closes the socket,
  releases its WiFi hold, and unsubscribes everything except ignition and
  charge-port state. It stays up only while charging, so the Pi can show
  the charging screen.
- **Runner**: the OBD supervisor mirrors the same policy — polling stops
  when the car locks, so the dongle sends no queries that would hold the
  vehicle network awake.
- **Dongle**: the vLinker MC+ has its own hardware auto-sleep when the
  bus goes quiet.
- **Pi power**: wired to an ignition-switched fuse, so the Pi itself
  powers down with the car.

With this stack in place, **no significant increase in 12 V battery
consumption has been observed and none is expected**. That said, every
car, dongle, and installation differs — check your 12 V behavior during
the first days. **If you ever observe abnormal drain, stop using the
setup and remove the OBD dongle.** See the disclaimer below.

## Research & methodology docs

The interesting part for most readers — how a car with no public API got
reverse-engineered into a data source:

- [`ex30-companion-runner/docs/pid_map.md`](ex30-companion-runner/docs/pid_map.md) —
  the confirmed ECU address & DID map, the decode formulas, and the
  four-pass method (BT snoop capture → replay → DID sweeps → live
  calibration drives) used to find them. Includes the negative results.
- [`ex30-companion-runner/scripts/research/`](ex30-companion-runner/scripts/research/) —
  the actual scan/calibration tools the map was built with.
- [`ex30-companion-aaos/docs/properties.md`](ex30-companion-aaos/docs/properties.md) —
  which `VehiclePropertyIds` the retail EX30 actually grants, blocks, and why.
- [`ex30-companion-aaos/docs/permissions.md`](ex30-companion-aaos/docs/permissions.md) —
  AAOS car-permission tiers and how the grants behave on the real car.
- [`ex30-companion-aaos/pi_bridge/protocol.md`](ex30-companion-aaos/pi_bridge/protocol.md) —
  the wire protocol between head unit and Pi.
- [`ex30-companion-runner/docs/aaos_bridge.md`](ex30-companion-runner/docs/aaos_bridge.md) —
  the Pi-side receiver, source arbitration, and clock sync.
- [`ex30-companion-runner/docs/modern_ui.md`](ex30-companion-runner/docs/modern_ui.md) —
  the display's design and Qt Quick implementation notes.

## Getting the AAOS app

EX30 Companion uses the **Google Play closed testing track**. The car app shows the Pi driver display’s connection state. While parked, choose **Set up display** to configure Wi-Fi, [Bluetooth LE](ex30-companion-runner/docs/battery_ble.md), Google Maps sharing and the average consumption and distance sources. The charge gauge follows AAOS. **Battery** on the home template shows live readings in Park. See the [build 41 internal test guide in Turkish](TEST-41-TR.md).

To request access, open a repository issue or contact the maintainer. Enroll with the Google account used in the car, then open Google Play on the car’s screen and search for **EX30 Companion**. [Issues](https://github.com/ifmeidan/ex-30-driver-display/issues) · [Maintainer](https://github.com/ifmeidan)

**Running without the app (OBD2-only)**: the display works before you're
enrolled, but with a reduced set — brake gauge, power/regen, HV battery
temperature and odometer come from OBD2; speed shows `–` and SoC/range
stay empty, because those are AAOS-sourced (see the source table above).
In this mode start the runner with `--no-standby`: parking standby's
wake-up signal comes from the app, so without it the screen would blank
at a long stop and only return after a power cycle.

## Build your own

The complete walk-through — hardware, Raspberry Pi setup, the WiFi
bridge, and the AAOS app configuration — is in **[SETUP.md](SETUP.md)**.

## Disclaimer

This is a personal DIY project, provided **as-is, without warranty of
any kind** (see [LICENSE](LICENSE)).

- Not affiliated with, endorsed by, or supported by Volvo Cars, Geely,
  or Google. *Volvo*, the Volvo iron mark, *EX30*, and *Android* are
  trademarks of their respective owners and appear here only to describe
  compatibility.
- The system is read-only by design — it never writes to the vehicle —
  but you install it **at your own risk**. Anything you plug into an
  OBD2 port or power circuit can, in the worst case, affect the vehicle,
  its warranty, or its battery. Verify your installation, monitor your
  12 V battery at first, and stop using the setup if you observe
  abnormal behavior.
- A secondary display must never distract from driving. Mount it where
  it doesn't obstruct your view, and comply with your local laws on
  displays and devices in the driver's field of vision.

## License

[MIT](LICENSE) — © ifmeidan.
