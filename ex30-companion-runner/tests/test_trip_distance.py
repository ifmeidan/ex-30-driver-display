"""Replay the same AAOS cumulative samples across transports and interruptions."""

import pytest

from ui.trip import TripTracker
from ui.trip_distance import TripDistance, WINDOW_KM


def read(trip, odo, seq, mm, *, epoch=2, gaps=0, **kw):
    return trip.update(**(dict(
        odometer=odo, soc=80. - (odo - 500) * .3, pack_capacity_wh=64_000,
        nominal_pack_capacity_wh=66_000, regen_kwh=0., is_charging=False,
        range_m_aaos=123_000., aaos_stale=False, bms_soc=81. - (odo - 500) * .4,
        distance_source="precise", distance_epoch=epoch,
        distance_seq=seq, distance_mm=mm, distance_gaps=gaps,
    ) | kw))


def test_use_one_distance_for_both_sources_and_ignore_transport_duplicates(tmp_path):
    t = TripTracker(str(tmp_path / "state"))
    read(t, 500, 3, 100_000)
    m = read(t, 501, 18, 1_350_000)
    assert m.km == m.bms_km == 1.25
    assert m.aaos_efficiency == pytest.approx(.3 * 64. / 1.25)
    assert m.bms_efficiency == pytest.approx(.4 * 66. / 1.25)
    assert m == read(t, 501, 18, 1_350_000)
    old = read(t, 501, 14, 1_250_000)
    assert old.diagnostics["distance_reason"] == "out_of_order"
    assert old.km == 1.25
    assert read(t, 501, 19, 1_500_000, distance_source="odo").km == 1.
    assert read(t, 501, 19, 1_500_000, consumption_source="bms").km == 1.4


def test_speed_gap_and_new_epoch_fill_only_unmeasured_distance(tmp_path):
    t = TripTracker(str(tmp_path / "trip"))
    read(t, 500, 1, 1234)
    read(t, 501, 2, 1_251_234)
    gap = read(t, 503, 3, 1_301_234, gaps=1)
    assert gap.km == 3. and gap.diagnostics["distance_active"] == "odo"
    assert gap.diagnostics["distance_reason"] == "speed_gap"
    assert gap.diagnostics["distance_fill_km"] == 1.75
    assert gap == read(t, 503, 3, 1_301_234, gaps=1)
    m = read(t, 503, 4, 1_551_234, gaps=1)
    assert m.km == 3.25 and m.diagnostics["distance_gaps"] == 1
    assert m.diagnostics["distance_coverage_pct"] == pytest.approx(1.50 / 3.25 * 100)
    changed = read(t, 506, 1, 900, epoch=3)
    assert changed.km == 6. and changed.diagnostics["distance_reason"] == "epoch_changed"
    assert changed.diagnostics["distance_fill_km"] == 4.5
    assert read(t, 506, 2, 500_900, epoch=3).km == 6.5
    assert read(t, 506, 20, 2_551_234, epoch=2).km == 6.5
    assert read(t, 506, 3, 600_900, epoch=3).km == pytest.approx(6.6)


def test_pi_restart_replays_entire_same_epoch_counter_only_once(tmp_path):
    path = str(tmp_path / "trip")
    t = TripTracker(path)
    read(t, 500, 54, 423_000)
    read(t, 501, 91, 1_623_000)
    t.flush()
    t = TripTracker(path)
    no_counter = read(t, 504, None, None, epoch=None, gaps=None)
    assert no_counter.km == 4 and no_counter.diagnostics["distance_reason"] == "no_counter"
    m = read(t, 504, 120, 4_723_000)
    assert m.km == pytest.approx(4.3)
    assert m.diagnostics["distance_coverage_pct"] == pytest.approx(100.)
    assert m == read(t, 504, 120, 4_723_000)


def test_parked_restart_preserves_calibrated_trip_across_new_epoch(tmp_path):
    path = str(tmp_path / "trip")
    t = TripTracker(path)
    read(t, 500, 1, 0)
    # Two DD01 ticks a calibration window apart, then park at 27.39 km.
    read(t, 512, 2, 11_316_065)
    read(t, 522, 3, 21_354_486)
    before = read(t, 528, 4, 27_405_487, regen_kwh=2.4, consumption_source="bms")
    assert before.km == pytest.approx(27.39009186)
    scale = before.diagnostics["distance_scale"]
    t.flush()

    for _ in range(2):  # First frame after wake, then replay after a Pi restart.
        t = TripTracker(path)
        parked = read(t, 528, 1, 0, epoch=3, consumption_source="bms")
        assert parked.km == parked.bms_km == before.km
        assert parked.diagnostics["distance_active"] == "precise"
        assert parked.diagnostics["distance_gaps"] == 1
        assert parked.diagnostics["distance_fill_km"] == 0
        assert parked.diagnostics["distance_scale"] == scale
        assert parked.diagnostics["period_id"] == before.diagnostics["period_id"]
        assert parked.uses_bms and parked.kwh_used == before.kwh_used
        assert parked.efficiency_kwh_per_100km == before.efficiency_kwh_per_100km
        assert parked.regen_kwh == 2.4
        t.flush()

    moved = read(t, 528, 2, 100_000, epoch=3)
    assert moved.km == pytest.approx(before.km + .1 * scale)
    assert moved == read(t, 528, 2, 100_000, epoch=3)


@pytest.mark.parametrize("km", [.8, 1.2])
def test_new_epoch_anchors_once_on_either_side_of_the_dd01_tick(km):
    d = TripDistance(km=km, cursor=(1, 20, 2_000_000, 0), last_odo=1,
                     window_odo=1, window_km=1.8, reason="tracking")
    # First new sample can arrive after the new counter has already started.
    assert d.update(1, (2, 3, 10_000, 0)) == (True, "epoch_changed")
    assert d.window_odo is None
    assert d.update(1, (1, 21, 2_001_000, 0)) == (True, "old_epoch")
    assert d.update(1, (2, 3, 10_000, 0))[0]
    assert d.km == km and d.fill_km == 0 and d.gaps == 1
    assert d.update(2, (2, 4, 910_000, 0))[0]
    assert d.km == pytest.approx(km + .9)
    assert d.window_odo == 2 and d.window_km == .91


def test_speed_gaps_keep_only_measured_metres_at_unchanged_dd01():
    d = TripDistance()
    d.update(0, (1, 1, 0, 0))
    d.update(1, (1, 2, 800_000, 0))
    assert d.update(1, (1, 3, 800_000, 1)) == (True, "speed_gap")
    assert d.km == .8 and d.window_odo is None
    assert d.update(1, (1, 5, 850_000, 2)) == (True, "speed_gap")
    assert d.update(1, (1, 5, 850_000, 2))[0]
    assert d.km == pytest.approx(.85) and d.gaps == 2 and d.fill_km == 0
    # Reject a broken counter even when a gap was reported in the same sample.
    assert d.update(1, (1, 6, 99_000_000, 3)) == (False, "counter_drift")
    assert d.km == pytest.approx(.85) and d.fill_km == 0


def test_weak_inputs_fall_back_to_odo_or_wait_without_reset(tmp_path):
    t = TripTracker(str(tmp_path / "trip"))
    read(t, 500, 1, 0)
    m = read(t, 501, 2, 1_200_000)
    assert m.km == 1.2
    for options in ({"odometer_available": False}, {"odometer": 499}):
        waiting = read(t, 501, 2, 1_200_000, **options)
        assert waiting.km is waiting.efficiency_kwh_per_100km is None
        assert waiting.diagnostics["distance_active"] == "none"
    assert read(t, 501, 2, 1_200_000) == m
    drift = read(t, 502, 3, 100_000_000)
    assert drift.km == 2 and drift.diagnostics["distance_active"] == "odo"
    assert drift.diagnostics["distance_reason"] == "counter_drift"


def test_dd01_correction_preserves_fraction_between_ticks():
    d = TripDistance()
    assert d.update(0, (1, 1, 0, 0))[0]
    assert d.update(1, (1, 2, 890_000, 0))[0]
    assert d.km == pytest.approx(.89)
    for k in range(1, WINDOW_KM + 1):
        d.update(1 + k, (1, 2 + k, 890_000 + k * 990_000, 0))
    assert 0 < d.correction_km < .01 * WINDOW_KM
    assert d.km == pytest.approx(.89 + .99 * WINDOW_KM + d.correction_km)


def test_legacy_baseline_and_late_counter_do_not_inflate_partial_bms_km(tmp_path):
    path = tmp_path / "trip"
    path.write_text('{"start_odo": 400, "start_soc": 90}')
    t = TripTracker(str(path))
    read(t, 500, None, None, epoch=None, gaps=None)
    read(t, 501, 4, 100_000)
    m = read(t, 501, 5, 250_000, consumption_source="bms")
    assert m.partial and m.bms_km == pytest.approx(1.15)
    assert m.km == pytest.approx(101.15)
    assert m.efficiency_kwh_per_100km == m.aaos_efficiency
    assert m.kwh_used == pytest.approx(6.592)
    assert not m.uses_bms


def test_no_full_energy_baseline_preserves_distance_and_blanks_average(tmp_path):
    path = str(tmp_path / "state")
    t = TripTracker(path)
    read(t, 500, 1, 0, bms_soc=None, soc_available=False)
    # The first readings arrive 660 m after departure, before DD01 advances.
    read(t, 500, 2, 660321)
    t.flush()
    t = TripTracker(path)
    for source in ("bms", "aaos"):
        m = read(t, 502, 3, 2_000_000, consumption_source=source)
        assert m.km == 2 and m.bms_km == pytest.approx(1.339679)
        assert m.diagnostics["aaos_partial"] and m.diagnostics["bms_partial"]
        assert m.efficiency_kwh_per_100km is None and m.kwh_used is None
        assert not m.uses_bms and m.range_to_10_km is None
    read(t, 502, 4, 2_000_000, is_charging=True)
    fresh = read(t, 502, 5, 2_000_000, consumption_source="bms")
    assert not fresh.diagnostics["aaos_partial"] and not fresh.diagnostics["bms_partial"]
    assert fresh.km == 0 and fresh.uses_bms


def test_update_during_charge_preserves_period_then_anchors_two_sources(tmp_path):
    path = str(tmp_path / "state")
    t = TripTracker(path)
    read(t, 500, 50, 660321)
    charging = read(t, 500, 60, 763820, charge_port_connected=True, charge_state=1)
    assert charging.diagnostics["period_id"] == 2
    t.flush()
    t = TripTracker(path)
    read(t, 500, 61, 763820, aaos_stale=True, odometer_available=False)
    read(t, 500, 62, 763820, charge_port_connected=True, charge_state=1,
         soc=89.5, bms_soc=90., bms_at=5)
    read(t, 500, 63, 763820, charge_port_connected=True, charge_state=2,
         soc=90., bms_soc=90., bms_at=5)
    baseline = read(t, 500, 64, 763820, soc=90., bms_soc=91., bms_at=6,
                    consumption_source="bms")
    assert baseline.km == baseline.kwh_used == 0 and baseline.uses_bms
    assert baseline.diagnostics["period_id"] == 2
    for k in range(1, 13):
        m = read(t, 500 + k, 64 + k, 763820 + k * 990_000,
                 soc=90. - .3 * k, bms_soc=91. - .3 * k, bms_at=6 + k,
                 consumption_source="bms")
        if k == 1:
            assert m.efficiency_kwh_per_100km is None
        if k == 6:
            t.flush()
            t = TripTracker(path)
    assert m.diagnostics["period_id"] == 2 and m.diagnostics["distance_scale"] > 1
    assert m.diagnostics["distance_gaps"] == 0 and m.diagnostics["period_restored"]
    assert m.km == m.bms_km and 11.88 < m.km < 12
    assert m.kwh_used == pytest.approx(.036 * 66)
    assert m.efficiency_kwh_per_100km == pytest.approx(.036 * 66 / m.km * 100)
    assert m.aaos_efficiency == pytest.approx(.036 * 64 / m.km * 100)


def test_exact_kilometre_survives_fractional_roundoff(tmp_path):
    t = TripTracker(str(tmp_path / "trip"))
    for i in range(81):
        result = read(t, 500 + i // 80, i + 1, i * 12500)
    assert result.km == pytest.approx(1.)
    assert result.bms_efficiency == pytest.approx(26.4)
    assert result.aaos_efficiency == pytest.approx(19.2)


@pytest.mark.parametrize("raw_wh", [True, False])
def test_late_nominal_capacity_does_not_reprice_aaos_energy(tmp_path, raw_wh):
    path = str(tmp_path / "trip")
    read(TripTracker(path), 500, 1, 0, soc=44_000 / 66_000 * 100, pack_capacity_wh=66_000,
         aaos_energy_wh=44_000 if raw_wh else None, nominal_pack_capacity_wh=None)
    moved = read(TripTracker(path), 501, 2, 1_250_000, soc=43_785 / 80_000 * 100,
                 pack_capacity_wh=80_000, aaos_energy_wh=43_785 if raw_wh else None,
                 nominal_pack_capacity_wh=80_000)
    assert moved.aaos_efficiency == pytest.approx(17.2)
    assert moved.kwh_used == pytest.approx(.215)
    assert moved.diagnostics["bms_nominal_wh"] == 80_000
