# Privacy Policy — EX30 Companion

**Last updated**: 24 December 2026

EX30 Companion ("the app") is a free, open-source companion app for the
Raspberry Pi EX30 driver display project. This policy describes what data the
app accesses, what it does with that data, and what it does not do.

## Who provides the app

EX30 Companion is published on Google Play by an individual developer as a
hobby / open-source project. There is no operating company behind it and no
commercial use of any data the app touches.

## What data the app accesses

While running on a Volvo EX30 head unit, the app subscribes to a fixed list of
vehicle properties exposed by Android Automotive's `CarPropertyManager` API.
The complete list is published in
[`docs/properties.md`](https://github.com/ifmeidan/ex-30-driver-display/blob/main/ex30-companion-aaos/docs/properties.md)
and includes:

- Vehicle speed
- Gear position (P / R / N / D)
- Parking brake state
- Outside temperature, night-mode flag
- EV battery level (state of charge), battery capacity, instantaneous charge
  rate, charge state, range remaining, current usable capacity, charge target and time remaining where available
- Charge-port connection state
- Ignition state

The app **does not** access:

- The head unit’s GPS sensor or its stored location history
- Microphone, camera, contacts, calendar, SMS, call log
- Any account / identity / advertising identifier
- The Vehicle Identification Number (VIN) or any other identifier that could
  be linked to a specific car or owner

### Optional Google Maps notification forwarding

Sharing is off by default. The driver selects a local receiver, turns on **Google Maps navigation** in Companion and grants Android Notification Access. While Maps posts an ongoing navigation notification, Companion shares its current contents with the selected receiver. Ending or dismissing that notification clears the guidance when no other route is active.

The notification can include distance, street and destination names or addresses, ETA, remaining journey time, accessible action labels, original Maps artwork, and other portable data Maps includes with the guidance. Companion reads these fields in memory and sends them over the local bridge. The Pi replaces its in-memory presentation on each update and clears it when Maps removes the notification, updates time out or the connection closes. Pi bridge logs and drive CSV files exclude it.

Drivers upgrading from the token-only version must turn the switch on again to share the expanded information.

## What the app does with that data

The app forwards the subscribed property values and display source settings
over Wi-Fi, Bluetooth LE or both, as selected by the driver. The Pi can
return battery measurements and the active display sources. A cumulative
distance estimate based on vehicle speed, a random session number, sample
and gap counts, charging state and distance preference accompany supported
vehicle readings. The Wi-Fi stream can include the speed measurement time.
The intended target is the user's own Raspberry Pi running the open-source
[ex-30-driver-display](https://github.com/ifmeidan/ex-30-driver-display)
software.

- The destination address is user-controlled and stored on the device.
- The app refuses to send to internet addresses: before every connection
  attempt it checks that the configured destination resolves to a
  private-range (local network) address, and does nothing otherwise.
- Wi-Fi uses plain TCP on port 7878 (line-delimited JSON). Optional Maps
  sharing uses this link. Bluetooth LE uses the configured Pi code to
  authenticate and encrypt local exchanges.
- No data is sent to any server operated by the app developer or any third
  party. The source code contains no analytics SDK, no ad SDK, no crash
  reporter or remote usage tracking.
- Vehicle telemetry and Maps guidance are processed in memory.

The paired Raspberry Pi can record local vehicle telemetry over time. Its drive CSV includes the car's reported nominal and current usable battery capacities and their difference. Unavailable readings are left empty. The Pi saves current trip baselines and distance calibration locally. A separate Pi field-test option can record bounded diagnostic samples and export them to a local ZIP. The driver controls those files on the Pi.

## What the app does **not** do

- It is **read-only**: the app never calls any property write API on the
  vehicle. This is enforced by a build-time lint rule that fails the build if
  any vehicle write call appears in the source. See
  [`app/build.gradle.kts`](https://github.com/ifmeidan/ex-30-driver-display/blob/main/ex30-companion-aaos/app/build.gradle.kts).
- It does not send commands to any vehicle subsystem.
- It does not communicate with any internet service. Its data links are local to the configured receiver.

## Permissions

The app requests the following Android permissions and uses each only for the
purpose stated:

| Permission | Why |
|---|---|
| `android.car.permission.CAR_POWERTRAIN` | Read gear position, parking brake and ignition. |
| `android.car.permission.CAR_EXTERIOR_ENVIRONMENT` | Read outside temperature, night mode. |
| `android.car.permission.CAR_ENERGY_PORTS` | Read charge-port connection state. |
| `android.car.permission.CAR_ENERGY` | Read remaining energy, usable capacity, charge state and rate, range, charge target and time remaining. |
| `android.car.permission.CAR_SPEED` | Read vehicle speed. |
| `android.car.permission.CAR_INFO` | Read nominal battery capacity for BMS estimates and fallback SoC. |
| `android.permission.INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE` | Check whether WiFi is enabled and open the bridge socket on WiFi to the user's local receiver. |
| `android.permission.CHANGE_NETWORK_STATE` | Keep a Wi-Fi network available for the bridge. |
| `android.permission.CHANGE_WIFI_STATE` | Request a local connection on a manual tap while parked. For a missing named Pi network, request scans at 20, 30, 60 and 120 seconds after wake or Wi-Fi loss and then every 45 seconds while awake. Compare the network name and security locally and use matching access point addresses in memory. |
| `ACCESS_COARSE_LOCATION`, `ACCESS_FINE_LOCATION`, `ACCESS_BACKGROUND_LOCATION` *(optional, named Wi-Fi profiles)* | Android requires precise location access for the scan request and the connected network name. Companion compares that name with the configured Pi network, including while the activity is closed. It does not request geographic coordinates. |
| `android.permission.FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE`, `POST_NOTIFICATIONS` | Keep the bridge running while the app is in the background; show an ongoing notification so the user can see and stop it. |
| `android.permission.RECEIVE_BOOT_COMPLETED` | Restart the bridge automatically when the head unit boots, so the display works without opening the app each trip. |
| `BLUETOOTH_SCAN`, `BLUETOOTH_CONNECT` *(optional)* | Find the configured Pi service and exchange vehicle and battery data. The app does not manage phone pairing or audio profiles. |
| Notification Access *(optional, user-granted in Settings)* | Lets Companion receive notifications from Android and read eligible Maps guidance while sharing is enabled. The service requires Android's `BIND_NOTIFICATION_LISTENER_SERVICE` binding permission. |

## Data retention and deletion

The app stores the Pi host address, optional WiFi network name (SSID) and
navigation opt-in on the head unit. For a WPA2 access point, it also stores the
passphrase encrypted with a key held in Android Keystore. Android uses the name
and passphrase to save the selected network when the driver approves during
setup. Wi-Fi credentials stay out of bridge messages. Clearing the Wi-Fi name
and saving removes the app's copy. Clearing app storage or uninstalling the
app removes its local settings. To remove the system's saved network, choose
**Forget** in the head unit's Wi-Fi settings.

The app stores the selected transport, distance mode, last car network save result and display sources locally. The
optional Pi code is encrypted using Android Keystore and can be removed
using **Forget code**. Local connection diagnostics keep up to 240 recent
events including timing, signal strength, setup results and failure status.
The diagnostic history excludes network names, addresses, codes, passwords,
vehicle measurements and navigation content. Clearing app storage deletes it.

For internal testing the optional **Distance check** holds up to 18,000
raw speed samples and their measurement times in memory after the driver taps
**Start**. The buffer is separate from the local connection log. It is cleared
by **Stop and delete** or when the app process ends.

The app keeps vehicle telemetry and navigation cues in memory for forwarding
to the user-configured receiver. The app does not record navigation history. Clearing app storage or uninstalling also removes local field history saved by older versions.

## Children

The app is not directed at children and collects no personal information.

## Changes to this policy

If this policy changes, the new version will be posted at the same URL with
an updated "Last updated" date. The git history of this repository is the
authoritative changelog.

## Contact

Issues and questions: <https://github.com/ifmeidan/ex-30-driver-display/issues>
