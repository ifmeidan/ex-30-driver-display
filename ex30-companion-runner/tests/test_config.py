"""Tests for configuration dataclasses."""

import pytest

from config.settings import DEFAULT_PACK_WH, Settings, BluetoothConfig, PollingIntervals
from config.display import DisplayConfig


class TestBluetoothConfig:
    def test_defaults(self):
        cfg = BluetoothConfig()
        assert cfg.port == "/dev/rfcomm0"
        assert cfg.baud_rate == 115200
        assert cfg.timeout == 1.0

    def test_custom_values(self):
        cfg = BluetoothConfig(mac_address="AA:BB:CC:DD:EE:FF", baud_rate=9600)
        assert cfg.mac_address == "AA:BB:CC:DD:EE:FF"
        assert cfg.baud_rate == 9600


class TestPollingIntervals:
    def test_defaults(self):
        p = PollingIntervals()
        assert p.fast == 0.1


class TestDisplayConfig:
    def test_defaults(self):
        d = DisplayConfig()
        assert d.width == 480
        assert d.height == 1920
        assert d.fps == 60
        assert d.fullscreen is True


class TestSettings:
    def test_nested_defaults(self):
        s = Settings()
        assert s.bluetooth.port == "/dev/rfcomm0"
        assert s.polling.fast == 0.1
        assert s.debug is False
        assert s.pack_capacity_wh is DEFAULT_PACK_WH is None

    def test_legacy_settings_keep_nav_after_deprecated_pack_slot(self):
        s = Settings(pack_capacity_wh=51_000)
        old = Settings(s.bluetooth, s.polling, s.standby, s.log_dir, s.debug, s.pack_capacity_wh, True)
        assert old.aaos_nav_enabled and old.pack_capacity_wh == 51_000


@pytest.mark.parametrize("screen", ["live", "test"])
def test_legacy_service_override_accepts_retired_screen(monkeypatch, tmp_path, screen):
    pytest.importorskip("PySide6.QtWidgets")
    monkeypatch.chdir(tmp_path)
    from main import _parse_args

    args = _parse_args(["--battery-lab", "--battery-screen", screen, "--aaos-nav", "--ble-key", "key"])
    assert args.battery_lab and args.aaos_nav and args.ble_key == "key"
