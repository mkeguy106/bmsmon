# Calibration check-in, 2026-12-05: base 2012 run to ~35 %, rested, charged full

The second planned low run. The owner stopped at an estimate of 30 % instead of 20 % (the chair
was needed the next day), rested the base 67 minutes and charged it overnight on the 24 V charger.
It is the first full charge 8.6 days after the previous one, the longest interval measured, and
the first field check of the drain model, the Ah-based charge ETA and the counter-ceiling fix.

## The charge (UTC)

| | 2012-A | 2012-B |
|---|---|---|
| Previous full charge ended | 2026-11-26 13:34:50 | same |
| Last current before the rest | 02:53:41 | 02:53:43 |
| Rest voltage at plug-in (67 min) | 13.047 V | 13.027 V |
| BMS counter at plug-in | 61.76 Ah (58 %) | 50.89 Ah (48 %) |
| Estimate shown | 29.48 Ah (28 %, `voltage`) | 29.39 Ah (28 %, `counter`) |
| Charge | 04:01:21 → 12:32:34 (8 h 31 min) | same |
| Ah delivered (own current sensor; largest frame gap) | 68.44 (10 s) | 66.34 (12 s) |
| Bulk current | 8.09 A | 7.84 A |
| Counter pinned at 120.00 Ah from | 11:13:27 | never (117.23 at the end) |
| Peak voltage / cell max | 14.377 V / 3.619 V | 13.999 V / 3.522 V |
| Counter after | 120.00 → 105.00 (full-detect) | 117.23 (no full-detect) |
| Estimate after | 105.00 Ah (100 %) | 105.00 Ah (99 %, `counter`) |

Cells 26–30 °C. One BLE flap at 04:45:30 (both packs back within 12 s).

## Findings

1. **Truth at plug-in: about 35 %, against 28 % shown.** Full capacity minus Ah delivered:
   2012-A 105 − 68.44 = 36.56 Ah (34.8 %); 2012-B at most 105 − 66.34 = 38.66 Ah (36.8 %, less
   whatever it ended short of full). The estimate was 7.1 Ah low on A and up to 9.3 Ah low on B.
   The BMS read 25 Ah high on A.
2. **The rest-voltage table was within 2 points.** 13.047 V → 36.8 % against 34.8 % (A);
   13.027 V → 35.3 % against at most 36.8 % (B). **`VOLTAGE_TABLE` unchanged.** The run did not
   reach 12.97 V, so the table's low end still rests on the 2026-11-26 run.
3. **Why A read low: a first voltage correction in the steep band.** Until 2026-12-01 16:19 A's
   estimate was the counter minus the drain (65 % then, truth about 62). A 30-min rest at 13.161 V
   read 54 % on the table, 10.7 points lower; the 10-point rule fired, cut 10.8 Ah and held. In
   13.12–13.20 V 20 mV is about 10 points, and a rest of 30 min reads lower than the same pack
   overnight (13.16–13.18 V in the evening, 13.18–13.20 V the next morning with 0.5 Ah less in it).
   Without that correction A would have read 38 % at plug-in. **Changed:** a first correction in
   13.12–13.20 V now needs 20 points (`STEEP_FIRST_MARGIN_PTS`).
4. **Why B read low: its counter started the interval 10 Ah low.** The BMS re-anchor of
   2026-11-25 left B's counter at 94.76 Ah after the 11-26 charge, and the estimate never reads
   above the BMS. This charge ended with B's counter at 117.23 Ah, so the estimate holds a 12.23 Ah
   correction again and reads 99 %. **Nothing changed**: it only follows a deep run.
5. **Standby drain: 2.93 Ah/day (A) and 2.61 (B)** over 8.6 days (Ah delivered minus the
   counter's fall since the last full charge). The model used the seed 2.5.
6. **Neither pack learned that rate, because the phone's clock was set back mid-charge.** At
   08:59:55 both packs show three frames 0.85 s apart where frames run 1.75 s: two interleaved
   sequences, the mark of a clock stepped back a few seconds. `followCharge` took the negative
   interval as a gap and marked the charge as partly unseen. The same frames in timestamp order
   learn 2.93 and 2.61. The same mark appears seven times between 2026-11-20 and 12-05, about
   every 54 hours, so roughly one overnight charge in six contains one. **Fixed:** an interval of
   up to `CHARGE_GAP_MS` in either direction is the next frame; a backward one adds no Ah.
7. **Charge ETA.** It fell minute for minute but ran long by the estimate's error: 569 against
   503 min real at 04:10 (A), 583 against 503 (B); 90 against 33 and 108 against 33 at 12:00. In
   the last six minutes the current fell and the figure climbed to 148 (A) and 199 (B) with 3 min
   left, then dropped to the 5-minute taper cap. Measured for the fix: over 34 taper-ended charges
   (16 of each 2012 pack since 2026-09, base 2016's one) the charge ended 9.1–17.3 min after the
   first frame at or above 13.70 V. **Changed:** an estimated pack's ETA is at most 18 min from
   13.70 V (`KNEE_MIN_V`, `KNEE_CAP_MIN`).
8. **Counter ceiling, field-checked.** A's counter pinned at 120 Ah at 11:13:27; the estimate rose
   from 87.0 to 97.0 Ah over the last 79 minutes and went to 105 at the full-detect.
9. **2012-B missed its full-detect a fourth time in a row** (peak 13.999 V). It crossed 13.7 V
   139 s after A (0.31 Ah).

## Decisions

- `VOLTAGE_TABLE` unchanged.
- Three app changes (1 233 unit tests), installed 2026-12-05 16:15Z: the steep-band margin, the
  13.70 V ETA cap, the clock-step tolerance.
- B's "full but shown at 90 %" case after a BMS re-anchor is left as it is.
- The third re-anchor measurement did not happen: the rest was 67 min and the BMS re-anchors
  after about 2 h. The rule that the estimate never reads above a re-anchored BMS stands.
