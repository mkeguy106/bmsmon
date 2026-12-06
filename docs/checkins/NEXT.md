# Open check-in items

The single dated list of open measurement, verification and decision items for bmsmon. Each item
says what "done" means and where its method lives. When an item closes, delete it here and record
the result where durable knowledge belongs: CLAUDE.md for constants and invariants, or a dated
`docs/calibration-checkin-YYYY-MM-DD.md` write-up for a check-in pass. Last reviewed: 2026-10-02.

**Phone rules for every on-device item** (CLAUDE.md, "The Pixel is a dedicated telemetry device"):
ADB reaches the Pixel only on home Wi-Fi; airplane mode stays **ON** with Wi-Fi and Bluetooth
re-enabled on top; never toggle radios right before an outing; never uninstall `dev.joely.bmsmon`;
after any install, `am start` the activity — the screen is the product.

## Wi-Fi keeper field checks — due 2026-12-09

The keeper (CLAUDE.md, "Wi-Fi keeper") is bench-verified only. On the next outings, read
`adb logcat -d -s WifiKeeper` afterwards (raise the buffer first: `adb logcat -b main -G 16M`).

| # | Check | Done when |
|---|---|---|
| 1 | Leaving home | Log shows `on hotspot after N s` within the hotspot's bounce window (N well under 90). |
| 2 | Garage edge | Condo → hotspot by the weak rule (`join HOTSPOT … rssi -7x/-8x`), and a door unlock works there. |
| 3 | Coming home | Hotspot → condo after 30 s of good condo signal. |
| 4 | Bluetooth | Pack links and door-scan's beacon packet rate (`auto-*.csv`) no worse than before. |
| 5 | RSSI with the screen off | Unplugged with the screen asleep, the keeper's logged `rssi` still changes as the chair moves (AOSP has polled RSSI only while the screen is on; if it freezes, the garage-edge weak rule is blind then). |
| 6 | Retire the Termux watcher | After 1–5: delete `~/.termux/boot/wifi-switch.off`, `~/.wifi-switch-loop.sh` and `~/.wifi-creds` on the phone, drop it from pixel-agent (`termux/`, `bash_profile`, CLAUDE.md). |

## Calibration check-in #3 — re-dated 2026-10-16 (slipped from ~2026-09)

| # | Item | Done when | Method / basis |
|---|---|---|---|
| 1 | **AR power-cost keep/revert.** Revert condition stands: if periodic Activity Recognition costs more than the GPS pause saves, the motion gate is a net loss and reverts. | Decision recorded (keep or revert) with ≥3 comparable unplugged, screen-normalized stretches against the 2026-08-03 baseline, plus GNSS duty from batterystats. | `docs/ar-power-cost-protocol.md` (day-0 baseline 2026-08-09; 2026-08-10 is the first comparable day) |
| 2 | **Motion-column wire cost.** The four motion columns ride every pack's row (8× per reading). | Real gzipped batch-size delta measured; if material, adopt the documented fallback (populate them only on the staged base's rows). | CLAUDE.md, the motion-state paragraph under "Cloud Server & Deployment" |
| 3 | **Re-quantify the GNSS-off duty and saving under the silence-as-stillness gate.** The recorded ≈15 mA assumed the discharge-only era's 68.4 % duty; the new gate holds GNSS off through whole parked nights. | New duty % and mA figure recorded in CLAUDE.md's battery-saver section. | batterystats gnss time is the primary measure (`docs/ar-power-cost-protocol.md`, decision input 1), cross-checked against prod `motion_still` rows. `docs/calibration-checkin-2026-08-04.md` §6 shows only how the old 68.4 % was derived (share of minutes with no discharge for `PARKED_HOLD_MS`). |
| 4 | **whPerMile re-verify** on the corrected current-sign basis as outing days accumulate. | Learned bands recomputed from the cloud dataset and compared with `device_range_config`; seeds left alone unless they disagree materially. | `docs/calibration-checkin-2026-08-04.md` §2 |
| 5 | **Charge finish-hour histogram** (standing trigger for the depth-aware charge tail). | Histogram re-run; reopen the depth-aware tail only if sessions start finishing 08:00–23:59 from a low start SOC. | `docs/calibration-checkin-2026-08-04.md` §4 |

Write the pass up as `docs/calibration-checkin-YYYY-MM-DD.md`, like 2026-08-04.

## Calibration check-in #4 — due 2026-11-16

Re-run the standing items (4 and 5 above) plus whatever #3 leaves open, and re-verify the gauge
constants the way the 2026-08-04 pass did (`POWER_RING_FULL_W`, `REGEN_EPS`/`REGEN_WINDOW_MS`,
`SEED_TAIL_MIN`, GPS gates).

**Pack-to-pack balance (series pairs).** Added 2026-11-12 after 2012-B missed its BMS full-detect
on the 2026-11-11 charge (peaked 13.977 V; counter pinned at the 120 Ah ceiling, SOC stuck at 99 %).
The 24 V charger holds the pair at ~28.37 V and terminates on taper (~2 A), so the fuller pack takes
the larger share of the voltage; no BMS protection trips. Nothing in a series pair equalizes the
two packs: each BMS balances only its own cells.

- **Metric (per charge, per base):** lag between the two packs first crossing 13.7 V while
  `Charging`, × the CC current (~7.8 A) = Ah imbalance. Also record each pack's peak `voltage_v`
  and `cell_max_v`.
- **2012 baseline:** 98 s / 0.21 Ah (10-02), 117 s (10-15), 125 s (11-04), **152 s / 0.33 Ah
  (11-11)**. 2012-B's peak fell 14.07 → 13.98 V. 2012-A's peak rose 14.29 → 14.40 V, cell max
  3.599 → 3.622 V. 2012-B's full-detect sits between 13.977 V (missed) and 14.028 V (hit 11-04).
- **Done when:** the lag is re-measured for every base with charges since, and the trend is
  recorded. Act when 2012-B misses full-detect on two consecutive charges, or when 2012-A's
  `cell_max_v` reaches 3.64 V. The owner can't reach the packs, so any fix is a service-visit job:
  either a one-off 12 V LiFePO4 top-up of the low pack, or (preferred, since it never needs another
  visit) a fused pack-to-pack balancer. The balancer's current must stay inside the BMS's 1.04 A
  deadband, so it can't read as discharge. Status 2026-11-12: a technician install guide for a
  Victron Battery Balancer on 2012's existing bolted harness exists (owner's Claude Docs); the
  owner hasn't decided whether to buy it.
- **2026-11-16 charge: the act trigger is MET.** 2012-B missed full-detect a second time in a
  row (peak 13.969 V; counter pinned at 120 Ah, SOC 99 % at Idle; 2012-A cleared to 105 Ah /
  100 %). Lag 154 s (flat vs 152 s). 2012-A cell max 3.625 V. Between misses B's counter runs
  ~15 Ah high: on 11-16 before the charge, A read 80 % / 84.4 Ah and B 94 % / 98.9 Ah. Through
  11-10 the two packs had read within 1 %. The base range figure is bounded by the weaker pack,
  so it follows A and is unaffected. B's own SOC reads high.
- **2026-11-26 charge: a third miss in a row.** 2012-B peaked at 13.996 V (cell max 3.524 V) and
  its counter stopped at 94.76 Ah; 2012-A peaked at 14.380 V (cell max 3.621 V) and clamped to 105.
  Lag 154 s / 0.34 Ah, flat against 11-16. B's counter ended below 105 instead of at the 120 Ah
  ceiling only because the BMS had re-anchored it the day before
  (`docs/calibration-checkin-2026-11-26.md`).
- **2026-12-05 charge: a fourth miss in a row.** 2012-B peaked at 13.999 V (cell max 3.522 V), its
  counter left at 117.23 Ah; 2012-A peaked at 14.377 V (cell max 3.619 V) and clamped to 105.
  Lag 139 s / 0.31 Ah. Flat since 11-16.
- **Query:** `min(ts) filter (where voltage_v >= 13.7)` per address per charge night, over
  `state = 'Charging'` rows (worked example in the 2026-11-12 session).

**Spare packs self-drain where the BMS counter can't see it.** Found 2026-11-18. 2016-A/B and
2023-A/B have read 99 % since July with no charge or use, while their rest voltage fell from
~13.32 V to 13.11–13.14 V. 2016-A's counter moved 100.44 → 100.40 Ah over the whole period. On
the daily drivers' rest-voltage curve that is roughly 55–65 %. 2024-A already rested at 13.13 V in
July while reading 99 %. The drain is sub-deadband (estimated 10–17 mA, ~0.3 Ah/day). The phone's
persistent BLE links to the spares might add to it, but that hasn't been tested. The spares are
evidently not on live chargers, though `share.py` and the stage logic assume they are.
- **Voltage → SOC (measured 2026-11-18, 2012 packs, held-out days):** rest MAE 3.6 pts (p90 7.5),
  driving with current+temp MAE 4.1 (p90 8.2), against 8.4/10.5 for guessing the median. It holds
  only from 40 to 100 %: just 2 days ever went below 40 %, so the low knee is uncalibrated.
- **App-side decision: DONE 2026-11-18** — built as the estimated-SOC feature
  (`docs/superpowers/specs/2026-11-18-soc-estimate-design.md`; "Estimated SOC" in `CLAUDE.md`): the
  phone shows rest-voltage-corrected SOC (`~58 %`-style) with the BMS reading muted beside it, so the
  spares no longer promise 99 %.
- **Still open — the spares need charging** (or their chargers checking). The estimate makes the
  shortfall visible; it does not fix the packs, and the drain continues until they are charged.
- **Base 2016 charged 2026-11-26** (`docs/calibration-checkin-2026-11-26-base-2016.md`): 66–69 Ah
  delivered, so it had been at a real 31–37 % where the table said 37 %. Bases 2023 (45–48 % on
  the table, possibly a few points less) remains. Base 2024 has no packs any more: the owner gave
  2024-A/B away (told 2026-12-05; they last reported 2026-11-08). The base stays in the roster as
  a base with no batteries (CLAUDE.md, "A base can have no batteries").
- **2016-B ended that charge in `Disabled`** (cell maximum 3.651 V; counter and capacity reset to
  105.00). Discharge still flowed. It stayed `Disabled` for 8.7 days at SOC 100 / 105.00 Ah and
  cleared on 2026-12-05 17:23:51Z, the first frame after the owner moved the chair (SOC 99,
  104.98 Ah, then −1.2…−1.4 A as `Discharging`/`Idle`, the same current as 2016-A). So it does not
  block discharge, and a small discharge ends it. Still open: whether the next charge of base 2016
  ends the same way.
- **2016-A missed its full-detect** (peak 13.916 V; counter left at 120). Its taper cleared
  `TAPER_MIN_V` by 16 mV, so the estimator anchored it this time. Same imbalance as base 2012, with
  the letters reversed.
- **Done when:** the spares are recharged or their chargers checked (the cross-check decision is made).

**Rest-voltage → SOC table: measure below 12.97 V.** Added 2026-11-18, re-scoped 2026-11-25. The
table was refit on 2026-11-25 against charger-delivered Ah (`docs/calibration-checkin-2026-11-25.md`);
the first fit used the BMS counter and read ~15–20 points high. What is still not measured is the
low knee: the 12.90 V → 21 % point is extrapolated, and 12.97–13.11 V rests on a handful of rest
episodes. The owner will run base 2012 down to about 20 % a few times to supply the data.
- **Where it lives:** `VOLTAGE_TABLE`, `VOLTAGE_PLATEAU_V` (13.30 V), `FIRST_VOLTAGE_MARGIN_PTS` (10) and
  `FOLLOW_DOWN_MARGIN_PTS` (3) in `android/app/src/main/java/dev/joely/bmsmon/model/SocEstimate.kt`
  (tests in `SocEstimateTest.kt`; the table is also in `CLAUDE.md`'s "Estimated SOC").
- **Method (do not use `remaining_ah / full_charge_ah` as truth):** between two full charges, true
  remaining = counter − drift, with the drift fixed at the next charge start by the Ah the charger
  delivers and spread linearly in time. Skip intervals where the BMS re-anchored (`pendingAh`).
- **First low run, 2026-11-26** (`docs/calibration-checkin-2026-11-26.md`): 2012-A rested 61 min at
  12.889 V with a true 25.8 Ah (24.6 %); the table said 21 %. October's post-re-anchor charge had
  the table 3–4 points high at 12.97–12.99 V, so nothing was changed. The owner is running the
  base down again (about 20 %, one hour of rest, then a full charge).
- **Second run, 2026-12-05** (`docs/calibration-checkin-2026-12-05.md`): stopped at ~35 %, so not
  below 12.97 V. After a 67 min rest the table read 37 % at 13.047 V against a true 34.8 % (2012-A)
  and 35 % at 13.027 V against at most 36.8 % (2012-B). The low end still rests on one run.
- **Done when:** at least two clean rests below 12.97 V are in the cloud data and the table's low
  end is re-fit or confirmed.

**Decide whether to upload `pendingAh`.** Added 2026-11-25. The BMS's pending counter correction
is parsed on the phone but is not in Room or the upload, so a re-anchor shows in prod only as
`est_remaining_ah − remaining_ah`. Until the parser fix the value leaked into `full_charge_ah` (as
~40 million Ah); those 151 300 rows were repaired on 2026-11-25 and what they encoded is kept in
`docs/data/bms-reanchor-episodes-2026-10-11.csv` (10-minute buckets, five episodes).
- **If yes:** a nullable `samples` column (server first, `add_column_if_missing`), `SampleJson` /
  `SampleIn`, and a Room column so the one-time replay can see a re-anchor.
- **Done when:** decided, and built if yes.

**Standby-drain estimate: confirm it in the field.** Added 2026-11-25 (`DrainModel`, "Estimated
SOC" in `CLAUDE.md`). Installed while both 2012 packs were mid BMS re-anchor, so it has no anchor yet.
- **First full charge after install:** both packs should anchor (`est_soc` = BMS reading right
  after, then falling ~2.5 Ah/day below the counter). 2012-B is only "full" to the estimator while
  its taper reaches `TAPER_MIN_V` 13.90 V under 3 A; it read 13.95–13.96 V on 2026-11-17 and has been
  falling ~10 mV a charge. If B stops anchoring, lower the threshold or anchor B off its partner.
- **Second full charge:** the first learned rate. Check it against the SQL figure (counter at charge
  start − (105 − Ah delivered), over the days between).
- **The BMS's re-anchor overshoot:** the first full charge after 2026-11-25 is the second
  measurement (October's was 7–11 Ah low). If it agrees, decide whether the estimate may read above
  a freshly re-anchored BMS.
- **Charge ETA:** decided 2026-11-26. An estimated pack's ETA is now the Ah still missing at the
  live current plus 2.5 min, with no learned tail (`CLAUDE.md`, "Charge ETA on an estimated pack").
  **Check at the next full charge of base 2012:** `eta_full_min` against the real time left, hourly
  and in the last 30 min. Expect within ~10 min and a little long (the estimate ran ~1 Ah low in
  the backtest). If it is not, look at the estimate's error at charge start before touching the 2.5.
- **Counter ceiling:** 2026-11-26, base 2016's first charge froze the display at 57 % for six hours
  (counter pinned at 120 Ah). Fixed the same day (`ChargeSeg.uncountedAh`). **Check at the next
  charge of a spare** (base 2023, 99 % on the BMS at a real ~45 %): `est_soc` keeps
  rising after `remaining_ah` reaches 120, and ends within a few points of 100 before the taper.
- **2026-11-26, first full charge after install:** both packs anchored (B's taper reached
  13.97–14.00 V under 3 A). Second re-anchor measurement: the BMS target was 7.8 Ah low on 2012-A
  (18.0 against a true 25.8), in line with October. Decision: the estimate still never reads above
  the BMS; a third low run decides (`docs/calibration-checkin-2026-11-26.md`).
- **Watch 2012-B after that charge:** its counter ended at 94.76 Ah on a full pack, so the base
  reads about 10 points low. It should recover within one or two full charges. If it does not,
  decide whether a taper-ended charge may set the lower pack to full.
- **2026-12-05, second full charge** (`docs/calibration-checkin-2026-12-05.md`):
  - *Drain model:* real drift 2.93 Ah/day (A) and 2.61 (B) over 8.6 days against the seed 2.5. On
    the drain alone A would have read 38 % at a true 35 %.
  - *No rate was learned.* A time sync set the phone's clock back a few seconds at 08:59:55Z,
    inside the charge; the frame after it read as a gap and invalidated the charge for both packs
    (`ahPerDay` is still empty in the phone's store). Such steps show in prod as frames 0.85 s
    apart, seven times from 2026-11-20 to 12-05. Fixed in `followCharge` (a step back of up to
    `CHARGE_GAP_MS` no longer invalidates). **Check at the next full charge of base 2012** that
    `est_remaining_ah` then falls below the counter at the learned rate, not 2.50 Ah/day.
  - *Charge ETA:* 55–65 min long on A and 75–80 on B from plug-in to the last minutes, all of it
    the estimate's 7–9 Ah error at the start (the formula fell minute for minute). In the last six
    minutes it climbed to 148 / 199 min as the current fell. Fixed: capped at 18 min from 13.70 V.
  - *Why the estimate was low:* A, a first voltage correction in the steep band on 12-01 (now needs
    20 points there); B, its counter had been left at 94.76 Ah on a full pack.
  - *Counter ceiling:* field-checked on 2012-A. Its counter pinned at 120 Ah at 11:13:27Z and the
    estimate kept rising for the last 79 min. The spare-charge check above still stands.
  - *2012-B recovered:* its counter ended at 117.23 Ah, correction 12.23 Ah, estimate 99 %.
- **Installed 2026-12-05 16:15Z:** the three fixes from that charge (steep-band margin, ETA cap,
  clock step). None is field-checked yet.
- **Done when:** two full charges are in, the learned rate matches SQL within 0.5 Ah/day, and the
  ETA decision is made.

## Daily-driver detection and the parked drain rate — installed 2026-12-06 00:37Z

- **Seen at install:** base 2016 went from 78 % to 96 % (A) and 97 % (B) at its first frame, parked
  since its 2026-11-27 charge. Base 2012 was unchanged (95 %).
- **Parked rate:** at the next full charge of base 2016 (parked since 2026-11-27), check that
  `parkedAhPerDay` is learned (the interval must be ≥ 7 days, all parked) and compare it with the
  0.4 Ah/day seed. Base 2023 has no anchor yet: its first full charge sets one, the second teaches.
- **Detection:** not yet seen on a real change of chair. When the owner next drives base 2016 for
  an outing, the log should read `daily driver: 2012 -> 2016` within the hour, Settings › Battery
  groups should show the star on 2016, and it should move back the same way on return.
- **Spare low-charge notice:** a parked base's estimate now keeps falling (no 14-day stop), so the
  fleet-wide capacity notification at 30 % is its recharge reminder (~80 days before empty at
  0.4 Ah/day).
- **Recharge-by date (built 2026-12-06):** after the deploy and install, check that base 2016
  shows a date about six months out and base 2023 one in early January 2027 on the phone's All
  Batteries list, the web fleet rail and the two desktop widgets, and that base 2012 shows none.
  At 2016's and 2023's next full charge the date should jump out again.
- **Daily driver on the web (built 2026-12-06):** `GET /web/bases` should answer
  `"daily_driver": "2012"` once the new app has started. The switch on the web can only be seen
  with the real chair switch above.
- **Done when:** one parked rate is learned and one real switch has been seen.

## Opportunistic — next time the code is touched

- **Settings › Battery saver "Motion sensing active" line:** both permission states (granted /
  denied) have never been confirmed on-device. Done when each state has been seen on the Pixel.
- **`foldMotion` test:** pin "a run starts at the reading's own `atMs`" (immediate close on an old
  reading) next time `model/BatterySaver.kt` is edited.
- **Cosmetic deferrals** from `.superpowers/HANDOVER-2026-08-10.md` item 6 (`_clip_motion_at`
  lower-bound test, a long `sampleJson` line, two phrasing imprecisions, `MotionSource` late-callback
  guard) — batch with adjacent work; never blocking.

## Architecture review follow-ups

The Tier 2–4 roadmap (and the status of every Tier-1 item) is tracked in the 2026-10-02
architecture review (kept out of the public repo), §Fix roadmap — that table, with its Status
column, is the tracker; don't duplicate its rows here. Its one-off sizing checks are listed there
under "Read-only checks the owner can run".
