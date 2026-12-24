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
    assert gap == read(t, 503, 3, 1_301_234, gaps=1)
    m = read(t, 503, 4, 1_551_234, gaps=1)
    assert m.km == 3.25 and m.diagnostics["distance_gaps"] == 1
    assert m.diagnostics["distance_coverage_pct"] == pytest.approx(1.50 / 3.25 * 100)
    changed = read(t, 506, 1, 900, epoch=3)
    assert changed.km == 6. and changed.diagnostics["distance_reason"] == "epoch_changed"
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
