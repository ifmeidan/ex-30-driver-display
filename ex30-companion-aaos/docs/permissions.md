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
| `CAR_ENERGY` | Dangerous | runtime | remaining energy, current usable capacity, charge rate, range, charge target and time remaining |
| `CAR_SPEED` | Dangerous | runtime | speed (raw + display-calibrated) |

## Wi-Fi setup and SSID access

During setup the driver saves the named network in Android. The system can
then auto-join it on subsequent drives. The awake bridge monitors Wi-Fi and
checks the joined SSID and security type before using a named profile. Once
Wi-Fi is available, it automatically retries the receiver connection as needed.
Android may show a network selection dialog during reconnection.

Android classifies the SSID as location-sensitive. A named profile requires
device Location and precise location access, including background access for
unattended operation. Companion uses this access to compare the connected network
name with the configured Pi name and to request a Wi-Fi scan. If the named Pi
network is still missing 30 seconds after the bridge starts or wakes, Companion
uses the install-time `CHANGE_WIFI_STATE` permission to request a scan.
Android handles the scan results and selects a saved network to join.
Host-only setups use the Wi-Fi selected by the driver and need no location
grant. If the radio is off, the driver can enable it in car settings.

### Reconnection and local diagnostics (build 37)

Companion listens for fresh system scan
results while a named Pi is missing. It matches the configured SSID and
security mode locally and uses the matching access point address (BSSID)
in memory. Diagnostic history contains event times, counts, matched signal strength and connection status. Network names, addresses and passwords stay out of that history.

The first scheduled scan is due 30 seconds after wake. Missing results
trigger retries after 45, 90, 180 and then 300 seconds. A fresh match
starts a 5-second auto-join window, even if AAOS found the AP first.
If needed, the service then replaces the generic Wi-Fi request with a
90-second request for that SSID and BSSID using the saved credentials.
Android can ask for consent. A first request for an AP in this service
session waits for Park and an active screen. Following an unavailable
request, one more attempt is allowed when the same AP is observed again
at least 30 seconds after failure, with a matching profile, in Park with
an active screen. A second failure leaves auto-join running until a wake
or manual retry. The app starts the 10-second route verification timer
only after Android reports an available network for the exact request.

Wi-Fi diagnostics record the release reason and elapsed time. Android
may provide additional local-only failure details on API 34 and later.
**Retry Wi-Fi** resets the retry budget without editing the saved profile.

A successful request is held for the connection lifetime. Link loss
restarts discovery after 10 seconds. Sleep, shutdown and profile changes
release the outstanding callbacks. The same SSID, security, access and
local receiver checks apply to auto-joined and requested networks.

## Optional Bluetooth LE access

While parked, setting up the Pi code and enabling Bluetooth LE requests
`BLUETOOTH_SCAN` (neverForLocation) and `BLUETOOTH_CONNECT`. BLE hardware
is optional. The connected-device foreground service scans for the Pi service
UUID, sends a fixed list of vehicle readings and reads battery responses.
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
