# Permissions

**Rule**: this app declares ONLY read permissions. No `CONTROL_*`, no `WRITE_*`,
no signature/privileged permissions. Enforced by the `verifyReadOnly` build guard + manifest review.

## Manifest declaration

The car-permission strings below correspond to the `Car.PERMISSION_*`
constants used in `properties.md`; the snippet mirrors the app's actual
`AndroidManifest.xml` (keep the two in sync when either changes).

```xml
<!-- Normal — auto-granted at install -->
<uses-permission android:name="android.car.permission.CAR_POWERTRAIN" />
<uses-permission android:name="android.car.permission.CAR_EXTERIOR_ENVIRONMENT" />
<uses-permission android:name="android.car.permission.CAR_ENERGY_PORTS" />
<uses-permission android:name="android.car.permission.CAR_INFO" />

<!-- Dangerous — runtime prompt -->
<uses-permission android:name="android.car.permission.CAR_ENERGY" />
<uses-permission android:name="android.car.permission.CAR_SPEED" />

<!-- Local bridge socket, WiFi radio state and Android network requests -->
<uses-permission android:name="android.permission.INTERNET" />
<uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
<uses-permission android:name="android.permission.ACCESS_WIFI_STATE" />
<uses-permission android:name="android.permission.CHANGE_WIFI_STATE" />
<uses-permission android:name="android.permission.CHANGE_NETWORK_STATE" />
<!-- Optional named Wi-Fi profile: request a wake scan and identify the joined SSID. -->
<uses-permission android:name="android.permission.ACCESS_COARSE_LOCATION" />
<uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" />
<uses-permission android:name="android.permission.ACCESS_BACKGROUND_LOCATION" />

<!-- Foreground bridge service + its mandatory status notification -->
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE" />
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />

<!-- Auto-start the bridge on head-unit boot -->
<uses-permission android:name="android.permission.RECEIVE_BOOT_COMPLETED" />

<!-- AAOS gating -->
<uses-feature android:name="android.hardware.type.automotive" android:required="true" />
```

## Permission tier reference

| Permission | Tier | Granted by | Covers |
|---|---|---|---|
| `CAR_POWERTRAIN` | Normal | install | current gear, selected gear, parking brake and ignition |
| `CAR_EXTERIOR_ENVIRONMENT` | Normal | install | outside temp, night mode |
| `CAR_ENERGY_PORTS` | Normal | install | charge-port connection |
| `CAR_INFO` | Normal | install | battery pack capacity |
| `CAR_ENERGY` | Dangerous | runtime | remaining energy, current usable capacity, charge rate and state, range, charge target and time remaining |
| `CAR_SPEED` | Dangerous | runtime | speed (raw + display-calibrated) |

## Wi-Fi setup and SSID access

**Save profile** stores Companion's receiver settings. **Add to car Wi-Fi**
also asks Android to save a network. The last Android result, the profile
and the current Pi connection are displayed separately. Android decides
when to auto-join a saved network.

Android classifies the SSID as location-sensitive. A named profile requires
device Location and precise location access, including background access for
unattended operation. Companion uses this access to compare the connected network
name with the configured Pi name and to request a Wi-Fi scan. If the named Pi
network is missing, Companion
uses the install-time `CHANGE_WIFI_STATE` permission to request a scan.
Android handles the scan results and selects a saved network to join.
Host-only setups use the Wi-Fi selected by the driver and need no location
grant. If the radio is off, the driver can enable it in car settings.

### Reconnection and local diagnostics (build 40)

When required, the awake service immediately holds a generic Wi-Fi request
without an internet requirement and observes available routes. A named profile
requires an SSID and security match. Scans are due at 20, 30, 60 and 120 seconds after
wake or Wi-Fi loss, then every 45 seconds while disconnected. Android can throttle or
reject scans. System scan results also trigger route checks. The receiver
connection retries directly on a verified Wi-Fi network.

Only **Connect now** in visible settings while parked can open a targeted
local-only request. The manual request has a 90-second timeout. An unavailable
result does not identify the user's choice. No scan, background retry, wake
or diagnostics refresh initiates another selection dialog. The system may
list the temporary connection separately from its saved profile.

Wi-Fi and BLE diagnostics retain the latest 240 events locally. Events
separate the Companion profile write and read-back, vehicle save result,
Android association, internet validation and local TCP hello. An empty
save result leaves persistence unconfirmed. On Android 14 and above a
local-only failure callback can give an additional reason. Neither network
names, addresses, credentials nor vehicle measurements enter this timeline.

The optional internal distance check keeps up to 18,000 timestamped raw
speed samples in RAM after **Start**. It shows aggregate distance, gap count
and the longest interval. **Stop and delete** or process exit clears it.
The check does not add the samples to the persistent event log.

The two times at the top refer to the first TCP hello and the first
authenticated BLE exchange after the same service startup or wake.
They measure elapsed time on the head unit. A physical unlock or boot
can precede this point. Repeated service starts keep the same timing base.

## Optional Bluetooth LE access

While parked, setting up the Pi code and enabling Bluetooth LE requests
`BLUETOOTH_SCAN` (neverForLocation) and `BLUETOOTH_CONNECT`. BLE hardware
is optional. The connected-device foreground service scans for the Pi service
UUID, sends a fixed list of vehicle readings and reads battery responses.
Companion requests balanced mode for 180 seconds from the first scan after
startup, wake, reconfiguration or link loss. Power saver and later attempts
use low power. Diagnostics distinguish the requested mode, scan delay,
match, GATT connection and first authenticated response. Each scan lasts up to 8 seconds and failed
attempts wait 1, 2, 3 and then 5 seconds. When the scanner itself is
unavailable the waits are 1, 2, 5 and then 10 seconds. Permit at most
five scan starts per 31 seconds, including cancelled scans, and respect an
explicit platform throttle with at least a 31-second cooldown.
The Pi code is encrypted with Android Keystore. **Forget code** removes
the saved code and releases the app's GATT client. The service uses no phone,
audio or pairing APIs. The Wi-Fi permissions above still apply when using
a named access point. [Pi setup](../../ex30-companion-runner/docs/battery_ble.md)

## Optional Maps access

Turning on **Google Maps navigation** opens Android's Notification Access settings if needed. The driver grants access to Companion's notification listener there. Companion reads eligible Google Maps guidance only while sharing is enabled. The manifest reserves listener binding for the Android system with `android.permission.BIND_NOTIFICATION_LISTENER_SERVICE`. This access is separate from permission to show the foreground service's own status notification.

## Runtime permission request flow

1. On launch, check `ContextCompat.checkSelfPermission` for each dangerous vehicle permission.
2. If any missing, route to a `RationaleActivity` that explains:
   - What we read (broadly: vehicle telemetry — speed, gear, EV state, etc.)
   - That we **never** write to the car
   - That vehicle readings go to the user's Pi via local Wi-Fi or optional BLE
3. **Grant access** requests the outstanding vehicle permissions through
   Android's multiple-permission contract. After a grant, the running service
   retries the previously blocked property subscriptions on the existing bridge connection.
4. If the driver declines a permission, the bridge forwards the vehicle
   properties it can still read.
