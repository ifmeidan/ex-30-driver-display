"""Field-only BMS comparison uses a common interval and the unrounded SoC drop."""

import os

import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PySide6")
from PySide6.QtGui import QGuiApplication

from shared.vehicle_data import SharedVehicleData
from ui.modern.backend import ConnectionStatus, VehicleModel


@pytest.fixture
def dashboard(monkeypatch, tmp_path):
    app = QGuiApplication.instance() or QGuiApplication([])
    data, link = SharedVehicleData(), ConnectionStatus()
    link.set_obd("connected")
    data.update(aaos_stale=False, gear="P", charge_port_connected=False,
                soc=90., soc_aaos=58_086., odometer=14_397, hv_soc=87.6,
                consumption_source="bms", nominal_pack_capacity_wh=66_000,
                distance_source="precise", distance_epoch=123, distance_seq=1,
                distance_mm=0, distance_gaps=0)

    def start(enabled=True):
        if enabled:
            monkeypatch.setenv("EX30_TEST35", "1")
        else:
            monkeypatch.delenv("EX30_TEST35", raising=False)
        model = VehicleModel(data, link, trip_state_path=str(tmp_path / "trip.json"))
        model._timer.stop()
        model._tick()
        return model

    yield data, start
    app.processEvents()


@pytest.mark.parametrize("nominal", [66_000, 51_000])
def test_two_capacities_use_same_precise_distance_and_leave_nominal_intact(dashboard, nominal):
    data, start = dashboard
    data.update(nominal_pack_capacity_wh=nominal)
    model = start()
    period = data.snapshot().display_metrics["period_id"]
    data.update(odometer=14_415, hv_soc=83.364, soc_aaos=55_848.4,
                distance_seq=2, distance_mm=17_286_610)
    model._tick()
    metrics = data.snapshot().display_metrics
    assert model.bmsComparison and model.consumptionUsesBms
    assert metrics["period_id"] == period
    assert metrics["bms_nominal_wh"] == nominal
    assert model.bmsKwh66 == pytest.approx(2.79576)
    assert model.bmsKwh69 == pytest.approx(2.92284)
    assert model.tripKwhUsed == pytest.approx(.04236 * nominal / 1000)
    assert model.tripEfficiency == pytest.approx(model.tripKwhUsed * 100 / 17.28661)
    for capacity, kwh, rate in [(66, 2.79576, model.bmsAvg66), (69, 2.92284, model.bmsAvg69)]:
        assert metrics[f"bms_{capacity}_net_kwh"] == pytest.approx(kwh)
        assert rate == pytest.approx(kwh * 100 / 17.28661)
        assert metrics[f"bms_{capacity}_kwh_per_100km"] == pytest.approx(rate)

    data.update(hv_soc_at=None)
    model._tick()
    assert model.consumptionFallback and not model.bmsComparison
    assert model.bmsAvg66 == model.bmsAvg69 == -1
    assert model.bmsKwh66 == model.bmsKwh69 == -1
    metrics = data.snapshot().display_metrics
    assert metrics["bms_66_kwh_per_100km"] is metrics["bms_69_kwh_per_100km"] is None
    assert metrics["bms_66_net_kwh"] is metrics["bms_69_net_kwh"] is None


def test_short_trip_does_not_show_premature_rates(dashboard):
    data, start = dashboard
    model = start()
    data.update(distance_seq=2, distance_mm=660_321, hv_soc=87.4)
    model._tick()
    assert model.bmsAvg66 == model.bmsAvg69 == -1
    metrics = data.snapshot().display_metrics
    assert metrics["bms_66_kwh_per_100km"] is metrics["bms_69_kwh_per_100km"] is None
    assert metrics["bms_66_net_kwh"] == pytest.approx(.132)
    assert metrics["bms_69_net_kwh"] == pytest.approx(.138)


def test_comparison_does_not_leak_into_normal_dashboard(dashboard):
    data, start = dashboard
    model = start(enabled=False)
    data.update(odometer=14_402, distance_seq=2, distance_mm=5_000_000, hv_soc=86.6)
    model._tick()
    assert model.consumptionUsesBms and not model.bmsComparison
    assert model.tripEfficiency == pytest.approx(13.2)
    assert not any(k.startswith(("bms_66_", "bms_69_")) for k in data.snapshot().display_metrics)


@pytest.mark.parametrize("partial", [True, False])
def test_partial_bms_or_explicit_aaos_never_uses_comparison(dashboard, partial):
    data, start = dashboard
    if partial:
        data.update(hv_soc_at=None)
    else:
        data.update(consumption_source="aaos")
    model = start()
    for seq, km in [(2, 2), (3, 4)]:
        data.update(hv_soc=87.6 - km, odometer=14_397 + km, distance_seq=seq,
                    distance_mm=km * 1_000_000, soc_aaos=58_086. - km * 150.)
        model._tick()
    metrics = data.snapshot().display_metrics
    assert metrics["bms_partial"] is partial
    assert metrics["consumption_active"] == "aaos"
    assert model.tripEfficiency == pytest.approx(15.)
    assert not model.bmsComparison
    assert model.bmsAvg66 == model.bmsAvg69 == -1
