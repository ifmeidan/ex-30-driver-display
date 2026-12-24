"""Offline EX30 test responses, no Bluetooth, CAN or bridge access."""

import json
from unittest.mock import MagicMock

import pytest

from config.settings import PollingIntervals
from obd2 import battery_lab as module
from obd2.battery_lab import BatteryLab
from obd2.pids import BECM, PIDRegistry
from obd2.poller import Poller
from obd2.protocol import ELMProtocol
from obd2.supervisor import LinkHealth
from shared.vehicle_data import SharedVehicleData


@pytest.fixture
def clock(monkeypatch):
    class Clock:
        now = 100.0

        def time(self):
            return self.now

        monotonic = time
    fake = Clock()
    monkeypatch.setattr(module, "time", fake)
    monkeypatch.setattr("shared.vehicle_data.time", fake)
    return fake


@pytest.fixture
def parked(clock):
    shared = SharedVehicleData()
    shared.update(gear="P", speed=0, aaos_stale=False, aaos_last_msg_ts=clock.now,
                  ignition_state="ON", soc_aaos=32000, current_pack_capacity_wh=64000,
                  battery_power_mw=4_000_000, charge_power_kw=4)
    return shared


@pytest.fixture
def proto():
    protocol = MagicMock(spec=ELMProtocol)
    protocol.switch_ecu.return_value = True
    answers = {
        "4801": "A73A", "4802": "3F9C", "4803": "9C40", "491B": "1FD1",
        "4907": "301010", "4908": "431007", "4804": "46", "4945": "112026",
        "496D": "00002710",
    }

    def answer(command):
        if command == "ATRV":
            return "12.6V", True
        assert command.startswith("22")
        did = command[2:]
        return "62" + did + answers.get(did, "AA" * 30), True

    protocol.query_raw_logged.side_effect = answer
    return protocol


def test_dashboard_round_is_isolated_and_bounded(clock, parked, proto):
    lab, health = BatteryLab(None), LinkHealth()
    registry = PIDRegistry()
    poller = Poller(proto, registry, PollingIntervals(), parked, health=health, battery_lab=lab)
    for name in ("hv_voltage", "hv_current", "hv_soc", "hv_batt_temp_avg"):
        poller._query_one(registry.get(name))
    assert parked.snapshot().hv_voltage == 400
    assert parked.snapshot().hv_soc == 85.62
    assert lab.snapshot()["bms_soc"] == 85.62
    before = parked.snapshot()
    stamped = (health.last_alive, health.last_decode)
    proto.reset_mock()
    for i in range(6):
        clock.now += 0.51
        if i:
            parked.update(aaos_last_msg_ts=clock.now)
            lab.observe("224802", "6248023F9C")
        lab.after_cycle(proto, parked, lambda: True)
        lab.after_cycle(proto, parked, lambda: True)
        assert proto.query_raw_logged.call_count == i + 1
    reads = [call.args[0] for call in proto.query_raw_logged.call_args_list]
    assert reads == ["224945", "22496D", "ATRV", "224907", "224908", "224804"]
    for read, switch in zip(reads, proto.switch_ecu.call_args_list):
        assert switch.args[0] == (None if read == "ATRV" else BECM)
    after = parked.snapshot()
    before.aaos_last_msg_ts = after.aaos_last_msg_ts
    assert before == after
    assert (health.last_alive, health.last_decode) == stamped
    snap = lab.snapshot()
    assert snap.items() >= dict(max_c=32.3, avg_c=31.45, sensor=17, aux_v=12.6,
                                amps=-10, soh=100, hi_id=48, lo_id=67,
                                cell_hi=4.112, cell_lo=4.103, delta_mv=9, coolant_c=20).items()
    assert len(json.dumps(snap).encode()) < 1400
    poller.stop()
    assert lab.snapshot() == {}


@pytest.mark.parametrize("change", [
    {"gear_selected": "R"}, {"speed_aaos": -0.1}, {"speed_display_aaos": 0.1},
    {"gear": "D"}, {"gear_known": False}, {"speed": 1}, {"aaos_stale": True},
    {"aaos_last_msg_ts": 91}, {"aaos_last_msg_ts": 110}, {"ignition_state": "OFF"},
])
def test_extra_reads_need_live_parked_feed(change, parked, proto):
    lab = BatteryLab(None)
    lab.observe("224802", "6248024000")
    parked.update(**change)
    lab.after_cycle(proto, parked, lambda: True)
    assert lab.snapshot()["amps"] == 0
    proto.switch_ecu.assert_not_called()
    proto.query_raw_logged.assert_not_called()


def test_do_not_query_when_asleep_stopped_or_shifted_during_switch(clock, parked, proto):
    lab = BatteryLab(None)
    lab.after_cycle(proto, parked, lambda: True)
    lab.observe("224802", "6248024000")
    lab.after_cycle(proto, parked, lambda: False)
    proto.switch_ecu.assert_not_called()
    proto.switch_ecu.side_effect = lambda ecu: parked.update(gear="D") or True
    lab.after_cycle(proto, parked, lambda: True)
    proto.query_raw_logged.assert_not_called()


def test_invalidate_on_errors_expiry_and_age_skew(clock):
    lab = BatteryLab(None)
    lab.observe("224802", "62 48 02 40 64")
    lab._store("4803", "6248039C40")
    assert lab.snapshot()["kw"] == 4
    clock.now += 1.5
    lab.observe("224802", "6248024064")
    assert "kw" not in lab.snapshot()
    lab._store("4803", "NO DATA")
    assert "volts" not in lab.snapshot()
    lab._store("4907", "624907301010")
    clock.now += 4
    lab._store("4908", "624908431007")
    assert "delta_mv" not in lab.snapshot()
    lab._store("4907", "624907301010")
    assert "4908" not in lab.snapshot()
    clock.now += 46
    assert lab.snapshot() == {}


@pytest.mark.parametrize("bad", ["7F2231", "6248020", "6248034000", "6248024000ERROR",
                                  "ERROR6248024000", "00C\r0:6248024000", "624802GG00"])
def test_negative_truncated_or_wrong_response_clears_value(bad):
    lab = BatteryLab(None)
    lab.observe("224802", "6248024000")
    lab.observe("224802", bad)
    assert lab.snapshot() == {}


def test_implausible_fields_stay_raw_and_multiframe_requires_byte_count():
    lab = BatteryLab(None)
    for did in ("4801", "4802", "4803", "491B", "4907", "4908", "4945", "496D"):
        lab._store(did, "62" + did + "FFFF")
    lab._store("ATRV", "51.8V")
    assert all(x == "FFFF" for x in lab.snapshot().values())
    lab._store("EE83", "009\r0: 62 EE 83 00 11 22\r1: 33 44 55")
    assert lab.snapshot()["EE83"] == "001122334455"


def test_bounded_jsonl_with_raw_and_aaos_reference(tmp_path, monkeypatch, parked, proto, clock):
    path = tmp_path / "logs" / "test.jsonl"
    lab = BatteryLab(path)
    lab.observe("224801", "624801A73A")
    lab.observe("224803", "6248039C40")
    lab.observe("224802", "6248023F9C")
    parked.update(display_metrics={"soc_source": "bms", "soc_active": "bms"},
                  odometer=123, charge_state=3, speed_ns=123000000, speed_aaos=0.0,
                  distance_epoch=4, distance_seq=12, distance_mm=70, distance_gaps=0)
    lab.after_cycle(proto, parked, lambda: True)
    row = json.loads(path.read_text())
    assert row["dd01_km"] == 123 and row["dd01_age_ms"] >= 0
    assert row["aaos"]["speed_ns"] == 123000000 and row["aaos"]["charge_state"] == 3
    assert row["aaos"]["mm"] == 70 and row["aaos"]["gaps"] == 0
    assert row["aaos"]["soc_pct"] == 50 and row["aaos"]["kw"] == -4
    assert row["values"]["kw"] == -4
    assert row["values"]["4803"] == "9C40"
    assert row["age_ms"]["4802"] == 0
    assert row["display"] == {"soc_source": "bms", "soc_active": "bms"}
    monkeypatch.setattr(module, "_MAX_LOG_BYTES", path.stat().st_size)
    parked.update(aaos_stale=True)
    clock.now += 1
    lab.after_cycle(proto, parked, lambda: True)
    assert json.loads(path.with_name("test.jsonl.1").read_text()) == row
    newer = json.loads(path.read_text())
    # The drive lane keeps reading pack voltage. Park-only probes are removed.
    assert "aaos" not in newer and "4945" not in newer["values"]
    assert newer["values"]["volts"] == 400


@pytest.mark.parametrize("mode", [None, "0", "true"])
def test_checks_require_explicit_test35_opt_in(mode, monkeypatch, tmp_path, parked, proto):
    if mode is None:
        monkeypatch.delenv("EX30_TEST35", raising=False)
    else:
        monkeypatch.setenv("EX30_TEST35", mode)
    path = tmp_path / "battery_lab.jsonl"
    BatteryLab(path).after_cycle(proto, parked, lambda: True)
    assert {"source", "checks"}.isdisjoint(json.loads(path.read_text()))


@pytest.mark.parametrize("change,failed", [
    ({}, None),
    ({"gear_selected": "R"}, "park_gear"),
    ({"gear_known": False}, "park_gear"),
    ({"speed_aaos": 0.01}, "zero_speed"),
    ({"speed_display_aaos": -0.01}, "zero_speed"),
    ({"speed_known": False}, "zero_speed"),
    ({"ignition_state": "ACC"}, "awake"),
    ({"ignition_state": "OFF", "charge_port_connected": True}, None),
    ({"aaos_stale": True}, "aaos_fresh"),
    ({"aaos_last_msg_ts": 92}, "aaos_fresh"),
])
def test_test35_local_checks_match_lab_gates(change, failed, monkeypatch, tmp_path, parked, proto):
    monkeypatch.setenv("EX30_TEST35", "1")
    path = tmp_path / "battery_lab.jsonl"
    lab = BatteryLab(path)
    parked.update(aaos_source="ble", **change)
    lab.observe("224802", "6248024000")  # an actual zero is a valid current
    lab.after_cycle(proto, parked, lambda: True)
    row = json.loads(path.read_text())
    assert row["source"] == ("none" if failed == "aaos_fresh" else "ble")
    names = ("aaos_fresh", "park_gear", "zero_speed", "awake", "current_ok")
    assert row["checks"] == {key: key != failed for key in names}
    assert all(type(v) is bool for v in row["checks"].values())
    assert module.parked_for_lab(parked.snapshot()) == (failed is None)
    assert {"source", "checks"}.isdisjoint(lab.snapshot())


def test_test35_reports_expired_current_and_only_known_transports(monkeypatch, tmp_path,
                                                                parked, proto, clock):
    monkeypatch.setenv("EX30_TEST35", "1")
    path = tmp_path / "battery_lab.jsonl"
    lab = BatteryLab(path)
    parked.update(aaos_source="tcp")
    lab.observe("224802", "6248024000")
    clock.now += 4
    lab.after_cycle(proto, parked, lambda: True)
    row = json.loads(path.read_text())
    assert row["source"] == "tcp" and row["checks"]["current_ok"] is False
    parked.update(aaos_source="private-data")
    clock.now += 1
    lab.after_cycle(proto, parked, lambda: True)
    assert json.loads(path.read_text().splitlines()[-1])["source"] == "none"
    assert "private-data" not in path.read_text()
    proto.query_raw_logged.assert_not_called()
