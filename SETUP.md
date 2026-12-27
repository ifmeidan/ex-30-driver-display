# Setup Guide

End-to-end instructions to build the EX30 driver display: flash and
configure the Raspberry Pi, pair the OBD2 adapter, bring up the WiFi
bridge, and configure the AAOS companion app on the car.

Expect roughly an afternoon for the bench setup and an hour in the car.

---

## 1. What you need

| Part | Notes |
|---|---|
| Raspberry Pi 4 (2 GB or more) | The display computer |
| Waveshare 8.8″ 1920×480 IPS display | Connects via micro-HDMI + USB |
| vLinker MC+ **Bluetooth** OBD2 adapter | Other ELM327-compatibles may work, but all timing was tuned on this one |
| High-endurance microSD (16 GB+) | Cabin temperatures kill cheap cards |
| Passive aluminum Pi case | Fanless cooling |
| 12 V→5 V step-down converter, 3 A, USB-C (dashcam hardwire kit) | Powers Pi + display from an **ignition-switched** fuse |
| FPC micro-HDMI ribbon cable, right-angle USB-A→USB-C cable | For a clean install behind the trim |
| A Volvo EX30 | Any trim with Android Automotive 12L or later |

You'll also need a computer to flash the SD card, and (only during
setup) a way to SSH into the Pi — Ethernet or your home WiFi.

---

## 2. Flash the Raspberry Pi

1. Install [Raspberry Pi Imager](https://www.raspberrypi.com/software/).
2. Choose **Raspberry Pi OS Lite (64-bit)**. Current images are Debian 13
   (Trixie, Python 3.13) — that's what this project is tested on.
3. In the Imager's settings (gear icon), before writing:
   - Set a **hostname**, your **username and password** (pick your own —
     nothing in this project assumes a specific user),
   - **Enable SSH**,
   - Configure WiFi (temporary — just for setup). **The computer you SSH
     from must be on this same network.** A phone hotspot works well: put
     both the Pi and your laptop on it, and the pair stays reachable even
     out at the car.
4. Write the card, boot the Pi, and confirm you can SSH in:

   ```bash
   ssh <your-user>@<pi-address>
   ```

   If you've flashed this Pi before, SSH may refuse with a host-key
   warning — the fresh install has a new key on the same address. Clear
   the old entry and retry:

   ```bash
   ssh-keygen -R <pi-address>
   ```

---

## 3. Install the runner

Clone this repository onto the Pi and run the bootstrap script.

> **Do this step at the car, with the Pi.** The vLinker is powered by the
> OBD2 port, so it only exists on the air when the car is awake, and
> Bluetooth range is only about 10 m. The Pi has to be sitting in (or
> right next to) the car for pairing to work — a USB power bank and a
> phone hotspot are enough. Pairing from indoors while the car is on the
> driveway will not work.

You need your vLinker's Bluetooth MAC address — plug the vLinker into the
car's OBD2 port (under the steering column), wake the car, then on the Pi:

```bash
bluetoothctl
# power on
# scan on            ← wait for the vLinker entries to appear
# scan off / exit
```

The adapter advertises **two** interfaces, which differ only in the first
octet:

```text
34:10:5D:EF:44:D2  vLinker MC-Android   ← use this one
C0:10:5D:EF:44:D2  vLinker MC-IOS
```

Take the **`-Android`** one. That's the Classic/BR-EDR interface carrying
the serial (SPP) profile that `rfcomm` needs. The `-IOS` entry is BLE;
pairing it appears to succeed and then never delivers any OBD data. Your
own addresses will differ — never reuse the ones above.

Then:

```bash
git clone https://github.com/ifmeidan/ex-30-driver-display.git
cd ex-30-driver-display/ex30-companion-runner
chmod +x scripts/*.sh
VLINKER_MAC=AA:BB:CC:DD:EE:FF ./scripts/setup_lite.sh
```

The script installs packages, applies boot/display tweaks for the
Waveshare panel, pairs and trusts the vLinker (PIN defaults to `1234`,
the vLinker factory default — override with `VLINKER_PIN=...`), creates
the `rfcomm-bind` service, builds the Python environment, and installs
`driver-display.service` so the dashboard starts on boot.

## 4. Set up the WiFi bridge (one-time)

For Wi-Fi or **Both**, use the Pi's local access point. No internet connection is required. The independent Bluetooth OBD connection stays in place. If you only want vehicle and battery readings over Bluetooth LE, you can skip the access point. Google Maps guidance always needs Wi-Fi.

```bash
AP_COUNTRY=<your-two-letter-code> AP_PASS=<your-passphrase> ./scripts/install_pi_ap.sh
```

Both variables are **required**, and neither has a default:

- `AP_COUNTRY` sets the WiFi regulatory domain so the radio complies with
  your local regulations. There is no correct value to ship.
- `AP_PASS` is your access point's passphrase (8+ characters). **Choose
  your own.** Anyone in WiFi range who joins this AP can reach the bridge
  port and feed the driver display fabricated speed and power values, so
  a passphrase published in a repository would be no protection at all.

Defaults you can override: SSID is **`ex30-pi`** (`AP_SSID=…`), and the
Pi's address on the AP is **`192.168.4.1`**.

> **Heads-up**: if you're SSH'd in over the Pi's WiFi, bringing the AP up
> drops your session (one radio). Run this step over Ethernet, or just
> reconnect afterwards by joining the new AP (the Pi is `192.168.4.1`).

Then install the clock-sync helper — the Pi has no battery-backed clock,
so the head unit's GPS time is used to set it on every drive:

```bash
./scripts/install_clock_sync.sh
sudo timedatectl set-timezone <your/timezone>
```

Reboot (`sudo reboot`). The VOLVO wordmark opens the **Connections** screen, which shows OBD vehicle data and the AAOS cabin link. The dashboard opens once both links connect, or after 30 seconds if a link is still missing. To check the receiver service, run the commands below.

```bash
systemctl status rfcomm-bind driver-display
journalctl -u driver-display -f
```

## 5. Install the display in the car

1. Mount the display behind the steering wheel (3D-printed mount or
   equivalent) so it does **not** obstruct your view.
2. Power the Pi + display from the step-down converter, wired to an
   **ignition-switched** fuse via an add-a-fuse tap — the Pi must power
   off with the car. Do not wire it to an always-on circuit.
3. Leave the vLinker in the OBD2 port.
4. Route the HDMI/USB cables behind the column trim.

## 6. Get the AAOS companion app

The **EX30 Companion** app installs through Google Play on the car's
closed testing track.

> **To join**: open an issue on this repository (or contact
> [@ifmeidan](https://github.com/ifmeidan)) with the Google account
> email you use on the car's Google Play, and you'll be added to the
> testing track.

After you're enrolled: on the car's center screen, open **Google Play**,
search for **EX30 Companion**, install.

Until you have the app, the display runs **OBD2-only**: brake gauge,
power/regen, battery temperature and odometer work; speed shows `–` and
SoC/range stay empty (they are AAOS-sourced). In that mode run the
display with `--no-standby` (in `scripts/launch.sh`, change the last
line to `exec python main.py --no-standby`) — standby's wake-up signal
comes from the app, so without it the screen blanks at long stops and
only returns after a power cycle.

## 7. Configure the app (one-time, while parked)

1. Power on the receiver and open **EX30 Companion → Set up display → Wi-Fi settings**. Enter the Pi host
   (`192.168.4.1` for the access point created in step 4) and the exact network
   name (`ex30-pi` or your custom SSID). For the Pi setup in step 4, select
   **WPA2 password required** and enter your passphrase. Leave that option
   unchecked for an open access point.
2. Choose **Save profile** to store the receiver settings in Companion. For a named
   network, enable device Location and allow precise location in the background
   to check the joined network when the app is closed. **Add to car Wi-Fi** also
   opens Android's network save flow. Check the separate car save result.
   If the system opens a blank form, enter the network and security details there.

   Enable auto-connect for the saved Pi network if offered by your car. The app
   watches the route immediately, then requests scans at 20, 30, 60 and 120 seconds after wake or Wi-Fi loss
   and every 45 seconds thereafter while disconnected. Android decides when to scan and join. If the
   car stays on another network, **Connect now** in parked settings requests
   one local connection. Cancelling the picker returns to silent monitoring.
   With the Pi network already available the app retries TCP directly.

3. **Grant the car permissions** when prompted (a one-time consolidated
   prompt): vehicle **speed** and **energy** are "dangerous"-tier on
   AAOS and need explicit approval; the rest are granted at install.
   Companion starts forwarding newly granted properties on the existing connection.
4. **Keep the app alive in the background** — this matters. In car
   Settings → Apps → EX30 Companion:
   - Enable **Notifications** to see the foreground bridge service's status notification.
   - **Battery / App power management** (naming varies by head-unit
     software version): set to **Unrestricted / Not optimized**, so the
     system never puts the bridge service to sleep mid-drive.
   The bridge service starts again on head-unit boot.

For a host-only setup, leave the WiFi name empty and join the receiver's
network in car Settings → Network → WiFi. Choose **Stay connected** if available and
Android reports that it has no internet. Existing host-only setups and
versions showing only a host field use this method.

### Optional Bluetooth LE connection

Follow the [Pi peripheral setup](ex30-companion-runner/docs/battery_ble.md#one-time-setup) once, including the BLE dependencies and the `--ble-key` argument. Keep the key private. This link is separate from the adapter pairing in step 3. In **Set up display**, select **Bluetooth LE** or **Both**, enter the Pi code and allow Nearby devices. Once a key is saved, **Bluetooth LE settings** lets you manage it. A saved key by itself does not activate the link. If the Pi runs the original Wi-Fi-only software, leave Companion on **Wi-Fi** until you upgrade the Pi.

### Battery and trip settings

The dashboard and parked Battery overview use AAOS charge. An older BMS gauge selection has no effect. Choose AAOS or BMS for **Average consumption**, then choose the odometer or **Precise distance**. Both selections keep the existing charge period. The BMS estimate requires a complete charge baseline, a current OBD reading and the nominal capacity from the car. [Trip calculations](ex30-companion-runner/docs/pid_map.md#charge-and-consumption)

### Share Google Maps navigation

Companion 1.0.9 and the matching Pi runner use a new notification format. Update both endpoints together when upgrading from 1.0.8. On the Pi, launch the runner with `--aaos-nav`. While parked, open **Set up display** to configure the host in **Wi-Fi settings**. Open **Set up display** again, turn on **Google Maps navigation** and allow Companion in Android's **Notification Access** settings. Drivers upgrading from a version that sent maneuver codes must enable sharing again.

Start guidance in Google Maps. The Pi drive screen shows the distance, road, ETA and turn artwork Maps supplies. Ending guidance clears the right panel in drive, including the passive app-status or current-road notification that Maps may keep posting. Selecting P always shows trip totals. Turning off the Companion switch clears the guidance. [Wire fields and receiver API](ex30-companion-aaos/pi_bridge/protocol.md#nav--the-current-google-maps-navigation-notification)

## 8. First drive checklist

- Power on the car → Pi boots → silver VOLVO wordmark → **Connections** shows the status of **Vehicle data** (OBD) and **Cabin link** (AAOS) → dashboard. If a link stays down, the dashboard opens after 30 seconds and identifies the missing link.
- Speed on the display matches the car's own speedometer exactly (it is
  literally the same calibrated value).
- Plug in a charge cable → the display flips to the charging screen.
- Lock the car and walk away → the app says goodbye, the Pi stops
  polling, the vLinker sleeps. See the power note in the
  [README](README.md#parked-car-power--sleep-protection); keep an eye on
  the 12 V behavior during your first days and stop using the setup if
  you ever observe abnormal drain.

## Troubleshooting

| Symptom | Check |
|---|---|
| `VEHICLE DATA` never connects | `sudo systemctl status rfcomm-bind`; re-pair with `bluetoothctl` (PIN `1234`); car must be awake |
| `CABIN LINK` never connects | Check receiver power, the configured host, and the connected SSID in car Wi-Fi settings. For a named profile, also check device Location and Companion's precise, all-the-time location permission. |
| Wi-Fi is connected and Companion is waiting for the Pi | Verify that the Pi runner is listening on the configured host at TCP port 7878. Companion keeps trying on the same Wi-Fi and shows **Connected** once it opens the socket and sends its greeting. |
| The dashboard shows no guidance or turn arrow | Selecting P opens the trip summary. In drive, check the sharing switch, Notification Access, the runner’s `--aaos-nav` flag and an active Maps route. Active text-only directions can appear without an arrow. A passive current-road notification leaves the panel blank. [Examples](ex30-companion-runner/docs/navigation_display.md) |
| The car joins a different network | Open the saved Pi network in car Wi-Fi settings and check **Auto-connect**. Select the Pi network manually if the head unit continues to prefer another saved network. |
| Display blank | `journalctl -u driver-display -f`; HDMI ribbon seated? `display_auto_detect=0` present in `/boot/firmware/config.txt`? cage needs seatd — `systemctl status seatd` |
| Clock wrong on the display | `./scripts/install_clock_sync.sh` run? Timezone set? It corrects within seconds of the first AAOS frame |
| Speed shows `–` | Speed comes from AAOS and expires independently after three seconds without a new sample. Check the dashboard’s AAOS link status, the head unit’s Wi-Fi and Companion’s battery-optimization setting |
| Values look stale | Only the power/regen gauge falls back to OBD2 when the bridge is stale; SoC retains its last reading, ambient remains available while OBD is connected, and the car’s range shows a dash. Brake, battery temp and odometer are always OBD2 |

The Pi records connection events and vehicle telemetry in `logs/aaos_bridge_YYYYMMDD.jsonl`. The current Maps notification stays in memory and is excluded from Pi logs and drive CSVs.

### Battery capacity history

Companion 1.0.10 and the matching Pi runner can be installed in either order. Both continue to use bridge schema 1. An older sender provides nominal capacity and the usual dashboard fields. An older runner continues its nominal-capacity calculation and may log warnings for the three optional fields it ignores. Update both ends for usable-capacity SoC, the vehicle's charge target and its remaining charging time.

The bridge JSONL records the car's reported `pack_capacity_wh` (nominal) and `current_pack_capacity_wh` (current usable) with the original event timestamps. JSON `null` clears an optional reading that became unavailable. A charge-time value of zero means there is no active estimate. Partial frames often contain just one changed field. The drive CSV combines the latest readings from the connected car. Its three appended columns contain nominal Wh, usable Wh and the signed difference (nominal minus usable). Missing or stale readings leave the corresponding cells empty. Existing drive files retain their original headers.

From `ex30-companion-runner`, this command prints the changes recorded in each drive. It skips older files that lack the capacity columns.

```sh
python3 - <<'PY'
import csv
from pathlib import Path

print("Pi time,nominal Wh,usable Wh,gap Wh")
for path in sorted(Path("logs/drives").glob("drive_*.csv")):
    previous = None
    with path.open() as stream:
        reader = csv.DictReader(stream)
        keys = ("nominal_pack_capacity_wh", "current_pack_capacity_wh", "capacity_gap_wh")
        if not set(keys).issubset(reader.fieldnames or []):
            continue
        for row in reader:
            values = tuple(row[key] for key in keys)
            if all(values) and values != previous:
                print(",".join((row["timestamp"], *values)))
            previous = values
PY
```

The ratio of current usable to nominal capacity describes what the vehicle reports at that moment. Android's definition allows current usable capacity to reflect both aging and temperature. Use comparable conditions when looking for a long-term trend. [Android vehicle property reference](https://developer.android.com/reference/android/car/VehiclePropertyIds#EV_CURRENT_BATTERY_CAPACITY)
