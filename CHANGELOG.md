# EX30 Driver Display version notes

This history covers Companion builds and Raspberry Pi runner changes since the first closed-test snapshot. All listed builds support Android Automotive 12L (API 32) and later. Google Play rollout dates appear where confirmed.

To check your installed Companion version, open **Settings → Apps → EX30 Companion** on the head unit.

## Unreleased

### Raspberry Pi runner

- Preserve precise distance and average consumption across a parked AAOS counter restart. An unchanged odometer can no longer round the trip up to the next kilometre. [Distance and calibration](ex30-companion-runner/docs/pid_map.md#distance-and-calibration)

### Companion 1.0.19 (build 41) · internal candidate

- Use the vehicle’s AAOS charge percentage on the dashboard and in the parked Battery overview. Ignore the former BMS gauge setting on upgrade. Keep the independent trip average and distance settings.
- Estimate BMS trip energy from the first valid nominal capacity the vehicle reports for the charge period. Remove the field comparison and fixed pack assumptions. Keep the BMS charging curve, the saved trip and the ELM327 startup check.
- Start every BLE session with the original 17 vehicle fields. Add preferences and trip counters only when the Pi reply indicates support. [Compatibility tests](ex30-companion-aaos/docs/release-41.md#upgrade-coverage)
- Remove the connection timeline and manual distance test from signed releases. Keep normal connection status, automatic reconnection and the cumulative distance counter. [Internal test guide](TEST-41-TR.md)

### Pi follow-up for Companion 1.0.18

- Verify echo suppression after slow ELM327 resets before polling the battery. Keep strict response checks for BMS measurements.
- Compare 66 and 69 kWh estimates in the Pi field test. Both use the same BMS charge drop and distance since the last charge. The regular display and range projection retain the vehicle's nominal capacity.

### Companion 1.0.18 (build 40) · internal candidate

- Keep fresh authenticated BLE telemetry ready while TCP is active. Switch on socket close or when TCP stops advancing. Reject delayed updates that would roll back distance. Expire a frozen speed independently of the vehicle feed.
- Restart the Wi-Fi search schedule at wake and Wi-Fi loss. Request scans at 20, 30, 60 and 120 seconds, then every 45 seconds while needed. Request balanced BLE discovery for the first three minutes unless power saver is on.
- Move parked home actions to the top and put the two independent connection states on one line.
- Keep distance and consumption on the same last-charge period. Show the effective source when a complete AAOS period replaces incomplete BMS data. Plot BMS charge percentage against AAOS charging power. Read EX30 time-to-target in minutes on the Pi.
- Add an optional one-boot AP trial, disabled by default. [Upgrade and field checks](https://github.com/ifmeidan/ex-30-driver-display/blob/b9aab3acd969c3d25a7a7e92722772a037c1c04d/TEST-40-TR.md)

### Companion 1.0.17 (build 39) · internal candidate

- Monitor the saved Wi-Fi route silently at startup and on disconnect. Keep automatic scans at 30 seconds and then every 45 seconds when permitted. Reserve the Android device picker for **Connect now** in parked settings.
- Transfer display ownership from BLE with the first valid Wi-Fi snapshot. Keep navigation on its own Wi-Fi path. Show current battery readings in parked car-host templates, with light and dark setup screens and live Pi source feedback.
- Calculate BMS trip energy from DID 4801 charge change and the first real AAOS nominal capacity of the period. Keep the AAOS remaining Wh estimate separate. Persist both across restarts. Detect sustained charging separately from plug presence and label uncertain or partial periods in local diagnostics.
- Add optional precise distance from timestamped raw AAOS speed with DD01 calibration. The odometer and AAOS estimates remain the defaults. Older peers retain their v1 packets. [Field checks and limitations](https://github.com/ifmeidan/ex-30-driver-display/blob/fc03ff2ecaf636c0bcd2c7751d0cd3adae5869ac/TEST-39-TR.md)

### Companion 1.0.16 (build 38) · internal candidate

- Request the saved Pi network on startup and link loss. While disconnected, schedule an app scan at 30 seconds and every 45 seconds after that, subject to Android throttling. Keep the current request alive during scans.
- Report local profile persistence, Android save results and internet validation separately. The connection diagnostics show first TCP hello and authenticated BLE data times relative to the same wake.
- Shorten BLE retries, limit scan starts across service restarts and keep the phone’s Bluetooth profiles untouched. On the Pi, `pi35 reconnect` summarizes both links from filtered events.

### Companion 1.0.15 (build 37) · internal candidate

- Choose Wi-Fi, Bluetooth LE or both for vehicle readings and battery data. Maps sharing uses Wi-Fi independently.
- Select AAOS or BMS separately for charge and average consumption. The matching Pi runner tracks both estimates in parallel. Validate BMS consumption on a measured drive before promoting this build.
- Replaced the battery test pages with the parked battery dashboard. The Pi keeps its normal gauges. Wi-Fi diagnostics show the request outcome and offer a manual retry.
- A fresh sighting of the same access point can trigger one more connection request following an early failure. The app waits for Android to return a network before starting route verification.

### Companion 1.0.13 (build 32) · prepared for closed testing

- If the car has yet to join the configured Pi Wi-Fi 30 seconds after Companion starts or wakes, Companion asks Android to scan for nearby networks once. With **Auto-connect** enabled, Android can discover and rejoin the saved Pi network while car Wi-Fi settings are closed.

### Companion 1.0.12 (build 30)

- Use **Save and connect** once during parked Wi-Fi setup. On later drives, Companion watches for the saved network and retries automatically if the Pi starts late or disconnects.
- The car shows **Wi-Fi connected · Waiting for Pi receiver** until Companion connects to the receiver and sends its greeting.

### Companion 1.0.11 (build 29)

- The car launcher and bridge notification open a host-rendered screen showing the Pi driver display’s connection state.
- While parked, choose **Set up display** to edit receiver Wi-Fi, grant vehicle access or configure Google Maps sharing. Saving or cancelling Wi-Fi setup returns to display status.

### Companion 1.0.10 (build 28) · planned closed beta

- The Pi uses remaining battery energy divided by the vehicle's current usable capacity. Where the car only provides nominal capacity, the Pi uses that reading. Before either reading is available the default is 66,000 Wh.
- The Pi records both reported capacities in Wh and their difference. A charge target and an estimated time remaining appear on the charging screen when the car supplies them. Both are read-only. [Battery capacity history](SETUP.md#battery-capacity-history)

### Pi dashboard

- The Pi speed digits are smaller. The brake and power gauges sit equally far from the speed center, and the parked trip panel is vertically centered between the clock and footer.
- On the Pi drive screen, long Maps instructions wrap and up to two additional lines can show a following maneuver or arrival estimate supplied by the notification. When Maps exits guidance, the drive screen clears its route text and artwork, including recurring app-status or road-only posts. Selecting P shows the parked trip totals, with space for wide consumption readings. [Before and after](ex30-companion-runner/docs/dashboard_comparison/README.md)

## 29 November 2026 · Companion 1.0.9 (build 23) · prepared for closed testing

### Android Automotive Companion

- From the parked home screen, open **Wi-Fi settings** to choose the Pi, or turn on **Google Maps navigation** to share guidance. The old diagnostics, navigation history and simulator controls have been removed. [Companion screenshots](ex30-companion-aaos/docs/play-store/README.md)
- With notification access granted, Companion forwards the available Maps text, street or destination name, ETA and original guidance artwork to the selected Pi. A road-only update clears the old arrow and ETA. The receiver keeps the current notification in memory and excludes route content from logs.
- After startup, wake or a dropped connection, automatic Wi-Fi attempts begin at 15 seconds and repeat every five seconds through 45 seconds. **Save and connect** starts an immediate attempt. Granting vehicle permissions makes the newly available readings eligible for forwarding on the current connection.

### Raspberry Pi dashboard

- While driving, the right panel displays the current Maps notification. Selecting P shows trip and session totals. Range estimates align under the battery. The odometer shares the trip readings’ baseline and size. [Six route examples and a live Android Automotive 15 check](ex30-companion-runner/docs/navigation_display.md)
- The VOLVO startup wordmark leads into separate OBD and cabin connection indicators. Plugging in shows measured charging power and its curve. Cabin-link loss blanks the power reading and pauses sampling.
- Above 50 °C, the measured pack temperature appears in amber. Above 60 °C, the centered warning preserves speed and gear while driving, or charge level and kW while charging. [Dashboard gallery](ex30-companion-runner/docs/modern_ui.md)

**Upgrade from 1.0.8**

Update Companion and the Pi runner together to use the new notification format. Start the runner with `--aaos-nav`, then enable **Google Maps navigation** again while parked and grant Android Notification Access. [Navigation setup](SETUP.md#share-google-maps-navigation) · [PR #14](https://github.com/ifmeidan/ex-30-driver-display/pull/14)

## 28 November 2026 · Quiet Wi-Fi reconnect and parked navigation history

[Pull request #12](https://github.com/ifmeidan/ex-30-driver-display/pull/12)

### AAOS · Companion 1.0.8 (build 22) · targets Android 15

- The bridge waits ten seconds after startup or wake, then connects in the background when Android joins the saved Pi network. For a named profile, it checks both the SSID and Wi-Fi security type. Wi-Fi must be enabled in car settings.
- Existing Pi settings carry over from 1.0.7. While parked, grant precise location access **Allow all the time** so Companion can verify the SSID in the background. Host-only setups can continue with the network selected in car settings. [1.0.8 Wi-Fi setup](https://github.com/ifmeidan/ex-30-driver-display/blob/30c5aad735e608216361d26d62de83a3945e23d0/SETUP.md#7-configure-the-app-one-time-while-parked)
- Google Maps guidance now uses more of the notification’s text and maneuver icons. Conflicting icon directions leave the maneuver unreadable, and a duplicated trip distance is excluded from the turn distance. An explicit arrival can reach the Pi after an unreadable cue or when Maps immediately removes its notification.
- To diagnose a drive, turn on **Nav → Nav Debug → Record navigation on this device** while parked. After parking, scroll through the latest 500 local events, including unreadable maneuvers and final updates without a recognized arrival. History survives an app restart and can be cleared on the head unit. [1.0.8 navigation history](https://github.com/ifmeidan/ex-30-driver-display/blob/30c5aad735e608216361d26d62de83a3945e23d0/SETUP.md#review-navigation-after-a-drive)

### Raspberry Pi runner

The receiver protocol stays compatible. Existing Pi installations can use this Companion build without a runner update. The access-point installer and setup guide now describe Android's saved-network flow.

## 27 November 2026 · Version history published on GitHub

[Documentation change #10](https://github.com/ifmeidan/ex-30-driver-display/pull/10)

### AAOS · Companion 1.0.7 (build 21) · targets Android 15

The app README now links to the closed-test history. This documentation update keeps the same Companion build.

### Raspberry Pi runner

Pi owners can now see from the project README which updates require new runner software. This entry changes documentation only.

## 27 November 2026 · Reconnect to the display after a restart

[Commit 7c2a998](https://github.com/ifmeidan/ex-30-driver-display/commit/7c2a9988320ae1f1d6368720279ed545daabe902)

### AAOS · Companion 1.0.7 (build 21) · targets Android 15

- **One-time setup while parked.** Enter the Pi host address (`192.168.4.1` for the default Pi setup), tap **Wi-Fi**, and enter the receiver’s exact network name. For a WPA2 network, enter its password. Tap **Save and connect** and approve Android’s connection request. The head unit saves the network name locally and encrypts the password with Android Keystore.
- **On the next drive.** Companion requests the saved network when the head unit starts or wakes. If a previously connected receiver takes longer to power up, Companion retries up to three times. If Wi-Fi is off, tap **Connect → Open Wi-Fi settings** to turn it on. If you dismiss the network request, tap **Connect** when you want to try again.
- **Upgrading an existing setup.** Your saved Pi address carries over. Leave the Wi-Fi name empty to keep joining the network in car settings. You can switch to automatic reconnection later by entering the network name and password. [1.0.7 setup guide](https://github.com/ifmeidan/ex-30-driver-display/blob/7c2a9988320ae1f1d6368720279ed545daabe902/SETUP.md#7-configure-the-app-one-time-while-parked)
- **Tested on Android Automotive 15.** The test receiver received fresh vehicle data after a full emulator reboot, after switching Wi-Fi off and on, and when the receiver’s access point came online 65 seconds after ignition. A host-only setup also continued sending data after an upgrade.

### Raspberry Pi runner

The Pi access-point installer now prints the app setup steps, including the configured SSID and Pi address. The Wi-Fi fix runs on the head unit. An existing Pi access point and receiver can pick up the reconnected app without reinstalling the runner.

## 26 November 2026 · Experimental Google Maps guidance forwarding

[Commit 523dd2b](https://github.com/ifmeidan/ex-30-driver-display/commit/523dd2b0ac4d3e9a9d91b8cca2d8122cebfac672)

### AAOS · Companion 1.0.6 (build 20) · targets Android 15

The source still identified as 1.0.6 (build 20) when this change landed, after the October rollout. The 1.0.7 build includes the feature. Companion can forward the next maneuver and distance from active Google Maps guidance, plus the roundabout exit or arrival side when available.

Forwarding defaults to off. Tap **Nav: OFF** and grant Android **Notification Access** to enable it. Tap **Nav: ON** to turn it off again. Street names, destinations and raw notification text stay out of the messages. [Navigation protocol at this commit](https://github.com/ifmeidan/ex-30-driver-display/blob/523dd2b0ac4d3e9a9d91b8cca2d8122cebfac672/ex30-companion-aaos/pi_bridge/protocol.md#nav--experimental-opt-in-turn-by-turn-maneuver-update)

### Raspberry Pi runner

Update the runner to this commit or later and start it with `--aaos-nav` to receive cues. The receiver keeps the latest cue in memory for custom displays and clears it after 15 seconds without a refresh. For a parked test, add `--aaos-nav-diag` to see the maneuver and distance in the log. The stock dashboard has no turn-arrow view in this build.

## 29 September 2026 · Restore the connection controls on Android 15

[Commit be10605](https://github.com/ifmeidan/ex-30-driver-display/commit/be10605dd7d427c99effbb98255ca3e31bac33aa)

### AAOS · Companion 1.0.6 (build 20) · targets Android 15

On some Android 15 head units, the vehicle-data list appeared but the Pi host field and **Connect** button were hidden. This update restored the connection row so drivers could enter the receiver’s address again. Joining the receiver’s Wi-Fi was still a manual step in this version.

The maintainer announced the 1.0.6 rollout on 3 October. On 12 October, a tester confirmed the connection bar worked on their head unit and reported having to rejoin their ESP32 network after each restart. That second report led to the Wi-Fi change in 1.0.7. [Rollout announcement](https://github.com/ifmeidan/ex-30-driver-display/issues/2#issuecomment-5972371814) · [Tester’s report](https://github.com/ifmeidan/ex-30-driver-display/issues/2#issuecomment-6130456854)

### Raspberry Pi runner

No runner files changed. The connection-bar fix only requires the head-unit app update.

## 25 August 2026 · Target Android Automotive 15

[Commit 0b710ae](https://github.com/ifmeidan/ex-30-driver-display/commit/0b710ae387d4769d8ac2d84c451411dcc728db3d)

### AAOS · Companion 1.0.5 (build 19) · targets Android 15

Companion began targeting Android 15 (API 35) and continued to support Android Automotive 12L (API 32). The update used the existing Pi address and manual Wi-Fi setup. A closed-test participant later confirmed build 19 was installed on their Android 15 head unit and reported the missing connection controls fixed in 1.0.6. [Android 15 report](https://github.com/ifmeidan/ex-30-driver-display/issues/2)

### Raspberry Pi runner

No runner files changed. Existing receivers can keep using the same Wi-Fi and bridge settings.

## 20 July 2026 · Closed-test integration with the car launcher

[Commit 3511728](https://github.com/ifmeidan/ex-30-driver-display/commit/3511728a35d2d9233efb5b096f591ec2112f4908)

### AAOS · Companion 1.0.4 (build 17) · targets Android 14

Companion added the Android for Cars app category and template used for its Automotive Google Play listing. If the car opens a screen directing you to the home screen, open **EX30 Companion** from the car launcher to reach the Pi connection controls and vehicle data.

### Raspberry Pi runner

No runner files changed. The launcher integration applies to the app installed on the car.

## 19 July 2026 · First repository snapshot of the closed test

[Commit 1e47fe2](https://github.com/ifmeidan/ex-30-driver-display/commit/1e47fe2ea9c33c9ad78ed885d67fb95ceea5111e)

### AAOS · Companion 1.0.2 (build 15) · targets Android 14

The setup guide at this point identified **1.0.1** as the version available to closed testers. The first commit already contained the **1.0.2** source. [Original closed-test instructions](https://github.com/ifmeidan/ex-30-driver-display/blob/1e47fe2ea9c33c9ad78ed885d67fb95ceea5111e/README.md#getting-the-aaos-app)

Testers joined the Pi’s Wi-Fi in car settings, entered its address in Companion and tapped **Connect**. The app remembered the address and streamed read-only vehicle data, including display speed, battery level, range, gear and charging state. Drivers could inspect live readings while parked. The background service could start on boot, pause when the driver left and keep the bridge active while the charge port was connected.

### Raspberry Pi runner

The first snapshot included the Wi-Fi receiver and the Bluetooth OBD2 reader. The drive screen combined the car’s display speed, range and gear with OBD2 readings such as brake pressure and battery temperature. It supported day and night themes, a trip computer and a charging screen with charging power and a curve. If the head-unit feed went stale, the speed readout cleared to avoid leaving an old speed on screen.
