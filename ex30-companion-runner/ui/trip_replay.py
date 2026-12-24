"""Offline field check: python3 -m ui.trip_replay /path/to/pi35-pack.zip.

Replay snapshots in log order. The Pi logs only fresh AAOS fields and decoded
4801 samples. Nothing here needs the dashboard, radios or live trip state.
"""
from __future__ import annotations

import argparse
import json
import stat
import tempfile
import zipfile
from pathlib import Path

from shared.vehicle_data import BMS_MAX_GAP_S
from ui.trip import TripTracker


def _rows(archive, name):
    entries = [entry for entry in archive.infolist() if entry.filename == name]
    if not entries and name == "marks.jsonl":
        return
    if len(entries) != 1 or stat.S_ISLNK(entries[0].external_attr >> 16):
        raise ValueError(f"Expected one regular {name} in the pi35 pack")
    # Two rotated 2 MiB logs, expanded slightly by pi35's JSON formatting.
    if entries[0].file_size > 16 * 1024 * 1024:
        raise ValueError(f"Oversized {name}")
    with archive.open(entries[0]) as stream:
        for line in stream:
            try:
                row = json.loads(line)
            except ValueError:
                continue  # A power cut can truncate the last record.
            if isinstance(row, dict) and type(row.get("mono_ms")) is int:
                yield row


def _window(path):
    if path.is_symlink() or not path.is_file():
        raise ValueError("Expected a regular pi35 pack ZIP file")
    with zipfile.ZipFile(path) as archive:
        boot = end = None
        for mark in _rows(archive, "marks.jsonl"):
            if mark.get("phase") == "boot":
                boot, end = mark["mono_ms"], None
            elif mark.get("phase") in ("end", "fail"):
                end = mark["mono_ms"]
        rows = []
        previous = None
        for row in _rows(archive, "battery_lab.jsonl"):
            t = row["mono_ms"]
            if previous is not None and t < previous:
                rows.clear()  # Pi reboot. Never join two monotonic clocks.
            previous = t
            if (boot is None or t >= boot) and (end is None or t <= end):
                rows.append(row)
    if not rows:
        raise ValueError("No samples in the latest pi35 test window")
    if not any("dd01_km" in row for row in rows):
        raise ValueError("Missing DD01 in this window. Older packs cannot replay trips. Record with build 39.")
    return rows, boot is not None, end is not None


def _number(value, low=0, high=1e9):
    return value if type(value) in (int, float) and low <= value <= high else None


def _inputs(row):
    aaos = row.get("aaos")
    fresh = isinstance(aaos, dict)
    if not fresh:
        aaos = {}
    wh = _number(aaos.get("remaining_wh"))
    nominal = _number(aaos.get("nominal_wh")) or None
    usable = _number(aaos.get("usable_wh")) or None
    pack = nominal or usable
    kw = _number(aaos.get("kw"), -1e6)
    odo = row.get("dd01_km")
    # The same 60 s freshness limit as VehicleModel, without importing Qt.
    valid = (type(odo) is int and 0 <= odo <= 0xFFFFFF
             and _number(row.get("dd01_age_ms"), 0, 60_000) is not None)
    ages, values = row.get("age_ms"), row.get("values")
    age = _number(ages.get("4801"), 0, BMS_MAX_GAP_S * 1000) if isinstance(ages, dict) else None
    soc = (_number(values.get("bms_soc"), 0, 100)
           if age is not None and isinstance(values, dict) else None)
    port = row.get("plugged")
    return dict(
        odometer=odo, odometer_available=valid, aaos_stale=not fresh,
        soc_available=wh is not None and pack is not None,
        soc=min(100., (wh or 0.) / pack * 100) if pack else 0.,
        aaos_energy_wh=wh, pack_capacity_wh=nominal, nominal_pack_capacity_wh=nominal,
        usable_capacity_wh=usable,
        bms_soc=soc, bms_at=(row["mono_ms"] - age) / 1000 if soc is not None else None,
        charge_port_connected=port if type(port) is bool else None,
        charge_power_kw=-kw if kw is not None else None, charge_state=aaos.get("charge_state"),
        driving=abs(_number(aaos.get("speed_mps"), -500, 500) or 0.) > .5,
        distance_epoch=aaos.get("epoch"), distance_seq=aaos.get("seq"),
        distance_mm=aaos.get("mm"), distance_gaps=aaos.get("gaps"),
        regen_kwh=0., range_m_aaos=0.,
    )


def _run(samples, mode, state, restart=None):
    tracker = TripTracker(str(state))
    previous = None
    gaps = 0
    for i, (stamp, inputs) in enumerate(samples):
        if i == restart:
            tracker.flush()
            if not state.is_file():
                raise ValueError("Cannot simulate restart without saved trip state")
            tracker = TripTracker(str(state))
        if previous is not None and stamp - previous >= 8_000:
            gaps += 1
            # Signal stale inputs without inventing a speed or energy reading.
            tracker.update(**_inputs({}))
        previous = stamp
        result = tracker.update(distance_source=mode, **inputs)
    return result, gaps


def _fmt(value):
    return "n/a" if value is None else f"{value:.3f}"


def _report(label, samples, directory, restart=None):
    odo, _ = _run(samples, "odo", directory / "odo.json", restart)
    precise, gaps = _run(samples, "precise", directory / "precise.json", restart)
    d = precise.diagnostics
    missing = sum(not s["odometer_available"] or not s["soc_available"]
                  or s["bms_soc"] is None for _, s in samples)
    partial = bool(missing or gaps or restart or d["bms_partial"] or d["distance_gaps"]
                   or d["distance_active"] != "precise" or d["bms_net_kwh"] is None)
    print(f"{label}  samples={len(samples)}  incomplete={missing}  gaps>=8s={gaps}  "
          f"period={d['period_id']} ({d['period_reason']})  "
          f"partial={partial}  uncertain={d['uncertain'] or bool(gaps) or restart is not None}")
    print(f"  DD01={_fmt(d['odo_km'])} km  precise={_fmt(d['precise_km'])} km  "
          f"delta={_fmt(d['distance_delta_km'])} km  active={d['distance_active']} ({d['distance_reason']})")
    print(f"  counter gaps={d['distance_gaps']}  DD01 fill={_fmt(d['distance_fill_km'])} km  "
          f"coverage={_fmt(d['distance_coverage_pct'])}%  correction={_fmt(d['distance_correction_km'])} km")
    print(f"  AAOS={_fmt(d['aaos_net_kwh'])} kWh  BMS={_fmt(d['bms_net_kwh'])} kWh  "
          f"4801 drop={_fmt(d['bms_delta_pct'])} pp  nominal={_fmt(d['bms_nominal_wh'])} Wh")
    for name, metrics in (("DD01", odo), ("precise request", precise)):
        print(f"  {name} kWh/100 km  AAOS={_fmt(metrics.aaos_efficiency)}  "
              f"BMS={_fmt(metrics.bms_efficiency)}  BMS distance={_fmt(metrics.bms_km)} km")
    return d


def replay(path):
    rows, boot, end = _window(path)
    samples = []
    for row in rows:
        inputs = _inputs(row)
        if not samples and not (inputs["odometer_available"] and
                                (inputs["aaos_energy_wh"] or inputs["bms_soc"] is not None)):
            continue
        samples.append((row["mono_ms"], inputs))
    if len(samples) < 2:
        raise ValueError("Need fresh DD01 plus AAOS Wh or BMS 4801 and at least one later sample")
    print(f"Test window  boot mark={boot}  end/fail mark={end}  "
          f"mono_ms={samples[0][0]}..{samples[-1][0]}  skipped leading={len(rows)-len(samples)}")
    with tempfile.TemporaryDirectory() as tmp:
        recorded = _report("Recorded", samples, Path(tmp) / "recorded")
        mid = len(samples) // 2
        skip = min(len(samples) - mid - 1, max(1, len(samples) // 10))
        restart = _report(f"Midpoint restart after flush (skipped {skip})",
                          samples[:mid] + samples[mid + skip:], Path(tmp) / "restart", mid)
        print("Restart minus recorded  " + "  ".join(
            f"{field}={_fmt(restart[field] - recorded[field])}"
            if None not in (restart[field], recorded[field]) else f"{field}=n/a"
            for field in ("odo_km", "precise_km", "aaos_net_kwh", "bms_net_kwh")
        ))
    print("Sampled window only. Starts with empty state. Final period shown. No interpolation. "
          "Cumulative counters may span missing rows. Speed approximates motion. "
          "Unlogged charging transitions and regen cannot be reconstructed.")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("pack", type=Path)
    args = parser.parse_args(argv)
    try:
        replay(args.pack)
    except (ValueError, OSError, RuntimeError, zipfile.BadZipFile) as exc:
        parser.error(str(exc))


if __name__ == "__main__":
    main()
