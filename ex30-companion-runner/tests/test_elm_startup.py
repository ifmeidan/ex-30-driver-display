"""Replay ELM startup replies at the serial transport boundary."""

from itertools import repeat

import pytest

from config.settings import PollingIntervals
from obd2.battery_lab import BatteryLab
from obd2.pids import BECM, PIDRegistry
from obd2.poller import Poller
from obd2.protocol import ECHO_PROBES, ELMProtocol
from shared.vehicle_data import SharedVehicleData


class FakeAdapter:
    def __init__(self, **replies):
        self.replies = {cmd: iter(values) for cmd, values in replies.items()}
        self.history = []

    def send(self, cmd):
        if len(self.history) >= 32:
            pytest.fail("Unbounded adapter initialization")
        default = "ELM327 v2.2" if cmd == "ATZ" else "OK"
        reply = next(self.replies[cmd], default) if cmd in self.replies else default
        self.history.append((cmd, reply))
        return reply


@pytest.fixture(autouse=True)
def skip_adapter_delays(monkeypatch):
    monkeypatch.setattr("obd2.protocol.time.sleep", lambda seconds: None)


@pytest.mark.parametrize("reset,echo_replies", [
    pytest.param("ELM327 v2.2", [], id="ready"),
    pytest.param("ATZ\rELM327 v2.2", ["ATE0\rOK"], id="initial-echo"),
    pytest.param("", ["", "", "ATE0\rOK"], id="two-empty-replies"),
    pytest.param("", ["", "ELM327 v2.2", "ATE0\rOK"], id="late-reset-banner"),
    pytest.param("", [""] * (ECHO_PROBES - 2) + ["ATE0\rOK"], id="last-probe-clean"),
])
def test_echo_verified_before_line_setup(reset, echo_replies):
    adapter = FakeAdapter(ATZ=[reset], ATE0=echo_replies)
    protocol = ELMProtocol(adapter)

    assert protocol.initialize() is True
    assert protocol.initialized
    commands = [cmd for cmd, _ in adapter.history]
    assert commands[0] == "ATZ"
    setup = commands.index("ATL0")
    assert 2 <= setup - 1 <= ECHO_PROBES
    assert all(cmd == "ATE0" for cmd in commands[1:setup])
    assert adapter.history[setup - 1] == ("ATE0", "OK")
    assert commands[setup:] == ["ATL0", "ATS0", "ATH0", "ATM0", "ATAT1"]


@pytest.mark.parametrize("reply", ["", "ELM327 v2.2", "ATE0\rOK", "OK\rOK", "ERROR\rOK"])
def test_missing_clean_echo_ack_aborts_before_line_setup(reply):
    adapter = FakeAdapter(ATE0=repeat(reply))
    protocol = ELMProtocol(adapter)

    assert protocol.initialize() is False
    assert not protocol.initialized
    assert adapter.history[1:] == [("ATE0", reply)] * ECHO_PROBES


@pytest.mark.parametrize("cmd", ["ATS0", "ATH0"])
@pytest.mark.parametrize("reply", ["", "ERROR", "?", "{cmd}\rOK"])
def test_setup_requires_clean_ack_even_after_previous_success(cmd, reply):
    adapter = FakeAdapter()
    protocol = ELMProtocol(adapter)
    assert protocol.initialize() is True
    adapter.history.clear()
    bad_reply = reply.format(cmd=cmd)
    adapter.replies[cmd] = repeat(bad_reply)

    assert protocol.initialize() is False
    assert not protocol.initialized
    assert adapter.history[-1] == (cmd, bad_reply)


def test_late_reset_then_first_battery_cycle():
    # The first two ATE0 commands reached a resetting adapter. If the poller
    # starts too early, DD01 will still decode but the strict BMS reads fail.
    class LateAdapter(FakeAdapter):
        def send(self, cmd):
            result = super().send(cmd)
            if cmd.startswith("22") and ("ATE0", "OK") not in self.history:
                return f"{cmd}\r{result}"
            return result

    adapter = LateAdapter(
        ATZ=[""], ATE0=["", "ELM327 v2.2", "ATE0\rOK", "OK"],
        **{"22DD01": ["62DD0100384F"], "224801": ["624801A73A"],
           "224802": ["6248024004"], "224803": ["624803AB32"], "22491B": ["62491B1C84"]},
    )
    protocol = ELMProtocol(adapter)
    assert protocol.initialize() and protocol.switch_ecu(BECM)
    data, lab, registry = SharedVehicleData(), BatteryLab(None), PIDRegistry()
    poller = Poller(protocol, registry, PollingIntervals(), data, battery_lab=lab)
    for name in ("odometer", "hv_voltage", "hv_current", "hv_soc", "hv_batt_temp_avg"):
        poller._query_one(registry.get(name))
    state, sample = data.snapshot(), lab.snapshot()
    assert state.odometer == 14415
    assert state.hv_soc == sample["bms_soc"] == 85.62
    assert state.hv_current == sample["amps"] == 0.4
    assert state.hv_voltage == sample["volts"] == 438.26
    assert state.battery_temp == sample["avg_c"] == 23.0
