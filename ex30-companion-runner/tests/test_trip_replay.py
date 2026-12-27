import json
import zipfile

import pytest

from ui.trip_replay import main


def sample(i):
    return dict(mono_ms=i * 1000, dd01_km=100 + i, dd01_age_ms=500,
                values=dict(bms_soc=90-i), age_ms={"4801": 100},
                aaos=dict(remaining_wh=52000-500*i, nominal_wh=60000, usable_wh=58000,
                          epoch=8, seq=i, mm=950000*i, gaps=0), plugged=False)


def pack(tmp_path, rows, marks=None):
    path = tmp_path / "test.zip"
    with zipfile.ZipFile(path, "w") as z:
        z.writestr("battery_lab.jsonl", "".join(json.dumps(r) + "\n" for r in rows) + '{"mono')
        if marks:
            z.writestr("marks.jsonl", "\n".join(json.dumps(dict(phase=p, mono_ms=t))
                                                 for p, t in marks))
    return path


def test_latest_window_and_restart(tmp_path, monkeypatch, capsys):
    monkeypatch.chdir(tmp_path)
    rows = [sample(i) for i in range(10)]
    rows[3]["dd01_age_ms"] = 61000
    path = pack(tmp_path, rows, [("boot", 0), ("end", 2000), ("boot", 3000), ("end", 8000)])
    main([str(path)])
    output = capsys.readouterr().out
    assert "mono_ms=4000..8000  skipped leading=1" in output
    assert "Midpoint restart after flush (skipped 1)" in output
    assert output.count("DD01=4.000 km  precise=3.800 km") == 2
    assert output.count("AAOS=2.000 kWh  BMS=2.400 kWh") == 2
    assert output.count("DD01 kWh/100 km  AAOS=50.000  BMS=60.000") == 2
    assert output.count("precise request kWh/100 km  AAOS=52.632  BMS=63.158") == 2
    assert list(tmp_path.iterdir()) == [path]


def test_gap_is_partial_and_stale_final_bms_unavailable(tmp_path, capsys):
    rows = [sample(i) for i in range(3)]
    rows[-1]["mono_ms"] = 24000
    rows[-1]["age_ms"]["4801"] = 7000
    rows[-1]["aaos"]["gaps"] = 1
    main([str(pack(tmp_path, rows))])
    output = capsys.readouterr().out
    assert "gaps>=8s=1" in output
    assert "partial=True  uncertain=True" in output
    assert "counter gaps=1  DD01 fill=1.050 km" in output
    assert "AAOS=1.000 kWh  BMS=n/a" in output


def test_old_pack_is_actionable(tmp_path, capsys):
    with pytest.raises(SystemExit) as exc:
        main([str(pack(tmp_path, [{"mono_ms": 1, "values": {"bms_soc": 40.}}]))])
    assert exc.value.code == 2
    assert "Missing DD01" in capsys.readouterr().err


def test_no_nominal_bms_energy_or_invented_counter(tmp_path, capsys):
    rows = [sample(i) for i in range(3)]
    for row in rows:
        del row["aaos"]["nominal_wh"], row["aaos"]["mm"]
    main([str(pack(tmp_path, rows))])
    output = capsys.readouterr().out
    assert "DD01=2.000 km  precise=n/a km" in output
    assert "AAOS=1.000 kWh  BMS=n/a kWh  4801 drop=2.000 pp  nominal=n/a" in output
    assert "Restart minus recorded  odo_km=0.000  precise_km=n/a" in output


def test_midpoint_outage_misses_charge(tmp_path, capsys):
    rows = [sample(i) for i in range(5)]
    rows[2]["plugged"] = True
    rows[2]["aaos"]["charge_state"] = 1
    rows[2]["dd01_km"] = rows[3]["dd01_km"]
    main([str(pack(tmp_path, rows))])
    output = capsys.readouterr().out
    assert "period=2 (unplugged)" in output
    assert "Restart minus recorded  odo_km=3.000" in output
    assert "aaos_net_kwh=1.500  bms_net_kwh=1.800" in output
