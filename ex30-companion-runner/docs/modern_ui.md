# Pi dashboard

The runner renders a 1920 × 480 Qt Quick dashboard. The release gallery below uses native-resolution captures from 1.0.9 running on a Mac. [Compare the updated gauges, parked summary and guidance with 1.0.9](dashboard_comparison/README.md). On the Pi, the same scene rotates 90° counterclockwise inside the panel’s 480 × 1920 window.

## Startup and connections

The silver VOLVO wordmark fades in over 1.45 seconds. The **Connections** screen shows OBD vehicle data and the AAOS cabin link independently. It opens the dashboard when both connect and at least 1.4 seconds have elapsed, or after 30 seconds if either link is still missing. An amber label identifies an unavailable link on the dashboard. Parking standby blanks the entire panel.

| Startup | Connections |
|---|---|
| ![Startup wordmark](screenshots/v1.0.9/startup-volvo-wordmark.png) | ![AAOS cabin link connected and waiting for OBD](screenshots/v1.0.9/connections-cabin-ready.png) |

## Current drive screen

Battery charge and measured pack temperature sit on the left. The speed digits use a 224 px font. The brake and power tracks sit 300 px to either side of the speed center. The P R N D indicator keeps its original position. The right side displays the Google Maps notification when sharing is enabled. An empty navigation area means the runner has no current guidance. In P the right side shows distance, energy, regeneration and efficiency since charging, followed by the session energy totals. The trip panel is centered vertically between the top-right information and the footer. [Sharing setup](../../SETUP.md#share-google-maps-navigation) · [Six public route examples](navigation_display.md)

| Drive with Maps | Parked trip summary |
|---|---|
| ![Freeway exit in daylight](screenshots/v1.0.9/drive-day-freeway-exit.png) | ![Parked trip summary](screenshots/v1.0.9/parked-trip-summary.png) |

The 0% range estimate starts under the battery, with the 10% reserve estimate beside it. The gear indicator stays centered. Average consumption, distance since charge and odometer share a baseline on the right. The ambient temperature and clock share the top-right corner. The battery and guidance use matching 72 px outside margins.

A missing speed or range reading shows a dash. The display distinguishes a measured zero from a missing field. A stale cabin link blanks speed and vehicle-reported range. OBD supplies pack temperature, which expires after 60 seconds without a reading or when OBD disconnects.

The **SINCE LAST CHARGE** summary and footer share one trip distance. If the BMS interval began late, the display labels the fallback AAOS estimate. An incomplete or unavailable fallback leaves the energy and average blank. [Consumption sources and baselines](pid_map.md#charge-and-consumption)

While parked, a fresh standby BLE observation can trail the last TCP sequence. If both confirm stationary P with the same trip and distance, the existing summary remains visible for up to 1.25 seconds while waiting for the next reading. Speed and gear indicators still lose visibility on an expired source. A current driving gear switches the panel to navigation immediately.

## Charging and battery temperature

Plugging in switches to charge level on the left, measured charging power against SoC in the center, and live kW on the right. The footer retains the two ranges and odometer at the same coordinates and shows pack temperature in the center. When the vehicle supplies them, the charge target appears under the battery and estimated time remaining below the live power. Seconds are rounded up to the next minute. A zero estimate, an unplugged cable or a lost cabin link hides the time.

The curve pairs raw BMS charge percentage from DID `4801` with AAOS charging power at most once every two seconds. The main percentage on both drive and charge screens follows AAOS, independently of this curve. Each plotted point needs a distinct fresh BMS observation and available AAOS power. A missing source pauses sampling. Live kW is signed, and the curve records zero incoming power during plugged-in discharge. Unplugging clears the live trace and switches back to the drive screen.

| Charging | Critical temperature while charging |
|---|---|
| ![Charging at 65% with an 80% target and 1 h 17 min remaining](screenshots/closed-beta/charging-target-time.png) | ![Critical warning with charge level and power](screenshots/v1.0.9/charging-critical-battery-temperature.png) |

| Elevated temperature while driving | Critical temperature while driving |
|---|---|
| ![Amber battery heat reading](screenshots/v1.0.9/drive-elevated-battery-temperature.png) | ![Centered critical warning and driving instruments](screenshots/v1.0.9/drive-critical-battery-temperature.png) |

The dashboard’s visual alert levels use the measured pack temperature. Above 50 °C the amber heat icon pulses. Above 60 °C a steady warning occupies the center. The drive screen keeps speed, charge level and gear visible. The charging screen keeps charge level and kW visible. Returning to the lower temperature range restores the corresponding layout.

## Rendering and demo

The main display uses Volvo Novum when installed on the host, with bundled Inter Variable as the fallback. The gear letters retain the original Inter styling. AAOS supplies the day/night setting, with a local-clock fallback. The dashboard reads vehicle snapshots at 30 Hz. Route text and decoded artwork stay in memory. [Bridge and privacy details](aaos_bridge.md#google-maps-notification-forwarding-nav-frames)

Run from `ex30-companion-runner` with the runner requirements installed.

```sh
.venv/bin/python demo_modern.py                 # startup, links and drive
.venv/bin/python demo_modern.py --skip-boot     # open the dashboard immediately
.venv/bin/python demo_modern.py --charge        # simulated charging session
.venv/bin/python demo_modern.py --rotate        # portrait panel orientation
.venv/bin/python demo_modern.py --aaos-fail     # cabin-link timeout
.venv/bin/python demo_modern.py --capture DIR   # native-size startup and driving stills
```

Number keys select presets, F cycles day and night, A toggles simulated driving, and Space advances startup. The demo saves trip state in `state/trip_demo.json`.
