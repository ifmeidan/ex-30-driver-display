# EX30 Companion — AAOS app

The Android Automotive OS (AAOS) half of the
[EX30 driver display project](../README.md): an app that runs on the
Volvo EX30's head unit, subscribes to a small read-only set of vehicle
properties through the public `android.car` API, and streams them over
the car's WiFi to the Raspberry Pi display
([`../ex30-companion-runner/`](../ex30-companion-runner/)).

This folder is published primarily as a **methodology reference** — so
you can see exactly how the app was built, which properties the retail
EX30 actually grants, and how the bridge works. You don't need to build
it yourself: the app is distributed through Google Play (closed beta
today, public once the conditions are met — see the
[setup guide](../SETUP.md)).

For changes to Wi-Fi, Android compatibility and optional features in each build,
see the [AAOS and Raspberry Pi runner version notes](../CHANGELOG.md).

## What it does

- Subscribes to 13 vehicle properties (speed, SoC, battery power, range,
  gear, ignition, parking brake, charge port, ambient temperature, night
  mode, pack capacity) via `CarPropertyManager`. The catalog with
  per-property status lives in
  [`docs/properties.md`](docs/properties.md).
- Streams them as line-delimited JSON over TCP to the Pi at `:7878` —
  wire protocol in [`pi_bridge/protocol.md`](pi_bridge/protocol.md).
- Starts connecting 15 seconds after startup, wake or a dropped connection, then retries every five seconds for 30 seconds.
- The parked setup screen shows **Wi-Fi settings** and **Google Maps navigation**. On this local branch, the switch shares available notification text, ETA and artwork with the selected Pi. Use the matching Pi runner with `--aaos-nav`. [Setup guide](../SETUP.md#share-google-maps-navigation)
- Goes quiet when you leave the car (ignition/screen-off detection) so
  it never drains the 12 V battery or holds the vehicle network awake;
  stays up while charging so the Pi can render the charging screen.
- **Read-only by construction**: no `setProperty` anywhere, enforced by
  a build-time source scan — see
  [`docs/safety_warranty.md`](docs/safety_warranty.md).

### Parked setup on Android Automotive 15

These screenshots show the local branch running on the generic API 35 emulator.

- [Companion home](docs/screenshots/companion-home.png)
- [Wi-Fi settings and receiver address](docs/screenshots/companion-wifi.png)
- [Google Maps navigation enabled](docs/screenshots/companion-nav-on.png)

The [Google Play screenshot set](docs/play-store/README.md) shows four app screens in both automotive orientations.

## Layout

| Path | Purpose |
|---|---|
| `app/` | The Android Studio project (Kotlin, package `com.ex30companion`) |
| `docs/properties.md` | Property catalog — what the retail EX30 grants, blocks, and why |
| `docs/permissions.md` | Per-property permission tier + how grants work on AAOS |
| `docs/safety_warranty.md` | Read-only invariants and how they are enforced |
| `docs/privacy_policy.md` | The app's privacy policy |
| `pi_bridge/protocol.md` | Wire protocol between the app and the Pi receiver |

## Building (optional)

Standard Android Gradle project: open in Android Studio (AGP 9.x,
JDK 17) and assemble a debug build.

The minimum supported version is Android Automotive 12L (API 32).
The app builds against and targets Android 15 (API 35). The WiFi reconnect
flow was also tested on an Android Automotive 15 emulator with a WPA2 access point.

```bash
./gradlew assembleDebug     # debug APK
./gradlew bundleRelease     # release AAB (Play upload format)
```

### Release signing

Release builds look for `keystore.properties` in this directory. It and
the keystore it points at are **git-ignored** — they never leave the
maintainer's machine, and this repository ships neither. Without them,
`bundleRelease` still builds; the output is simply unsigned.

To sign your own builds, create your own upload key and a matching
`keystore.properties` (values yours, keys exactly these):

```properties
storeFile=upload-keystore.jks
storePassword=…
keyAlias=…
keyPassword=…
```

`storeFile` is resolved relative to this directory. Google Play App
Signing then holds the real app-signing key; the upload key only proves
who is uploading, so keep it backed up somewhere safe — losing it means
asking Google to reset the upload key.
