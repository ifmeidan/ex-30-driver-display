"""Synthetic boot journals only. No system commands or real interfaces."""
import runpy
import subprocess
from pathlib import Path
from types import SimpleNamespace

import pytest


@pytest.fixture
def tool():
    return runpy.run_path(str(Path(__file__).resolve().parents[2] / 'pi35'))['main'].__globals__


def test_boot_ignores_clock_jump_and_later_restarts(tool, capsys):
    journal = """[    7.670000] SECRET systemd[1]: Starting NetworkManager.service - Network Manager...
[    9.828657] SECRET systemd[1]: Started driver-display.service - EX30 Driver Display.
[   12.460000] SECRET systemd[1]: Started NetworkManager.service - Network Manager.
[   12.700000] SECRET NetworkManager[629]: manager: (wlan0): new 802.11 Wi-Fi device
[   12.800000] SECRET systemd[1]: Started wpa_supplicant.service - WPA supplicant.
[   13.000000] SECRET NetworkManager[629]: device (wlan0): supplicant interface state: starting -> disconnected
[   13.200000] SECRET NetworkManager[629]: device (wlan0): state change: unavailable -> disconnected
[   17.570395] SECRET NetworkManager[629]: <info> [1798056688.4237] device (wlan0): Activation: starting connection 'ex30-pi-ap' (PROFILE_ID)
[   18.100000] SECRET wpa_supplicant[100]: wlan0: AP-ENABLED
[   18.689622] SECRET NetworkManager[629]: <info> [1798056689.5429] device (wlan0): Activation: successful, device activated.
[   50.100000] SECRET cage[998]: 2026-12-24 16:02:31,002 [aaos_bridge.clock_sync] INFO: clock synced to 1798117351 (drift was 60631.0s)
[   50.101000] SECRET cage[998]: INFO: hello v=1.0.16 schema=1 fields=17
[  393.132046] SECRET NetworkManager[629]: device (wlan0): Activation: starting connection 'Hotspot'
[  401.701973] SECRET NetworkManager[629]: device (wlan0): Activation: successful, device activated.
[  468.461377] SECRET systemd[1]: Started driver-display.service - EX30 Driver Display."""
    commands = []

    def read(*args, **kwargs):
        commands.append(args[0])
        if args[0] == 'journalctl':
            assert '-b' in args and 'short-monotonic' in args and '--no-pager' in args
            return SimpleNamespace(stdout=journal)
        assert args == ('iw', 'dev', 'wlan0', 'info')
        return SimpleNamespace(stdout='\taddr aa:bb:cc:dd:ee:ff\n\tssid SECRET\n\ttype managed\n\tchannel 6 (2437 MHz)')

    tool.update(run=read, select_drop=lambda: pytest.fail('read-only'))
    tool['main'](['boot'])
    result = capsys.readouterr().out
    assert commands == ['journalctl', 'iw']
    assert '+9.829s display service started' in result and '468.' not in result
    assert '+12.700s wlan0 observed' in result
    assert '+13.000s supplicant state' in result
    assert '+18.100s AP enabled' in result and '+18.690s AP activated' in result
    assert 'NetworkManager started to AP start: 5.110s' in result
    assert 'AP start to AP activated: 1.119s' in result
    assert 'AP activated to TCP hello: 31.411s' in result and 'AAOS clock correction' in result
    assert 'mode managed channel 6' in result
    for secret in ('SECRET', 'PROFILE_ID', 'aa:bb:', '1798117351', 'ex30-pi-ap', 'Hotspot', '401.'):
        assert secret not in result


@pytest.mark.parametrize('event', [
    "Activation: starting connection 'someone-else'",
    "Activation: failed for connection 'ex30-pi-ap'",
    'state change: config -> failed',
])
def test_different_activation_never_completes_first_ap(tool, event):
    events = tool['boot_events']([
        "[ 8.1] device (wlan0): Activation: starting connection 'ex30-pi-ap'",
        f"[ 8.2] device (wlan0): {event}",
        "[ 8.3] device (wlan0): Activation: successful",
        "[ 8.4] device (wlan0): Activation: starting connection 'ex30-pi-ap'",
        "[ 8.5] device (wlan0): Activation: successful",
    ])
    assert events['AP start'] == 8.1 and 'AP activated' not in events


def test_missing_boot_data(tool, capsys):
    def missing(*args, **kwargs):
        if args[0] == 'journalctl':
            raise subprocess.CalledProcessError(1, 'SECRET')
        raise FileNotFoundError('SECRET')

    tool.update(run=missing, select_drop=lambda: pytest.fail('read-only'))
    tool['main'](['boot'])
    result = capsys.readouterr()
    assert 'incomplete or missing' in result.out and 'mode unknown channel unknown' in result.out
    assert not result.err and 'SECRET' not in result.out
