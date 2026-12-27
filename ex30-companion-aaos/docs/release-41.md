# EX30 Companion 1.0.19 (41) and Pi runner

**Internal testing candidate.** The in-car observations below informed the release. Build 41 has been tested in software and on an Automotive emulator. The next step is an in-car check through Google Play Internal testing before promotion to closed testing.

[Installation](../../SETUP.md) · [Türkçe yükseltme ve test](../../TEST-41-TR.md) · [Wire protocol](../pi_bridge/protocol.md) · [Pi calculations](../../ex30-companion-runner/docs/pid_map.md#charge-and-consumption)

## What changes for drivers

- The charge percentage on the Pi and in Companion follows AAOS. The car reports remaining energy and usable capacity in Wh. If usable capacity is missing, nominal capacity from the vehicle can provide the denominator. A missing energy reading or missing capacities leave the percentage unavailable.
- **Average consumption** still offers AAOS and BMS. The BMS estimate uses the change in DID `4801` and the first valid `INFO_EV_BATTERY_CAPACITY` for that charge period. The stored nominal capacity survives a restart. Without a complete BMS baseline, fresh reading and valid capacity the display uses a complete AAOS estimate if available, otherwise a dash. The charging curve keeps the BMS percentage as its horizontal axis.
- **Precise distance** uses timestamped raw speed samples and odometer calibration. The odometer remains the default. Changing the average or distance setting preserves the charge period.
- Wi-Fi and BLE retain the build 40 reconnect schedule. The parked Battery and setup actions are in the header. The release omits the connection timeline, manual distance recorder, Pi test page and capacity comparison. The Pi test helper remains optional for existing field installations.

## Vehicle evidence from earlier builds

Build 39 showed a frozen TCP sample followed by missing telemetry even with BLE exchanges in progress. The Pi now keeps a fresh BLE sample in reserve and checks stalled TCP progress after 0.5 s. A TCP hello alone cannot replace vehicle data. A separate ELM327 startup fault left odometer reads working while battery fields were empty. After the echo verification fix, battery measurements returned and the same charge period resumed at 17.29 km.

On **build 40 with Pi `5675d6a`**, a sampled BLE-only window of about 24 minutes showed no reported BLE gap, AAOS timeout or service restart. This describes the reporting windows only. Vehicle distance was 25.1 km at the stop. The AAOS counter recorded 25.168 km and the Pi displayed 25.15 km after calibration. The car's rounded display limits the precision of this comparison.

| Reading at the same stop | First capture | 16 min 41 s later |
|---|---:|---:|
| Pi distance since charge | 25.154 km | 25.154 km |
| AAOS charge | 83% | 82% |
| BMS charge | 80.598% | 80.332% |
| AAOS estimate, kWh/100 km | 16.52 | 19.10 |
| BMS using the car's 66 kWh nominal capacity, kWh/100 km | 18.37 | 19.07 |
| Experimental 69 kWh calculation, kWh/100 km | 19.21 | 19.94 |

The vehicle displayed 18.0 kWh/100 km near the first capture. At constant distance, AAOS remaining energy fell by 650.2 Wh, exactly one percentage point of the reported 65,020 Wh usable capacity. The BMS-based estimate increased by 175.56 Wh, equivalent to about 631 W over this interval. Those differences reflect two estimates with different resolution and reference points. Neither proves which internal model the BMS uses or establishes a universally correct pack size. Build 41 takes the nominal capacity from each vehicle. Parked consumption can increase the average while distance stays fixed.

## Upgrade coverage

The table describes **software interoperability**. It uses production Kotlin senders and Python receivers with synthetic vehicle and OBD inputs. The TCP runs used local sockets. The BLE runs transported authenticated payloads through a test harness. They did not exercise physical radios, Android scan limits or actual MTU negotiation.

| Combination | Result and boundary |
|---|---|
| Companion and Pi 32, 40 and 41 over TCP | All 9 telemetry pairs and 6 navigation-only cases from 40/41 passed within the older peer's capabilities. Verified stale data and recovery, legacy preferences, and battery replies where supported. |
| Companion 41 → Pi 35–40 and Companion 35–41 → Pi 41 over BLE | 13 pairs × 4 preference combinations × 3 exchanges passed. Another 42 negotiation, 35 capacity and 8 legacy field checks passed, for 241 exchanges in total. We also checked 500 compressed legacy replies. |
| Build 40 trip state → Pi 41 | 80 migration cases across TCP and BLE passed. Checked preserved period, distance, recovered energy and baselines, plus absent, delayed, invalid and changing capacity. Tested synthetic capacities beyond the field vehicle. |
| Companion 40 → 41 on Automotive API 35 | In-place update of local bundle-derived APKs kept the Wi-Fi profile, BMS average and precise distance. The retired gauge control and diagnostics disappeared. The Battery overview showed AAOS with no OBD readings available. |

**Compatibility fix.** A nonzero preference in the first BLE frame used to break Pi 35–36. Every new connection now starts with the original 17 fields. Authenticated replies enable additional fields as described in the [BLE format](../../ex30-companion-runner/docs/battery_ble.md#wire-format). The Pi accepts all four legacy preference masks but ignores the retired charge-source bit. A build 40 client may still show its old selector until updated.

**Limits.** Keep Wi-Fi telemetry enabled with Pi 32. That receiver ignores the AC current limit, has no BLE, battery return or precise distance, and can treat a navigation-only handshake as fresh even without vehicle data. Pi 35–36 cannot select the BMS average. Pi 37–38 can accept the average preference once numeric BMS readings arrive. Precise distance requires both peers to support the trip extension. Update both ends for all features.

## Review and validation

From the repository root, with the [Android build environment](../README.md#building-optional) and a Pi test environment with both requirements files installed, run the following checks. Instrumentation requires an Automotive emulator. Release signing uses the maintainer's local configuration.

```sh
(cd ex30-companion-aaos && ./gradlew :app:testDebugUnitTest :app:verifyReadOnly :app:lintRelease :app:bundleRelease)
(cd ex30-companion-aaos && ./gradlew :app:connectedDebugAndroidTest)
(cd ex30-companion-runner && QT_QPA_PLATFORM=offscreen python -m pytest -q)
```

The [Android transport tests](../app/src/test/java/com/ex30companion/TransportPreferencesTest.kt) and [Pi charge-period tests](../../ex30-companion-runner/tests/test_bms_trip.py) cover the main regressions. The historical interoperability matrix was a separate release check. For a repeat, use revisions 32 `c42ae40`, 35 `caccd3f`, 36 `fd450cb`, 37 `0698cf6`, 38 `828bb90`, 39 `fc03ff2` and 40 `5675d6a`. Use a temporary state directory and a disposable BLE key. For each pair check both consumption and distance preferences, the first frame after reconnect, missing and delayed readings, preference changes, stale data and recovery with a new speed sample.

1. Install over the prior version. In Park check the header actions, both link states and unavailable readings with the Pi disconnected. Check setup and the Battery overview with the Pi online. Verify parked actions are restricted when driving using the emulator.
2. Check the [permissions](permissions.md) and [privacy policy](privacy_policy.md). Compared with 32, BLE adds optional Nearby devices access for scanning and connecting. Build 41 adds no permissions over 40. Maps sharing remains optional and uses Wi-Fi.
3. On the actual EX30, repeat sleep and wake, phone audio coexistence, BLE fallback during Wi-Fi loss, the return to TCP, service restart and a full charge-to-drive transition. Compare the remaining charge time with the vehicle during an active charge. Its EX30-specific minute interpretation still needs field confirmation.
4. After several days of Internal testing, review the results before promoting the same artifact. Keep private logs, keys, routes and signing files out of the PR.
