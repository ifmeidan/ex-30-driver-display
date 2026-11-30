# EX30 Companion for Android Automotive

EX30 Companion runs on the Volvo EX30’s head unit. It sends read-only vehicle properties and optional Google Maps notifications over local Wi-Fi to the Raspberry Pi driver display. Testers install the app through the car’s Google Play closed testing track. [Driver display](../README.md) · [Setup](../SETUP.md) · [Version 1.0.9 release notes](../CHANGELOG.md)

## What it does

- Subscribes to up to 16 vehicle properties via `CarPropertyManager`. Readings include speed, remaining battery energy, power, range, gear, ignition, parking brake, charge port, ambient temperature, night mode, nominal and current usable capacity, charge target and estimated charge time. The catalog with
  per-property status lives in
  [`docs/properties.md`](docs/properties.md).
- Streams them as line-delimited JSON over TCP to the Pi at `:7878` —
  wire protocol in [`pi_bridge/protocol.md`](pi_bridge/protocol.md).
- Starts connecting 15 seconds after startup, wake or a dropped connection, then retries every five seconds for 30 seconds.
- The parked setup screen shows **Wi-Fi settings** and **Google Maps navigation**. In version 1.0.9, the switch shares the current notification’s text, ETA and artwork with the selected Pi. Use the matching Pi runner with `--aaos-nav`. [Setup guide](../SETUP.md#share-google-maps-navigation)
- Goes quiet when you leave the car (ignition/screen-off detection) so
  it never drains the 12 V battery or holds the vehicle network awake;
  stays up while charging so the Pi can render the charging screen.
- **Read-only by construction**: no `setProperty` anywhere, enforced by
  a build-time source scan — see
  [`docs/safety_warranty.md`](docs/safety_warranty.md).

### Parked setup on Android Automotive 15

These in-app captures show Companion 1.0.9 on a generic Android Automotive 15 emulator.

| Parked setup | Wi-Fi settings |
|---|---|
| ![Companion home with receiver Wi-Fi settings and optional Maps sharing](docs/play-store/landscape/01-parked-setup.png) | ![Wi-Fi setup with the local receiver address and network settings](docs/play-store/landscape/03-wifi-settings.png) |

The full gallery includes the first-run vehicle access explanation and the parked home with sharing enabled, in portrait and landscape. [All eight Google Play screenshots](docs/play-store/README.md)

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
