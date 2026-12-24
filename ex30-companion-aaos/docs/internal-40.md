# Companion 1.0.18 (40) · Internal testing

The maintainer will upload the signed AAB to Internal testing. An emulator install is a local check. Play review and validation in the EX30 are still pending.

- **Home** uses one status line for Bluetooth LE and Wi-Fi. A navigation-only connection counts as an active Wi-Fi link. Battery and setup use parked-only header actions. On Car App API levels below 7 the setup action uses a gear icon. The host controls final sizing.
- **Network** observes routes immediately. The named profile scan deadlines are 20, 30, 60 and 120 seconds from wake or link loss, then every 45 seconds while disconnected. A declined scan does not stop the schedule. Only an explicit parked action can open a selection prompt.
- **Bluetooth** requests balanced scanning during the first three minutes from the first scan unless power saver is active. Discovery limits remain in force. Diagnostics record the requested scan mode, match and GATT timings, and authenticated data.
- **Data** stays on schema 1. Each raw speed delta repeats the available display speed. Distance still uses raw speed. There are no new permissions, transmitted field names or telemetry history screens.
- **Pi update** provides the faster fallback, charge-period display, BMS curve and EX30 time conversion. Use both updates together for the [field test](../../TEST-40-TR.md). Preserve the saved network and BLE code. The optional early AP trial is a separate Pi boot experiment.
