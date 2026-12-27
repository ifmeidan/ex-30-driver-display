# EX30 OBD2 PID Map — Confirmed ECU Addresses & DID Reference

**Vehicle**: Volvo EX30 (Geely SEA platform)
**Protocol**: ISO 15765-4 (CAN), 29-bit headers, 500 kbps (`ATSP7`), plus a small 11-bit gateway lane (`ATSP6`)
**Adapter**: vLinker MC+ (ELM327-compatible) over Bluetooth RFCOMM

Field observations refer to individual EX30s. The BMS charge and energy estimates still need validation over a full drive and charge.

---

## How this map was built (the method)

The EX30 exposes almost nothing through standard OBD2 Mode 01 — the
useful data lives behind proprietary UDS `ReadDataByIdentifier` (`22 xxxx`)
requests on manufacturer ECU addresses. The map was recovered in four
passes:

1. **Bluetooth HCI snoop capture.** With an off-the-shelf OBD2 scanner app
   talking to the same adapter, Android's Bluetooth HCI snoop log was
   enabled on the phone, a full polling session was recorded, and the log
   was extracted via `adb bugreport`. Parsing the RFCOMM payloads out of
   the btsnoop file recovers the exact ELM327 init sequence, the ECU
   headers (`ATSH…`), the response filters (`ATCRA…`), every DID queried,
   and every raw response — a complete, replayable transcript of what a
   working commercial implementation asks the car.

2. **Init + addressing replay.** The captured init sequence (below) was
   replayed from the Pi and each captured DID re-queried to verify the
   responses reproduce outside the original app.

3. **DID sweeps.** With known-good ECU addressing, the surrounding DID
   ranges were swept (`scripts/research/*_scan.py`, `becm_did_sweep.py`)
   to find neighbours the capture never touched. A key shortcut: the
   response filter is **derivable from the TX header** (verified against
   all five known ECUs):
   `CRA = 0x1EC02E80 + ((hdr16 − 0x1601) << 13)` where `hdr16` is the low
   16 bits of the `D0xxxx` header (e.g. `D01635` → `0x1635` → `1EC6AE80`).
   That lets you probe unknown ECU addresses without guessing response IDs.

4. **Live calibration drives.** Every candidate was cross-checked against
   the car's own dashboard (or physically known values, e.g. tyre
   pressures) during parked and driving sessions
   (`scripts/research/candidate_calibration.py`, `*_watch.py`). Only
   signals that tracked reality earned a ✅ here.

---

## ELM327 startup

The Pi resets the adapter with `ATZ` and sends `ATE0` at least twice.
After a slow reset, an empty response, the reset banner or an echoed
`ATE0` can arrive in place of the expected acknowledgement. Startup waits
for a separate plain `OK` within five attempts. It then requires a plain
`OK` for each of `ATL0`, `ATS0`, `ATH0`, `ATM0` and `ATAT1`. If this
fails the supervisor reconnects before polling. DD01 alone can decode
with an echoed command even when strict battery decoders reject it.

The following reference capture used headers on. The Pi reads with
headers off (`ATH0`).

```
ATZ
ATE0
ATH1
ATSP7
ATS0
ATM0
ATAT1
ATSHD01635        ← BECM header (default ECU)
ATCP1D
ATCRA1EC6AE80     ← BECM response filter
ATFCSH1DD01635    ← Flow-control send header
ATFCSD300000      ← Flow-control data: 30 00 00
ATFCSM1           ← Flow-control mode: custom
```

Connection test: `224801` (BMS charge) then `22491B` (avg pack temp) —
if both answer, the ECU link is live.

---

## ECU address map (confirmed)

| ECU | TX header (`ATSH`) | Full TX ID | RX filter (`ATCRA`) | Notes |
|-----|-------------------|-----------|--------------------|-------|
| **BECM** | `D01635` | `0x1DD01635` | `1EC6AE80` | Battery Energy Control Module |
| **VCFRONT** | `D01601` | `0x1DD01601` | `1EC02E80` | Gateway / front ECU |
| **ECU-E** | `D01701` | `0x1DD01701` | `1EE02E80` | Motor/power ECU — brake pressure, speed |
| **ECU-F** | `D01637` | `0x1DD01637` | `1EC6EE80` | E30x DIDs respond here (not on `D01631`) |
| **ECU-D** | `D01650` | `0x1DD01650` | `1ECA0E80` | Identity unknown — active `EE0x` DIDs |

Per-ECU flow control follows the same pattern as BECM:
`ATFCSH1D<hdr>` + `ATFCSD300000` + `ATFCSM1`.

---

## Observed DIDs

### BECM — `ATSHD01635` / `ATCRA1EC6AE80`

| DID | Signal | Decode | Confirmation |
|-----|--------|--------|--------------|
| `4801` | BMS charge estimate | u16 ÷ 500 = % | `47 8A` → 36.628% when the dashboard read 36% |
| `4803` | HV pack voltage | u16 ÷ 100 = V | `98 24` → 389.48 V at the same charge level |
| `4802` | **HV pack current** | (u16 − 16384) × 0.1 = A | Matches DC-DC draw at rest; peak +213 A full throttle, −61 A regen |
| `491B` | HV pack avg temperature | u16 ÷ 100 − 50 = °C | Cross-checked in two seasons (15.95 °C cold, 31.45 °C warm) |
| `4945` | HV pack max temperature | byte0 = hottest sensor index; u16@1 ÷ 100 − 50 = °C | Consistent with `491B`, sensor index plausible |
| `496D` | HV battery SoH | u32 × 0.01 = % | 100% observed, accuracy unverified |
| `DD01` | Odometer | 3-byte BE = km | Matches dash exactly |

**HV power** is computed as `(raw_4802 − 16384) × 0.1 × (raw_4803 / 100)` W.
For example, 3.5 A × 389.48 V gives 1.36 kW. Positive values indicate
discharge. The former voltage formula used `4801`, which fell to an
implausible 183.14 V at the charge level above. The instantaneous power
gauge uses AAOS when available and the corrected OBD fallback otherwise.

### ECU-E — `ATSHD01701` / `ATCRA1EE02E80`

| DID | Signal | Decode | Confirmation |
|-----|--------|--------|--------------|
| `FD00`–`FD03` | Brake pressure, 4 channels | u16 ÷ 100 = bar (0–62 bar full scale) | Tracks pedal effort; channels near-identical at steady state; display gauge averages the four |
| `F40D` | Vehicle speed (OBD-standard PID as UDS DID) | u8 = km/h | Matches dash within 1 km/h on drive test |
| `2B06`–`2B09` | Wheel speeds FL/FR/RL/RR | u8 ≈ km/h | Track dash speed on drive test |

The four brake-pressure DIDs answer a **single multi-DID request**
(`22 FD00 FD01 FD02 FD03`), giving one round trip and same-instant
samples; the poller falls back to sequential reads if the ECU rejects
the multi-DID form. That cut brake-gauge latency from ~600–800 ms to
~100–150 ms.

### VCFRONT — `ATSHD01601` / `ATCRA1EC02E80`

| DID | Signal | Decode | Confirmation |
|-----|--------|--------|--------------|
| `D901` | SoC as displayed on dash | u8 = % | Matches dash. Note: answers on VCFRONT — on BECM the same DID NRCs (`7F 22 31`) |

### 11-bit gateway — `ATSP6` / `ATSH7E3`

| DID | Signal | Decode | Confirmation |
|-----|--------|--------|--------------|
| `DD01` | Odometer (also on BECM) | 3-byte BE = km | Matches dash |

**Gotcha:** the transmit header set by `ATSH` **persists across `ATSP`
protocol switches** — when dropping from 29-bit to 11-bit you must
re-issue `ATSH7E3`, or the gateway queries go out with a stale header.

### Adapter-local

| Query | Signal | Decode |
|-------|--------|--------|
| `ATRV` | 12 V battery voltage | float V (15.2 V is normal DC-DC output while awake) |

---

## What production actually polls

The main lanes run on one serial connection. AAOS supplies speed, gear,
range, ambient temperature and the charging state over the selected link.

| ECU | DID | Signal | Rate | Decode |
|-----|-----|--------|------|--------|
| ECU-E `D01701` | `FD00 FD01 FD02 FD03` (one multi-DID request) | Brake pressure ×4 → gauge average | FAST | u16 ÷ 100 = bar |
| BECM `D01635` | `4803` | HV voltage | MEDIUM | u16 ÷ 100 = V |
| BECM `D01635` | `4802` | HV current | MEDIUM | (raw − 16384) × 0.1 A |
| BECM `D01635` | `4801` | BMS charge estimate | MEDIUM | u16 ÷ 500 = % |
| BECM `D01635` | `491B` | HV battery avg temperature | SLOW | u16 ÷ 100 − 50 = °C |
| BECM `D01635` | `DD01` | Odometer | SLOW | 3-byte BE km |

Only in confirmed Park at zero speed with a fresh AAOS feed and recent
current sample, the same poller rotates `4945`, `496D`, `ATRV`, `4907`,
`4908` and `4804` for the battery dashboard. It requests at most one extra
value per cycle and waits at least 0.5 seconds between extras.

### Charge and consumption

The main charge gauge uses remaining Wh divided by the current usable Wh from AAOS. If usable capacity is unavailable it uses the nominal Wh reported by the vehicle. Missing energy or both capacities leaves the gauge blank. Legacy gauge preferences have no effect. DID `4801` still supplies the charging curve.

The Pi tracks AAOS and BMS consumption in parallel. Changing consumption source or distance mode preserves the charge period.

| Average consumption source | Net energy since charging |
|---|---|
| AAOS | Starting Wh minus current Wh, divided by 1,000 for kWh. |
| BMS | Drop in `4801` in percentage points × the first valid `INFO_EV_BATTERY_CAPACITY` in Wh for that period ÷ 100,000 for kWh. |

For BMS, the OBD adapter must be connected and the reading at most six seconds old. The period retains its measured nominal capacity across restarts. If the car has yet to report a valid nominal capacity, the display can use a complete AAOS estimate while waiting.

Average consumption is `100 × net kWh / distance since last charge` after at least 1 km. The selected distance covers the same charge period for both sources. An incomplete BMS baseline keeps its own shorter distance and estimate only in diagnostics. The display uses AAOS energy for that period and labels the fallback AAOS. If the AAOS baseline is also incomplete or the sample is unavailable, net energy and average stay blank. The trip distance remains visible with valid DD01.

When AAOS reports unplug before the next DID 4801 sample, a stationary car has up to six seconds to establish the BMS baseline. If the car moves first or this window expires, the Pi marks the BMS interval as partial.

A 0.3 percentage point drop on a 66,000 Wh pack gives 0.198 kWh, or 19.8 kWh/100 km over 1 km. A net gain leaves the signed BMS result in diagnostics and displays zero energy used. AAOS needs positive consumption for an average. The projection to 10% requires positive consumption and AAOS energy above the reserve. The car supplies the range to empty.

**Migration from build 38.** That build used integrated voltage and current for the BMS average. Build 39 retains the AAOS baseline, discards the old BMS integrals and starts a partial BMS interval on an existing trip. The Pi persists both baselines and distance tracking in `state/trip.json`. Session draw and regeneration remain separate power counters. Grid input is excluded from regeneration.

### Charge periods

- The charging screen follows the plug. A waiting plug alone preserves the trip. A reported charging state starts a new period. If the port reading is missing, charging or full can establish plug presence.
- With unknown or unavailable charge state, a connected plug needs observed positive charging power and a rise since plug-in of at least 0.5% of pack energy or 0.05 BMS percentage points.
- Pauses and top-ups at the same plug stay in one period. Full or unplug ends active charging. The tracker accepts delayed higher readings while stationary and waits for a new BMS sample after charging. Missing telemetry alone cannot signal unplug. Departure during a gap can leave the new baseline uncertain and partial.
- After a data gap or restart, a rise of at least five percentage points in either source over at most 3 km can indicate a missed charge. The tracker marks that reset `inferred_charge` and `uncertain`. Continuous downhill regeneration preserves the period.

### Distance and calibration

**Odometer** is the default. Both modes need a valid, nondecreasing DD01 reading at most 60 seconds old. Without it, distance and averages wait. **Precise distance** uses the [AAOS cumulative counter](../../ex30-companion-aaos/pi_bridge/protocol.md#trip-and-speed-extensions) for both averages. The speedometer continues to use dash-calibrated speed.

One counter history covers both transports. Duplicate and delayed samples add no distance. Missing packets can be covered by a later sample from the same uninterrupted counter. A missing counter falls back to DD01.

When the AAOS counter restarts or reports a speed gap, the Pi opens a new calibration window. If DD01 is unchanged and the readings are within the 1.5 km drift limit, the Pi keeps the measured distance and learned scale. A new epoch starts with a fresh reference. Within the same epoch, the Pi still counts measured increments on either side of a speed gap. For example, a parked restart with 27.39 km measured and 28 km on DD01 keeps 27.39 km for both consumption estimates.

At a late start or when DD01 advances across an interruption, the Pi fills only the positive shortfall against DD01. Excessive drift also triggers odometer fallback. An unchanged DD01 never adds fill. A consistent interval can resume precise tracking. Existing saved totals are preserved, including any earlier fill.

The first odometer change anchors calibration. At subsequent changes at least 10 km apart, the Pi compares DD01 distance with raw integrated speed distance. If they differ by at most 1.5 km and measured distance is positive, the scale moves 25% toward their ratio (DD01 divided by measured distance). The scale applies to increments and leaves past totals and the vehicle odometer untouched. These settings still need road validation.

### Trip diagnostics

With `--battery-lab`, inspect `logs/battery_lab.jsonl` and its rotated `.1` file. The optional fields below depend on available samples.

- `dd01_km` and `dd01_age_ms` describe the absolute odometer. `aaos` includes energy, capacity, charge state, raw speed, TCP-only `speed_ns` and counter values `epoch`, `seq`, `mm`, `gaps`.
- In `display`, compare `soc_source`, `consumption_source` and `distance_source` with their `*_active` values. Check `aaos_kwh_per_100km`, `bms_kwh_per_100km`, `bms_nominal_wh`, `bms_delta_pct`, `bms_net_kwh` and `bms_km`. Exclude intervals marked `bms_partial` or `aaos_partial` from a full-period comparison.
- During charging `charge_curve_points` counts sampled pairs and `charge_curve_bms_pct` records the last plotted BMS percentage. For a parked handoff compare `panel_gear` with `trip_panel_hold`. The hold preserves only the previous summary during a short gap between corroborated Park samples.
- For resets, check `period_id`, `period_reason`, `period_restored`, `charge_phase`, `charge_evidence` and `uncertain`. For calibration, compare `odo_km` and `precise_km` with `distance_reason`, `distance_gaps`, `distance_fill_km`, `distance_coverage_pct`, `distance_scale` and `distance_correction_km`.
