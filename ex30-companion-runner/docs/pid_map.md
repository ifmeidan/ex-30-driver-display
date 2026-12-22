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

## ELM327 init sequence (confirmed working)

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

### Independent charge and consumption choices

The AAOS percentage uses the current usable capacity when available. Its
trip baseline stays on the nominal basis to preserve existing trips. Choosing
BMS charge changes the gauge only. If the BMS charge sample expires or OBD
disconnects, the display can fall back to a live AAOS reading.

The Pi maintains both consumption estimates simultaneously. AAOS uses
the change in remaining energy since charging. BMS integrates voltage ×
current with trapezoids, accounts for regeneration and skips intervals
when plugged in. Voltage and current must arrive within 1.25 s of each
other. Intervals across a missing pair or a gap longer than 6 s are
excluded. For both sources, the estimate in kWh/100 km uses net kWh
divided by the measured odometer distance, multiplied by 100. It needs at
least 1 km. A BMS preference falls back to AAOS when power data expires.

Each charge resets both baselines. If tracking starts partway through an
existing trip or the odometer advances during a gap, the BMS calculation
uses only the distance since tracking resumed. The parked panel labels
that shorter interval. The persisted BMS totals survive a Pi restart at
the same odometer. Changing the selected source does not reset tracking.

When terminal diagnostics are enabled, the `display` object in
`logs/battery_lab.jsonl` records requested and effective sources, displayed
charge, `aaos_kwh_per_100km`, `bms_kwh_per_100km`, `bms_km` and `partial`.
