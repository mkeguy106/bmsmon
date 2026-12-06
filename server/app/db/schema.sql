-- Boot-time column changes go through these two session-local helpers, never a bare
-- ADD/DROP COLUMN with IF [NOT] EXISTS (a guard test greps for both forms): ALTER TABLE
-- takes ACCESS EXCLUSIVE even when its IF [NOT] EXISTS turns it into a no-op, so every
-- boot queued behind any reader of the table (the nightly pg_dump holds ACCESS SHARE on
-- every table for minutes) and every later query queued behind the boot. Any other
-- ALTER TABLE in this file must sit behind its own catalog check, as the PK migration
-- below does. The helpers read the catalog first, so a boot against an up-to-date
-- database takes no table lock at all (tests/test_schema_apply.py pins that). A change a
-- concurrent schema run made first counts as done. pg_temp: they vanish with the session.
-- Indexes on samples are DECLARED here only (ON ONLY, inside a to_regclass guard); the
-- maintenance pass builds them online (app/db/online_index.py).
CREATE OR REPLACE FUNCTION pg_temp.add_column_if_missing(tbl regclass, col text, typ text)
RETURNS void LANGUAGE plpgsql AS $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_attribute
                  WHERE attrelid = tbl AND attname = col AND attnum > 0 AND NOT attisdropped) THEN
    BEGIN
      EXECUTE format('ALTER TABLE %s ADD COLUMN %I %s', tbl, col, typ);
    EXCEPTION WHEN duplicate_column THEN
      NULL;  -- a concurrent run added it after the check above: already present
    END;
  END IF;
END $$;

CREATE OR REPLACE FUNCTION pg_temp.drop_column_if_present(tbl regclass, col text)
RETURNS void LANGUAGE plpgsql AS $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_attribute
              WHERE attrelid = tbl AND attname = col AND attnum > 0 AND NOT attisdropped) THEN
    BEGIN
      EXECUTE format('ALTER TABLE %s DROP COLUMN %I', tbl, col);
    EXCEPTION WHEN undefined_column THEN
      NULL;  -- a concurrent run dropped it after the check above: already gone
    END;
  END IF;
END $$;

CREATE TABLE IF NOT EXISTS devices (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  install_uuid text UNIQUE NOT NULL,
  public_key_spki bytea NOT NULL,
  label text,
  created_at timestamptz NOT NULL DEFAULT now(),
  last_seen_at timestamptz,
  revoked boolean NOT NULL DEFAULT false
);
-- DATA-28: the app build that last uploaded for this device (its User-Agent), shown on the
-- admin device list. Written by queries.touch_device and queries.record_user_agent.
SELECT pg_temp.add_column_if_missing('devices', 'user_agent', 'text');
-- The phone's latest charger snapshot (the `phone` block of a live ingest batch).
-- phone_status_at is SERVER time at write; phone_fault_since is clamped to <= it.
SELECT pg_temp.add_column_if_missing('devices', 'phone_level', 'smallint');
SELECT pg_temp.add_column_if_missing('devices', 'phone_plugged', 'smallint');
SELECT pg_temp.add_column_if_missing('devices', 'phone_charge_mah', 'integer');
SELECT pg_temp.add_column_if_missing('devices', 'phone_fault', 'boolean');
SELECT pg_temp.add_column_if_missing('devices', 'phone_fault_since', 'timestamptz');
SELECT pg_temp.add_column_if_missing('devices', 'phone_status_at', 'timestamptz');

CREATE TABLE IF NOT EXISTS enrollment_codes (
  code_hash text PRIMARY KEY,
  created_by text NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(),
  expires_at timestamptz NOT NULL,
  used_at timestamptz,
  device_id uuid REFERENCES devices(id)
);

CREATE TABLE IF NOT EXISTS batteries (
  address text PRIMARY KEY,
  advertised_name text,
  alias text,
  group_id text,
  first_seen timestamptz NOT NULL DEFAULT now(),
  last_seen timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS samples (
  device_id uuid NOT NULL,
  address text NOT NULL,
  ts_ms bigint NOT NULL,
  ts timestamptz NOT NULL,
  state text,
  soc real, current_a real, power_w real, voltage_v real,
  temp_c real, mosfet_temp_c int, soh int,
  full_charge_ah real, remaining_ah real, cycles int,
  cell_min_v real, cell_max_v real,
  cell1_v real, cell2_v real, cell3_v real, cell4_v real,
  regen boolean NOT NULL DEFAULT false,
  link_event text,
  received_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (address, ts, ts_ms, device_id)
) PARTITION BY RANGE (ts);

-- SRV-15 index diet: the PK used to be (device_id, address, ts_ms, ts) — device_id-first
-- made it useless for every address+time access path, so a near-duplicate secondary index
-- samples_addr_ts (address, ts DESC) (~190 MB/month in prod, indexes > heap) was carried
-- on top. Same column SET reordered to (address, ts, ts_ms, device_id) — dedup semantics
-- identical, and the (address, ts) prefix now serves fleet_snapshot's LATERAL latest-row
-- probe (backward scan), first_sample_ms, samples_range and the analytics raw tails, so
-- samples_addr_ts is dropped outright. Fresh installs get the new PK from CREATE TABLE
-- above; the DO block migrates a legacy DB exactly once (detected via pg_index column
-- order), in ONE transaction. NOTE: the ALTERs take ACCESS EXCLUSIVE on samples while
-- every partition's PK index is rebuilt — seconds-to-minutes at prod volume (~2M rows);
-- the prod deploy is done manually, watching it.
DO $$
DECLARE
  pk_name text;
  pk_cols text;
BEGIN
  SELECT c.relname,
         (SELECT string_agg(a.attname, ',' ORDER BY k.ord)
            FROM unnest(i.indkey::int2[]) WITH ORDINALITY AS k(attnum, ord)
            JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = k.attnum)
    INTO pk_name, pk_cols
    FROM pg_index i
    JOIN pg_class c ON c.oid = i.indexrelid
   WHERE i.indrelid = 'samples'::regclass AND i.indisprimary;
  IF pk_cols = 'device_id,address,ts_ms,ts' THEN
    EXECUTE format('ALTER TABLE samples DROP CONSTRAINT %I', pk_name);
    ALTER TABLE samples ADD PRIMARY KEY (address, ts, ts_ms, device_id);
    DROP INDEX IF EXISTS samples_addr_ts;
  END IF;
END $$;

-- SRV-14: 30-minute analytics rollup of samples. history_series serves closed 30-min
-- buckets straight from here (~48 rows/pack/day instead of ~57,600 raw rows), and
-- trend_series re-aggregates it for any bucket that is a MULTIPLE of 30 min — which is
-- why the table stores per-metric SUMS + COUNTS, never averages: sums re-aggregate
-- exactly, averages of averages don't. Per-metric counts carry each consumer's NULL
-- semantics (history's soc IS NOT NULL filter = soc_n > 0); n counts every real-telemetry
-- row (link_event IS NULL) so a bucket whose metrics are all NULL still exists, exactly
-- like a raw GROUP BY. Small table (fleet x 48/day), no partitioning, plain PK.
-- Written ONLY by the background rollup task (app/db/rollup.py) — never by ingest.
CREATE TABLE IF NOT EXISTS samples_rollup (
  address text NOT NULL,
  bucket_ms bigint NOT NULL,
  n int NOT NULL,
  soc_sum double precision, soc_n int NOT NULL,
  soh_sum bigint, soh_n int NOT NULL,
  spread_sum double precision, spread_n int NOT NULL,
  temp_sum double precision, temp_n int NOT NULL,
  temp_min real, temp_max real,
  PRIMARY KEY (address, bucket_ms)
);

-- Rollup high-water mark (single row): every bucket with bucket_ms < high_water_ms has
-- been rolled up for ALL packs. An explicit state row, deliberately NOT MAX(bucket_ms):
-- MAX conflates "processed through here" with "data exists" — a quiet fleet would leave
-- the mark stale and force queries to raw-scan known-empty buckets, and a fresh backfill
-- could not distinguish an idle pack from an unprocessed one.
CREATE TABLE IF NOT EXISTS samples_rollup_state (
  id smallint PRIMARY KEY DEFAULT 1 CHECK (id = 1),
  high_water_ms bigint NOT NULL
);

-- DB retention (2026-07-22 design): samples_rollup is the permanent (5-10 year) battery-health
-- archive, so it also keeps the two long-term fade signals raw carries: absolute full-charge
-- capacity (cap_sum/cap_n, sum + count so coarser buckets re-aggregate exactly) and the cycle
-- count (monotonic, so max of maxes is exact). rollup_schema_ver: when the code's
-- rollup.ROLLUP_SCHEMA_VER is higher, the next rollup pass resets the high-water mark once,
-- re-rolling every bucket from raw so new columns are backfilled.
SELECT pg_temp.add_column_if_missing('samples_rollup', 'cap_sum', 'double precision');
SELECT pg_temp.add_column_if_missing('samples_rollup', 'cap_n', 'int NOT NULL DEFAULT 0');
SELECT pg_temp.add_column_if_missing('samples_rollup', 'cycles_max', 'int');
SELECT pg_temp.add_column_if_missing('samples_rollup_state', 'rollup_schema_ver',
                                     'smallint NOT NULL DEFAULT 0');

-- One row per raw samples partition the retention pass dropped (app/db/retention.py), with
-- the rows it held. The DROP and this row commit together. The NAS backup's content floor
-- reads count(samples) + sum(row_count), which only ever grows, so a deliberate drop is
-- never mistaken for an emptied database. A month can appear twice: a very late sample can
-- re-create a dropped partition, and the next pass drops it again.
CREATE TABLE IF NOT EXISTS samples_retention_log (
  id bigserial PRIMARY KEY,
  partition_name text NOT NULL,
  row_count bigint NOT NULL,
  dropped_at timestamptz NOT NULL DEFAULT now()
);

-- SEC-12/SRV-22: GPS retention scrub watermark (single row). The daily scrub walks only
-- [scrubbed_before_ms, cutoff) and then advances the mark to the cutoff. Samples that
-- arrive already past retention have their coordinates stripped at ingest
-- (routers/api_device.py), so the mark never needs to look behind itself.
CREATE TABLE IF NOT EXISTS gps_scrub_state (
  id smallint PRIMARY KEY DEFAULT 1 CHECK (id = 1),
  scrubbed_before_ms bigint NOT NULL
);

SELECT pg_temp.add_column_if_missing('samples', 'lat', 'double precision');
SELECT pg_temp.add_column_if_missing('samples', 'lon', 'double precision');
SELECT pg_temp.add_column_if_missing('samples', 'gps_accuracy_m', 'real');
SELECT pg_temp.add_column_if_missing('samples', 'eta_full_min', 'real');
SELECT pg_temp.add_column_if_missing('samples', 'motion_activity', 'text');
SELECT pg_temp.add_column_if_missing('samples', 'motion_confidence', 'smallint');
SELECT pg_temp.add_column_if_missing('samples', 'motion_still', 'boolean');
SELECT pg_temp.add_column_if_missing('samples', 'motion_at_ms', 'bigint');
SELECT pg_temp.add_column_if_missing('samples', 'est_soc', 'real');
SELECT pg_temp.add_column_if_missing('samples', 'est_remaining_ah', 'real');
SELECT pg_temp.add_column_if_missing('samples', 'est_source', 'text');
-- The phone's "recharge by" date for a parked pack (epoch ms): when its estimate reaches the
-- recharge level at its parked drain rate. NULL for the daily driver and while charging.
SELECT pg_temp.add_column_if_missing('samples', 'recharge_by_ms', 'bigint');
SELECT pg_temp.add_column_if_missing('samples', 'cell1_v', 'real');
SELECT pg_temp.add_column_if_missing('samples', 'cell2_v', 'real');
SELECT pg_temp.add_column_if_missing('samples', 'cell3_v', 'real');
SELECT pg_temp.add_column_if_missing('samples', 'cell4_v', 'real');

-- WEB-5: the jsonb `cells` column was dead contract cruft — never sent by the phone
-- (CloudJson.kt has no such field), never read by the web. Dropping on the partitioned
-- parent cascades to every partition; the helper keeps this idempotent and lock-free on
-- every start.
SELECT pg_temp.drop_column_if_present('samples', 'cells');

-- SRV-23: charging rows only (current > 0.1 A, real telemetry), covering exactly what
-- queries.charge_session_buckets reads: a 30-day charge-session lookup is an index-only
-- scan of one pack's charging minutes instead of a full read of every partition in the
-- window. Declared ON ONLY (metadata on the parent, no data read; later partitions get it
-- automatically); the partitions that already exist are indexed in the background,
-- CONCURRENTLY, by app/db/online_index.py. Never here, where a build would block ingest.
DO $$
BEGIN
  IF to_regclass('samples_charging_idx') IS NULL THEN
    CREATE INDEX samples_charging_idx ON ONLY samples (address, ts)
      INCLUDE (ts_ms, soc, temp_c)
      WHERE current_a > 0.1 AND link_event IS NULL;
  END IF;
END $$;

-- One-way temperature-alert config pushed from the phone (latest-wins per device+profile). The
-- webui reads these to alert on exactly what the phone does; there is no write path back from web.
CREATE TABLE IF NOT EXISTS device_temp_config (
  device_id uuid NOT NULL,
  profile_id text NOT NULL,
  cold_caution_c int NOT NULL,
  hot_caution_c int NOT NULL,
  cold_crit_c int NOT NULL,
  hot_crit_c int NOT NULL,
  unit text NOT NULL,
  updated_at_ms bigint NOT NULL,
  received_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (device_id, profile_id)
);

-- WEB-6c: optional profile envelope (BMS cutoffs + charge lock/resume) pushed by newer
-- app builds; NULL when an older app pushed the config. Mirrored read-only by the web.
SELECT pg_temp.add_column_if_missing('device_temp_config', 'cutoff_cold_c', 'real');
SELECT pg_temp.add_column_if_missing('device_temp_config', 'cutoff_hot_c', 'real');
SELECT pg_temp.add_column_if_missing('device_temp_config', 'charge_lock_cold_c', 'real');
SELECT pg_temp.add_column_if_missing('device_temp_config', 'charge_lock_hot_c', 'real');
SELECT pg_temp.add_column_if_missing('device_temp_config', 'charge_resume_cold_c', 'real');

-- One-way capacity alert config pushed from the phone (latest-wins per device, device-level
-- not per-profile). Tells the webui the SOC threshold at which a low pack seizes the main
-- stage, plus whether capacity alerts are on. Read-only mirror on the web; no write path back.
CREATE TABLE IF NOT EXISTS device_alert_config (
  device_id text PRIMARY KEY,
  seize_soc int,
  alerts_on boolean,
  updated_at_ms bigint
);

-- The phone's roster (one-way phone push, device-level, latest-wins): which bases exist and
-- which packs the phone still has. A base listed here with no pack is shown as a base with
-- no batteries; a pack absent from the newest roster is hidden once it has stopped reporting.
CREATE TABLE IF NOT EXISTS device_roster (
  device_id text PRIMARY KEY,
  groups jsonb NOT NULL,
  addresses text[] NOT NULL,
  updated_at_ms bigint NOT NULL,
  received_at timestamptz NOT NULL DEFAULT now()
);
-- The phone's daily driver: one of the roster's group ids, NULL from an app that sends none.
SELECT pg_temp.add_column_if_missing('device_roster', 'daily_driver', 'text');

-- The phone-battery alarm threshold, shared by the phone and the WebUI (single row, last
-- change wins by updated_at). low_pct NULL = the alarm is OFF. No row = the env fallback.
CREATE TABLE IF NOT EXISTS phone_alert_config (
  id smallint PRIMARY KEY CHECK (id = 1),
  low_pct smallint,
  updated_at timestamptz NOT NULL,
  updated_by text NOT NULL CHECK (updated_by IN ('phone', 'web'))
);

-- Learned discharge-range parameter bands pushed from the phone (one-way, latest-wins per
-- device+pack). The webui's range.ts formula twin reads these; no write path back from web.
CREATE TABLE IF NOT EXISTS device_range_config (
  device_id uuid NOT NULL,
  address text NOT NULL,
  wh_per_day_lo real NOT NULL,
  wh_per_day_hi real NOT NULL,
  active_w_lo real NOT NULL,
  active_w_hi real NOT NULL,
  wh_per_mile_lo real NOT NULL,
  wh_per_mile_hi real NOT NULL,
  learned_days int NOT NULL DEFAULT 0,
  updated_at_ms bigint NOT NULL,
  received_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (device_id, address)
);

-- WebUI-authored free-text notes per base (first WebUI write path). One row per base_id,
-- latest-wins on upsert; no phone involvement.
CREATE TABLE IF NOT EXISTS web_notes (
  base_id text PRIMARY KEY,
  body text NOT NULL,
  updated_at_ms bigint NOT NULL,
  received_at timestamptz NOT NULL DEFAULT now()
);

-- Time-limited public location-share links (capability URLs; the /share/ Traefik zone
-- bypasses Authentik). Only sha256(token) is stored — the full URL is returned once at
-- creation and never again. Guests get today's GPS trail only; feed queries clamp
-- server-side and never return battery fields. revoked_at NULL = not revoked.
CREATE TABLE IF NOT EXISTS location_shares (
  id bigserial PRIMARY KEY,
  token_hash text NOT NULL UNIQUE,
  name text NOT NULL,
  created_at bigint NOT NULL,
  expires_at bigint NOT NULL,
  revoked_at bigint,
  created_by text,
  last_access_ms bigint,
  access_count bigint NOT NULL DEFAULT 0
);

-- Read-only API keys for headless telemetry clients (the desktop widgets).
-- Distinct from device JWTs (write path) and Authentik (browser SSO): those cannot
-- serve a widget, which has no browser session and must not be able to write.
-- Only the sha256 is stored, so a dump of this table yields no usable key.
CREATE TABLE IF NOT EXISTS api_keys (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  name text NOT NULL,
  key_hash text UNIQUE NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(),
  last_used_at timestamptz,
  revoked_at timestamptz
);
