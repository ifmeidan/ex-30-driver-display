# Pi Bluetooth LE and battery dashboard

The Pi advertises one private-service UUID as a Bluetooth Low Energy peripheral. The head unit is the GATT client. The existing OBD reader remains the only process talking to the adapter. BLE never changes radio power, requests pairing, manages phone devices or registers an audio or hands-free profile. The Pi and head unit still share physical radios with other connections. Test coexistence on the parked car before relying on this build.

## One-time setup

Use the display service account in the runner directory. A powered adapter with BlueZ GATT server and LE advertising support is required. Check `bluetoothctl show` for the active controller. The Android client needs an ATT MTU of at least 247 bytes. Keep the key outside the checkout.

```sh
venv/bin/python -m pip install -r requirements-ble.txt
venv/bin/python -m aaos_bridge.ble_server --init "$HOME/.config/ex30/companion.key"
```

Enter the 32 hex digits in Companion's Bluetooth settings while parked. Keep the key private. The command refuses to replace an existing file. The runner accepts an owner-only key file and never prints its contents at startup. To rotate the key, create another file, change the launch path and update Companion.

Add these arguments to the existing runner invocation, keeping existing arguments such as `--aaos-nav`. Use the absolute key path belonging to the display user in a systemd service. Do not run a second copy against the same OBD adapter.

```sh
--ble-key /home/YOUR_USER/.config/ex30/companion.key
```

The standard service uses `cage -- /path/to/scripts/launch.sh`. The script forwards these arguments to Python. With the new arguments active, `journalctl -u driver-display -f` should show `BLE battery service advertising`. If BlueZ is unavailable the peripheral retries without resetting the adapter. Select **Wi-Fi** in Companion and remove `--ble-key /path/to/key` on the Pi to stop advertising. The battery dashboard also works over Wi-Fi without a key. The optional `--battery-lab` flag enables a rotating local diagnostic file. Neither device needs a test page.

In **Both**, fresh TCP telemetry takes priority on the Pi and a fresh BLE snapshot takes priority on the head unit. **Bluetooth LE** keeps a separate, navigation-only Wi-Fi connection when Maps sharing is enabled. The charge and average consumption controls are independent. [Source calculations](pid_map.md)

## Check the link while parked

1. Let the phone auto-connect normally. Start audio, then select **Both** in Companion. Confirm that the phone stays connected, playback continues and a normal test call still routes through the car.
2. Check the BLE status and live battery screen. Extra reads require fresh vehicle data, P, zero speed and an awake car or a connected charge port. Confirm the Pi receives the vehicle fields and Companion receives battery readings. Repeat after the display sleeps and wakes.
3. On any interruption, select **Wi-Fi** in Companion and retain Wi-Fi. No device unpairing or adapter restart is needed by this feature.

## Wire format

Each read cycle uses a fresh 16-byte challenge, one authenticated write and a response read. No commands are forwarded to OBD. The request holds the ordered numeric, enum and boolean values in [ble_protocol.py](../aaos_bridge/ble_protocol.py). Navigation stays on Wi-Fi. The response holds a compressed battery snapshot capped at 512 bytes including the nonce and authentication tag. The server rejects reused writes and expires exchanges after ten seconds. The per-install service identifier is derived from the key and can be visible to nearby scanners.

The implementation uses [BlueZ GATT](https://bluez.readthedocs.io/en/latest/gatt-api/), [LE advertising](https://bluez.readthedocs.io/en/latest/advertising-api/) and [AES-GCM](https://cryptography.io/en/latest/hazmat/primitives/aead/#cryptography.hazmat.primitives.ciphers.aead.AESGCM). Run `venv/bin/python -m pytest -q tests/test_ble_battery.py` to exercise the protocol and mocked GATT calls offline.
