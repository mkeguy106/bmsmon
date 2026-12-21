# Calibration check-in, 2026-12-15: base 2012 run to ~29 %, rested, charged full

The third planned low run. The owner drove base 2012 to an estimate of 31 %, rested it 63 minutes
and charged it overnight on the 24 V charger, without interruption. The interval since the last
full charge was 9.6 days, the longest measured. It is the first field check of the three fixes
installed on 2026-12-05: the steep-band margin, the 13.70 V ETA cap and the clock-step tolerance.

## The charge (UTC)

| | 2012-A | 2012-B |
|---|---|---|
| Previous full charge ended | 2026-12-05 12:32 | same |
| Last current before the rest | 02:05:21 | same |
| Rest voltage at plug-in (63 min) | 12.965 V | 12.955 V |
| BMS counter at plug-in | 56.78 Ah (54 %) | 68.33 Ah (65 %) |
| Estimate shown | 32.76 Ah (31 %, `counter`) | 32.08 Ah (31 %, `counter`) |
| Charge | 03:08:42 → 12:31:49 (9 h 23 min) | same |
| Ah delivered (own current sensor; largest frame gap) | 75.40 (18 s) | 73.18 (17 s) |
| True remaining at plug-in (105 − delivered) | 29.60 Ah (28.2 %) | 31.82 Ah (30.3 %) |
| Bulk current | 8.09 A | 7.85 A |
| Counter pinned at 120.00 Ah from | 10:58:00 | 09:43:59 |
| Peak voltage / cell max | 14.354 V / 3.613 V | 14.006 V / 3.524 V |
| Counter after | 120.00 → 105.00 (full-detect) | 120.00 → 105.00 (full-detect) |

Pack temperature 23–27 °C. Three BLE flaps of about 10 s or less.

## Findings

1. **The estimate was 3.2 Ah high on A and 0.3 Ah high on B.** The BMS was 27.2 and 36.5 Ah high.
2. **Standby drain: 2.83 Ah/day (A) and 2.53 (B)** over 9.6 days (Ah delivered minus the counter's
   fall since the last full charge). The model still used the seed 2.5. On A, 0.33 Ah/day over
   9.6 days is the whole 3.2 Ah error.
3. **Both packs learned that rate, the first time any pack has.** The rate is not uploaded, but
   `(remaining_ah − est_remaining_ah) / days since the charge end` gives it. From 12-15 to 12-21 it
   held at 2.83 (A) and 2.53 (B), matching finding 2. A first learn replaces the seed
   outright; later ones are averaged in (`DRAIN_EMA_ALPHA` 0.5). No clock step fell inside the
   charge, so the 2026-12-05 clock-step fix was not exercised.
4. **The rest-voltage table was within 2.5 points at the low end.** 12.965 V → 29.4 % against
   28.2 % (A); 12.955 V → 28.1 % against 30.3 % (B). With 2026-11-26 (12.889 V: table 21 %, true
   24.6 %) that makes three pack measurements below 12.97 V on two charges, all within 4 points.
5. **The steep-band margin did its job.** On 2026-12-09, after a 62-minute rest at 13.165 V, the
   table read 55 % on B against an estimate of 67 % and a truth of 67. The old 10-point margin
   would have cut the estimate by about 11 points. With 20 it held, and both packs stayed on
   `counter` all interval.
6. **The steep band is as loose as documented, or looser.** Ten rests of an hour or more per pack
   from 12-09 to 12-14, against the counter less the measured drain (spread evenly in time): in
   13.12–13.20 V the table was between 12 points low (B, 12-09, 62 min) and 12 points high (A,
   12-13, 14 h at 13.163 V, true 42.5 %). Short rests read low, overnight rests high.
7. **Charge ETA.** B, whose estimate was right, stayed within 10 min of the real time left from
   plug-in to the last minutes. A ran short by its estimate's error: 535 against 563 min at
   plug-in, 73 against 92 at 11:00. The formula itself is right. The 13.70 V cap held: as the
   current fell B's figure never passed 18 min, against 148–199 min on 2026-12-05. The charge ended 14.5 min (A) and
   12.0 min (B) after 13.70 V, inside the 9.1–17.3 min the cap was built on.
8. **A's ETA disappeared 20 min before the charge ended.** Its estimate, 3.2 Ah high, reached
   105 Ah at 12:11:48, and `estimateChargeMinutes` returns null when no Ah are left to go, even
   while the pack is still charging. Any estimate that starts high does this.
9. **2012-B hit its full-detect, after four misses in a row**, at a peak of 14.006 V (missed at
   13.999 V on 12-05). The imbalance has not improved: B crossed 13.70 V 148 s after A (0.32 Ah),
   flat since November. A hit on so small a margin does not mean the next one will be.
10. **Counter ceiling.** Both counters pinned at 120 Ah, B's for the last 2 h 48 min, and both
    estimates kept rising to the end (B 104.2 Ah in the last minutes, A 105).

## Decisions

- `VOLTAGE_TABLE` unchanged. The low end is confirmed down to 12.95 V; at 12.89 V it rests on one
  pack and reads low, the safe direction.
- `STEEP_FIRST_MARGIN_PTS` 20, `KNEE_CAP_MIN` 18 and `TAPER_EXTRA_MIN` 2.5 unchanged.
- `SEED_DRAIN_AH_PER_DAY` unchanged at 2.5. Four measured intervals now read 2.53–2.93, so the
  seed runs slightly slow, but both daily-driver packs have learned their own rate.
- The vanishing ETA (finding 8): built on 2026-12-21 as "finishing" until the charger stops; the
  field check is in `docs/checkins/NEXT.md`.
- No re-anchor measurement: the rest was 63 min and the BMS re-anchors after about 2 h.
