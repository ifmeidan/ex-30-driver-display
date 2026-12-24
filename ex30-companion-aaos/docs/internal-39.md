# Companion 1.0.17 (39) · Internal test review

This candidate targets Android Automotive API 35 and supports API 32+. The maintainer will upload the signed bundle to Internal testing. Do not assume Play approval or in-car validation from a local build. [Field procedure](../../TEST-39-TR.md)

## Screen review

| Surface | Implementation and check |
|---|---|
| Home, IT-1 | The car host renders a pane with the current Pi connection status. Setup and Battery use parked-only click handlers. |
| Battery, PC-1 and PE-1 | Host-rendered lists show the Pi’s current readings alongside AAOS energy. Details require Park and unrestricted car UX. Leaving Park dismisses the screen. The standalone Battery activity has been removed. |
| Setup, PE-1 | MainActivity and RationaleActivity are private setup and permission flows. The template launcher is the only distraction-optimized activity. Diagnostics and connection controls live inside setup. |
| Navigation, PC-1 | Companion has no navigation UI or routing engine. Existing opt-in forwarding of Maps guidance to the paired display remains Wi-Fi only. Review the forwarding feature and the fit of the device readings within the IoT category before expanding the rollout. |

Check the [car quality rules](https://developer.android.com/docs/quality-guidelines/car-app-quality) and [Automotive target SDK requirements](https://support.google.com/googleplay/android-developer/answer/11926878?hl=en) for the destination track. Keep current screenshots of both orientations. Screens in the older build 29 listing predate the transport, battery and distance controls.

## Data and compatibility

A host-only profile can use an existing Wi-Fi network without location access. A named profile verifies the current Wi-Fi name and requests scans while the UI is closed. Its optional background location disclosure and the Play declaration must describe that use. BLE and Maps notification access are optional. Review [permissions](permissions.md), the [privacy policy](privacy_policy.md), and the Console [background location](https://support.google.com/googleplay/android-developer/answer/9799150) and [Data safety](https://support.google.com/googleplay/android-developer/answer/10787469) declarations before wider testing. No developer backend receives these readings. Receiver-side logs remain under the owner’s control.

The v38 and v39 combinations preserve v1 vehicle readings. Only a capable Pi gets the extended BLE payload. A legacy Pi retains its earlier consumption algorithm. A legacy companion has no precision preference. A full build 39 drive, an actual charge and Volvo Wi-Fi auto-join remain field checks. Pause promotion on unexpected selection dialogs, stale readings, duplicate distance, charging misclassification or a visible dashboard reset.
