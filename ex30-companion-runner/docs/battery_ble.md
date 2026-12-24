# Pi Bluetooth LE and battery dashboard

The Pi advertises one private-service UUID as a Bluetooth Low Energy peripheral. The head unit is the GATT client. The existing OBD reader remains the only process talking to the adapter. BLE never changes radio power, requests pairing, manages phone devices or registers an audio or hands-free profile. The Pi and head unit still share physical radios with other connections. Test coexistence on the parked car before relying on this build.

## One-time setup

Use the display service account in the runner directory. A powered adapter with BlueZ GATT server and LE advertising support is required. Check `bluetoothctl show` for the active controller. The Android client needs an ATT MTU of at least 247 bytes. Keep the key outside the checkout.

```sh
venv/bin/python -m pip install -r requirements-ble.txt
venv/bin/python -m aaos_bridge.ble_server --init "$HOME/.config/ex30/companion.key"
```

While parked, open **Set up display** and select **Bluetooth LE** or **Both** to enter the 32 hex digits. Keep the key private. The command refuses to replace an existing file. The runner accepts an owner-only key file and never prints its contents at startup. To rotate the key, create another file, change the launch path and update Companion.

Add these arguments to the existing runner invocation, keeping existing arguments such as `--aaos-nav`. Use the absolute key path belonging to the display user in a systemd service. Do not run a second copy against the same OBD adapter.

```sh
--ble-key /home/YOUR_USER/.config/ex30/companion.key
```

The standard service uses `cage -- /path/to/scripts/launch.sh`. The script forwards these arguments to Python. With the new arguments active, `journalctl -u driver-display -f` should show `BLE battery service advertising`. If BlueZ is unavailable the peripheral retries without resetting the adapter. Select **Wi-Fi** in Companion and remove `--ble-key /path/to/key` on the Pi to stop advertising. The battery dashboard also works over Wi-Fi without a key. The optional `--battery-lab` flag enables [rotating local diagnostics](pid_map.md#trip-diagnostics).

In **Both**, the Pi stages authenticated BLE snapshots while preferring fresh TCP vehicle readings. The [receiver](aaos_bridge.md#receiver) can switch to a valid standby snapshot immediately on TCP closure, or to newer BLE data after 0.5 s of stalled TCP telemetry. A handshake or heartbeat cannot take over from BLE. BLE vehicle snapshots expire three seconds after receipt. Companion prefers fresh BLE battery replies and falls back to Wi-Fi. Each reply expires after 4.5 seconds. **Bluetooth LE** keeps a separate navigation-only TCP connection when Maps sharing is enabled.

The main gauge follows AAOS. Changing the average consumption or distance option preserves the trip. [Source calculations and fallback rules](pid_map.md#charge-and-consumption)

## Check the link while parked

1. Let the phone auto-connect normally. Start audio, then select **Both** in Companion. Confirm that the phone stays connected, playback continues and a normal test call still routes through the car.
2. Check the BLE status and live battery screen. Extra reads require fresh vehicle data, P, zero speed and an awake car or a connected charge port. Confirm the Pi receives the vehicle fields and Companion receives battery readings. Repeat after the display sleeps and wakes.
3. On any interruption, select **Wi-Fi** in Companion and retain Wi-Fi. No device unpairing or adapter restart is needed by this feature.

## Wire format

Each cycle uses a fresh 16-byte challenge, one authenticated write and a response read. The server rejects reused writes and expires exchanges after ten seconds. The per-install service identifier is derived from the key and can be visible to nearby scanners. Navigation stays on Wi-Fi. The Pi accepts no OBD commands over this link.

The request is a UTF-8 JSON array. Each accepted vehicle snapshot replaces the previous readings. Slot numbers below start at 1.

| Slots | Meaning |
|---|---|
| 1–17 | Vehicle readings in [`VEHICLE_FIELDS` order](../aaos_bridge/telemetry.py), with `null` for unavailable fields. |
| 18 | `display_prefs` is 0 for AAOS consumption or 2 for BMS consumption. Accept legacy 1 and 3 and ignore bit 0. Zero is omitted unless slot 19 follows. |
| 19 | [Trip array](../../ex30-companion-aaos/pi_bridge/protocol.md#trip-and-speed-extensions) with the distance preference, charge state and cumulative speed counter. `speed_ns` travels only over TCP. |

Build 41 starts every GATT connection with **17 slots**, even if BMS consumption or precise distance is selected. The client learns extensions from authenticated replies for that connection.

- Pi 35–36 return the raw `4801` alongside numeric `bms_soc` and only accept 17 slots.
- Pi 37–38 omit raw DIDs. A numeric-only reply with valid `bms_soc` and no `4801` lets the client send a nonzero preference in slot 18. Empty or auxiliary-only replies do not identify those peers.
- Pi 39 and later advertise `"_trip":1`. This enables both the preference and a complete trip array on the next write. The Pi uses DD01 when the extension is absent.

Builds 39–40 can send an 18th slot on their first write. For those clients paired with Pi 35–36, set both sources to AAOS or upgrade either endpoint. [Upgrade tests](../../ex30-companion-aaos/docs/release-41.md#upgrade-coverage)

At MTU 247 the write has a 216-byte plaintext budget. Companion rounds selected numeric fields if needed, then omits the trip extension if it still cannot fit. The compressed battery reply is limited to 512 bytes including nonce and authentication tag. The runner’s `dashboard()` sends the same numeric readings and optional [`_active` source feedback](../../ex30-companion-aaos/pi_bridge/protocol.md#battery-source-feedback) over BLE and TCP. In BLE, both `_active` and `_trip` are at the root of the decoded reply. If space runs short, the encoder drops optional raw DID data when present, then `_active`, then `_trip` to preserve readings.

The implementation uses [BlueZ GATT](https://bluez.readthedocs.io/en/latest/gatt-api/), [LE advertising](https://bluez.readthedocs.io/en/latest/advertising-api/) and [AES-GCM](https://cryptography.io/en/latest/hazmat/primitives/aead/#cryptography.hazmat.primitives.ciphers.aead.AESGCM). Run `venv/bin/python -m pytest -q tests/test_ble_battery.py` to exercise the protocol and mocked GATT calls offline.
