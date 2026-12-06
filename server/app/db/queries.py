import json
import logging
import time
from datetime import datetime, timezone

import asyncpg

from app.db.partitions import ensure_partitions_for_range
from app.db.pool import MAINTENANCE_TIMEOUT_S
from app.db.rollup import ROLLUP_BUCKET_MS, get_high_water_ms

_COLS = ["state", "soc", "current_a", "power_w", "voltage_v", "temp_c", "mosfet_temp_c",
         "soh", "full_charge_ah", "remaining_ah", "cycles", "cell_min_v", "cell_max_v",
         "link_event", "lat", "lon", "gps_accuracy_m", "eta_full_min",
         "motion_activity", "motion_confidence", "motion_still", "motion_at_ms",
         "est_soc", "est_remaining_ah", "est_source", "recharge_by_ms"]

# Fixes with a larger claimed accuracy radius than this are coarse network/cell fallbacks
# (fused provider without GNSS lock, e.g. right after a phone reboot — observed 363-636 m
# jumps ~433 m off) and are excluded from rendered tracks. Real fixes run <=200 m even in a
# vehicle without GNSS; raw samples keep every fix regardless.
GPS_ACCURACY_MAX_M = 250


def sample_row(device_id: str, address: str, s: dict) -> dict:
    ts_ms = int(s["ts_ms"])
    row = {"device_id": device_id, "address": address, "ts_ms": ts_ms,
           "ts": datetime.fromtimestamp(ts_ms / 1000, tz=timezone.utc)}
    for c in _COLS:
        row[c] = s.get(c)
    row["regen"] = bool(s.get("regen", False))
    cells = s.get("cells")
    for i in range(4):
        row[f"cell{i + 1}_v"] = cells[i] if cells and i < len(cells) else None
    return row


# SRV-9: single set-based insert over unnest'd typed arrays so RETURNING can report
# the number of rows ACTUALLY inserted — ON CONFLICT DO NOTHING dedups (samples PK)
# no longer count as accepted. Array types mirror the samples column types.
_INSERT = """
WITH ins AS (
  INSERT INTO samples
    (device_id,address,ts_ms,ts,state,soc,current_a,power_w,voltage_v,temp_c,
     mosfet_temp_c,soh,full_charge_ah,remaining_ah,cycles,cell_min_v,cell_max_v,regen,link_event,
     lat,lon,gps_accuracy_m,eta_full_min,cell1_v,cell2_v,cell3_v,cell4_v,
     motion_activity,motion_confidence,motion_still,motion_at_ms,
     est_soc,est_remaining_ah,est_source,recharge_by_ms)
  SELECT * FROM unnest(
    $1::uuid[], $2::text[], $3::bigint[], $4::timestamptz[], $5::text[],
    $6::real[], $7::real[], $8::real[], $9::real[], $10::real[],
    $11::int[], $12::int[], $13::real[], $14::real[], $15::int[],
    $16::real[], $17::real[], $18::boolean[], $19::text[],
    $20::float8[], $21::float8[], $22::real[], $23::real[],
    $24::real[], $25::real[], $26::real[], $27::real[],
    $28::text[], $29::smallint[], $30::boolean[], $31::bigint[],
    $32::real[], $33::real[], $34::text[], $35::bigint[])
  ON CONFLICT DO NOTHING
  RETURNING 1
)
SELECT count(*) FROM ins
"""

_INSERT_FIELDS = ["device_id", "address", "ts_ms", "ts", "state", "soc", "current_a",
                  "power_w", "voltage_v", "temp_c", "mosfet_temp_c", "soh",
                  "full_charge_ah", "remaining_ah", "cycles", "cell_min_v", "cell_max_v",
                  "regen", "link_event", "lat", "lon", "gps_accuracy_m",
                  "eta_full_min", "cell1_v", "cell2_v", "cell3_v", "cell4_v",
                  "motion_activity", "motion_confidence", "motion_still", "motion_at_ms",
                  "est_soc", "est_remaining_ah", "est_source", "recharge_by_ms"]


# Fleet-wide reads (share trail, history, rollup, GPS scrub) are driven per pack from the
# small `batteries` registry (SRV-16), so every address that has a sample MUST have a
# registry row. insert_samples is the only writer of samples and guarantees it below,
# unless its caller already registered every address (ingest: upsert_battery, in the same
# transaction); register_orphan_addresses (maintenance pass) backfills any row written
# another way.
_REGISTER_ADDRESSES = """
INSERT INTO batteries (address)
SELECT DISTINCT a FROM unnest($1::text[]) AS a
ON CONFLICT (address) DO NOTHING
"""


logger = logging.getLogger(__name__)


async def insert_samples(conn: asyncpg.Connection, rows: list[dict], *,
                         registered: bool = False) -> int:
    """Insert sample rows; returns the count of rows actually inserted (duplicates
    already present under the samples PK are skipped and NOT counted). registered=True:
    the caller has already given every address a registry row in this transaction, so the
    registry write is skipped."""
    if not rows:
        return 0
    ts_all = [r["ts_ms"] for r in rows]
    await ensure_partitions_for_range(conn, min(ts_all), max(ts_all))
    if not registered:
        # A registry failure must never fail the write: run it in a savepoint so a database
        # error rolls back only the registry write (the maintenance backfill repairs it).
        try:
            async with conn.transaction():
                await conn.execute(_REGISTER_ADDRESSES, sorted({r["address"] for r in rows}))
        except Exception as e:
            logger.warning("insert_samples: registry insert failed (%s); samples still "
                           "stored, maintenance will backfill", type(e).__name__)
    cols = [[r[f] for r in rows] for f in _INSERT_FIELDS]
    return await conn.fetchval(_INSERT, *cols)


# A loose index scan over the samples key: one descent of each partition's (address, ts)
# prefix per distinct address (~250 buffers for the 8-pack fleet), never a full scan.
_ORPHAN_ADDRESSES = """
WITH RECURSIVE a AS (
  (SELECT address FROM samples ORDER BY address LIMIT 1)
  UNION ALL
  SELECT (SELECT s.address FROM samples s WHERE s.address > a.address
           ORDER BY s.address LIMIT 1)
    FROM a WHERE a.address IS NOT NULL
)
INSERT INTO batteries (address)
SELECT address FROM a WHERE address IS NOT NULL
ON CONFLICT (address) DO NOTHING
"""


async def register_orphan_addresses(conn) -> int:
    """Backfill a registry row for every samples address that lacks one (see
    _REGISTER_ADDRESSES). Returns the rows added; above 0 means some writer bypassed
    insert_samples."""
    status = await conn.execute(_ORPHAN_ADDRESSES, timeout=MAINTENANCE_TIMEOUT_S)
    return int(status.rsplit(" ", 1)[-1])  # "INSERT 0 n"


async def upsert_battery(conn, address, advertised_name, alias, group_id, ts_ms: int) -> None:
    ts = datetime.fromtimestamp(ts_ms / 1000, tz=timezone.utc)
    await conn.execute(
        """INSERT INTO batteries (address, advertised_name, alias, group_id, first_seen, last_seen)
           VALUES ($1,$2,$3,$4,$5,$5)
           ON CONFLICT (address) DO UPDATE SET
             advertised_name = COALESCE(EXCLUDED.advertised_name, batteries.advertised_name),
             alias = COALESCE(EXCLUDED.alias, batteries.alias),
             group_id = COALESCE(EXCLUDED.group_id, batteries.group_id),
             last_seen = GREATEST(batteries.last_seen, EXCLUDED.last_seen)""",
        address, advertised_name, alias, group_id, ts,
    )


async def upsert_temp_config(conn, device_id, cfg: dict) -> None:
    """Store the latest temperature-alert config for a device+profile (one-way phone push).

    The envelope fields (cutoff_*/charge_*, WEB-6c) are optional in the push body and
    stored as NULL when absent — an old-app push overwrites them to NULL too, which is
    correct latest-wins semantics (the row always mirrors the most recent push whole)."""
    await conn.execute(
        """INSERT INTO device_temp_config
             (device_id, profile_id, cold_caution_c, hot_caution_c, cold_crit_c, hot_crit_c,
              unit, updated_at_ms,
              cutoff_cold_c, cutoff_hot_c, charge_lock_cold_c, charge_lock_hot_c,
              charge_resume_cold_c, received_at)
           VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12,$13, now())
           ON CONFLICT (device_id, profile_id) DO UPDATE SET
             cold_caution_c = EXCLUDED.cold_caution_c,
             hot_caution_c = EXCLUDED.hot_caution_c,
             cold_crit_c = EXCLUDED.cold_crit_c,
             hot_crit_c = EXCLUDED.hot_crit_c,
             unit = EXCLUDED.unit,
             updated_at_ms = EXCLUDED.updated_at_ms,
             cutoff_cold_c = EXCLUDED.cutoff_cold_c,
             cutoff_hot_c = EXCLUDED.cutoff_hot_c,
             charge_lock_cold_c = EXCLUDED.charge_lock_cold_c,
             charge_lock_hot_c = EXCLUDED.charge_lock_hot_c,
             charge_resume_cold_c = EXCLUDED.charge_resume_cold_c,
             received_at = now()
           WHERE EXCLUDED.updated_at_ms >= device_temp_config.updated_at_ms""",
        device_id, cfg["profile_id"], cfg["cold_caution_c"], cfg["hot_caution_c"],
        cfg["cold_crit_c"], cfg["hot_crit_c"], cfg["unit"], cfg["updated_at_ms"],
        cfg.get("cutoff_cold_c"), cfg.get("cutoff_hot_c"), cfg.get("charge_lock_cold_c"),
        cfg.get("charge_lock_hot_c"), cfg.get("charge_resume_cold_c"),
    )


async def get_temp_config_all(conn) -> list[dict]:
    """Latest temperature-alert config per device+profile, newest first (for the read-only webui)."""
    rows = await conn.fetch(
        """SELECT device_id, profile_id, cold_caution_c, hot_caution_c, cold_crit_c, hot_crit_c,
                  unit, updated_at_ms, received_at,
                  cutoff_cold_c, cutoff_hot_c, charge_lock_cold_c, charge_lock_hot_c,
                  charge_resume_cold_c
           FROM device_temp_config ORDER BY updated_at_ms DESC"""
    )
    return [dict(r) for r in rows]


async def upsert_alert_config(conn, device_id: str, seize_soc: int, alerts_on: bool,
                              updated_at_ms: int) -> None:
    """Store the latest capacity-alert config for a device (one-way phone push, device-level).

    Latest-wins guarded on updated_at_ms (mirrors upsert_temp_config): an incoming push only
    overwrites the stored row when its updated_at_ms >= the stored one, so a stale/reordered
    push can't clobber a newer config."""
    await conn.execute(
        """INSERT INTO device_alert_config (device_id, seize_soc, alerts_on, updated_at_ms)
           VALUES ($1,$2,$3,$4)
           ON CONFLICT (device_id) DO UPDATE SET
             seize_soc = EXCLUDED.seize_soc,
             alerts_on = EXCLUDED.alerts_on,
             updated_at_ms = EXCLUDED.updated_at_ms
           WHERE EXCLUDED.updated_at_ms >= device_alert_config.updated_at_ms""",
        device_id, seize_soc, alerts_on, updated_at_ms,
    )


async def get_alert_config(conn) -> dict | None:
    """Single most-recent capacity-alert config across all devices (for the read-only webui)."""
    row = await conn.fetchrow(
        """SELECT device_id, seize_soc, alerts_on, updated_at_ms
           FROM device_alert_config ORDER BY updated_at_ms DESC LIMIT 1"""
    )
    return dict(row) if row else None


async def upsert_roster(conn, device_id: str, groups: list[dict], addresses: list[str],
                        updated_at_ms: int, daily_driver: str | None = None) -> None:
    """Store the phone's roster (one-way phone push, device-level). Latest-wins guarded on
    updated_at_ms, as upsert_alert_config."""
    await conn.execute(
        """INSERT INTO device_roster
             (device_id, groups, addresses, updated_at_ms, daily_driver, received_at)
           VALUES ($1, $2::jsonb, $3, $4, $5, now())
           ON CONFLICT (device_id) DO UPDATE SET
             groups = EXCLUDED.groups,
             addresses = EXCLUDED.addresses,
             updated_at_ms = EXCLUDED.updated_at_ms,
             daily_driver = EXCLUDED.daily_driver,
             received_at = now()
           WHERE EXCLUDED.updated_at_ms >= device_roster.updated_at_ms""",
        device_id, json.dumps(groups), addresses, updated_at_ms, daily_driver,
    )


async def get_roster(conn) -> dict | None:
    """The newest roster across all devices: {"groups": [{"id", "name"}], "addresses": [...],
    "updated_at_ms", "daily_driver"}, or None while no phone has uploaded one. daily_driver is
    a group id, or None from an app that sends none."""
    row = await conn.fetchrow(
        """SELECT groups, addresses, updated_at_ms, daily_driver
           FROM device_roster ORDER BY updated_at_ms DESC, received_at DESC LIMIT 1"""
    )
    if row is None:
        return None
    groups = row["groups"]
    return {"groups": json.loads(groups) if isinstance(groups, str) else groups,
            "addresses": list(row["addresses"]), "updated_at_ms": row["updated_at_ms"],
            "daily_driver": row["daily_driver"]}


async def upsert_phone_alert(conn, low_pct: int | None, at_ms: int, by: str) -> bool:
    """Last-writer-wins by change time: the row is replaced only when `at_ms` is strictly
    newer than the stored updated_at. Returns True when this change was applied."""
    row = await conn.fetchrow(
        """INSERT INTO phone_alert_config (id, low_pct, updated_at, updated_by)
           VALUES (1, $1, to_timestamp($2::float8 / 1000.0), $3)
           ON CONFLICT (id) DO UPDATE SET
             low_pct = EXCLUDED.low_pct, updated_at = EXCLUDED.updated_at,
             updated_by = EXCLUDED.updated_by
           WHERE phone_alert_config.updated_at < EXCLUDED.updated_at
           RETURNING id""",
        low_pct, at_ms, by)
    return row is not None


async def get_phone_alert(conn, default_low_pct: int | None) -> dict:
    """The shared phone-alert threshold as the wire shape; with no row, the env default."""
    row = await conn.fetchrow(
        "SELECT low_pct, (extract(epoch FROM updated_at) * 1000)::bigint AS ms, updated_by "
        "FROM phone_alert_config WHERE id = 1")
    if row is None:
        return {"low_pct": default_low_pct, "updated_at_ms": 0, "updated_by": "default"}
    return {"low_pct": row["low_pct"], "updated_at_ms": int(row["ms"]),
            "updated_by": row["updated_by"]}


async def upsert_range_config(conn, device_id, row: dict) -> None:
    """Store one pack's learned discharge-range bands (one-way phone push, latest-wins
    guarded on updated_at_ms — mirrors upsert_temp_config)."""
    await conn.execute(
        """INSERT INTO device_range_config
             (device_id, address, wh_per_day_lo, wh_per_day_hi, active_w_lo, active_w_hi,
              wh_per_mile_lo, wh_per_mile_hi, learned_days, updated_at_ms, received_at)
           VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10, now())
           ON CONFLICT (device_id, address) DO UPDATE SET
             wh_per_day_lo = EXCLUDED.wh_per_day_lo,
             wh_per_day_hi = EXCLUDED.wh_per_day_hi,
             active_w_lo = EXCLUDED.active_w_lo,
             active_w_hi = EXCLUDED.active_w_hi,
             wh_per_mile_lo = EXCLUDED.wh_per_mile_lo,
             wh_per_mile_hi = EXCLUDED.wh_per_mile_hi,
             learned_days = EXCLUDED.learned_days,
             updated_at_ms = EXCLUDED.updated_at_ms,
             received_at = now()
           WHERE EXCLUDED.updated_at_ms >= device_range_config.updated_at_ms""",
        device_id, row["address"], row["wh_per_day_lo"], row["wh_per_day_hi"],
        row["active_w_lo"], row["active_w_hi"], row["wh_per_mile_lo"], row["wh_per_mile_hi"],
        row["learned_days"], row["updated_at_ms"],
    )


async def get_range_config_all(conn) -> list[dict]:
    """Latest learned range bands per device+pack (for the read-only webui mirror)."""
    rows = await conn.fetch(
        """SELECT device_id, address, wh_per_day_lo, wh_per_day_hi, active_w_lo, active_w_hi,
                  wh_per_mile_lo, wh_per_mile_hi, learned_days, updated_at_ms, received_at
           FROM device_range_config ORDER BY updated_at_ms DESC"""
    )
    return [dict(r) for r in rows]


async def fleet_snapshot(conn) -> list[dict]:
    """Latest REAL telemetry row per pack. Link-event rows (BLE Connected/Disconnected
    transitions, all telemetry fields null) are skipped so a disconnect doesn't wipe the
    pack's last-known telemetry off the dashboard/WS snapshot.

    Driven by the small `batteries` registry with a LATERAL latest-row probe per pack
    (T2.5/SRV-6) so each call is a handful of backward index descents on the samples
    PK's (address, ts) prefix (SRV-15 — formerly the samples_addr_ts secondary) instead
    of a DISTINCT ON scan across every monthly partition ever created. The INNER lateral
    join keeps the old semantics: a battery row with no real telemetry yet (or a pack
    with only link-event rows) does not appear.

    A pack the phone has removed from its roster is left out: one that is absent from the
    newest device_roster and whose latest row is older than that roster. A pack still
    reporting after it always shows, so a wrong roster can never hide live data. With no
    roster (an older app) every pack shows."""
    rows = await conn.fetch(
        """WITH roster AS (
              SELECT addresses, updated_at_ms FROM device_roster
              ORDER BY updated_at_ms DESC, received_at DESC LIMIT 1
           )
           SELECT
              s.device_id, s.address, s.ts_ms, s.ts, s.state, s.soc, s.current_a, s.power_w,
              s.voltage_v, s.temp_c, s.mosfet_temp_c, s.soh, s.full_charge_ah, s.remaining_ah,
              s.cycles, s.cell_min_v, s.cell_max_v, s.regen, s.link_event,
              s.lat, s.lon, s.gps_accuracy_m, s.eta_full_min,
              s.est_soc, s.est_remaining_ah, s.est_source, s.recharge_by_ms, s.received_at,
              CASE WHEN s.cell1_v IS NULL THEN NULL
                   ELSE ARRAY[s.cell1_v, s.cell2_v, s.cell3_v, s.cell4_v] END AS cells,
              b.alias, b.group_id, b.advertised_name
           FROM batteries b
           JOIN LATERAL (
              SELECT * FROM samples s
              WHERE s.address = b.address AND s.link_event IS NULL
              ORDER BY s.ts DESC
              LIMIT 1
           ) s ON true
           WHERE NOT EXISTS (
              SELECT 1 FROM roster r
              WHERE upper(b.address) <> ALL (r.addresses)
                AND s.ts < to_timestamp(r.updated_at_ms::float8 / 1000.0)
           )
           ORDER BY b.address"""
    )
    return [dict(r) for r in rows]


async def recent_discharge_by_address(conn, since_ms: int, eps_a: float) -> dict[str, int]:
    """address -> ts_ms of its most recent discharging sample since [since_ms] (packs
    that haven't drawn in the window are absent). Lets the share feed answer "which base
    is the chair" when nothing is drawing *right now* — see routers/share.py.

    Same LATERAL shape as fleet_snapshot, so each pack is one bounded backward walk of
    the PK's (address, ts) prefix; the ts predicate alone prunes partitions (SRV-28).
    Bounded by the caller's window (~15 min), which is what keeps it cheap for packs that
    never discharge — measured on prod: ~6 ms, ~600 shared buffers for the 8-pack fleet."""
    rows = await conn.fetch(
        """SELECT b.address, s.ts_ms
             FROM batteries b
             JOIN LATERAL (
                SELECT s.ts_ms FROM samples s
                WHERE s.address = b.address AND s.link_event IS NULL
                  AND s.ts >= to_timestamp($1::double precision / 1000.0)
                  AND s.current_a < $2
                ORDER BY s.ts DESC
                LIMIT 1
             ) s ON true""",
        since_ms, -abs(eps_a),
    )
    return {r["address"]: int(r["ts_ms"]) for r in rows}


GPS_SCRUB_CHUNK_MS = 86_400_000  # one day of one pack per UPDATE

_SCRUB_CHUNK = """
UPDATE samples SET lat = NULL, lon = NULL, gps_accuracy_m = NULL
 WHERE address = $1
   AND ts >= to_timestamp($2::double precision / 1000.0)
   AND ts < to_timestamp($3::double precision / 1000.0)
   AND (lat IS NOT NULL OR lon IS NOT NULL OR gps_accuracy_m IS NOT NULL)
"""


async def scrub_expired_gps(conn, retention_days: int, now_ms: int | None = None) -> int:
    """GPS retention scrub (SEC-12): NULL out the location columns on samples older than
    the retention window. Telemetry rows are NEVER deleted — the battery history is kept
    forever; only lat/lon/gps_accuracy_m are cleared. Returns the number of rows scrubbed.

    retention_days <= 0 means retention is disabled (keep GPS forever) — no-op.

    SRV-22: walks only [watermark, cutoff) (gps_scrub_state), per pack on the (address, ts)
    key, one GPS_SCRUB_CHUNK_MS per statement. The daily pass costs one day of rows, and a
    retention change becomes many small transactions instead of one giant UPDATE. The mark
    moves only after every pack is done, so an interrupted pass redoes its window (the
    IS NOT NULL guard keeps that idempotent)."""
    if retention_days <= 0:
        return 0
    now_ms = int(time.time() * 1000) if now_ms is None else now_ms
    cutoff = now_ms - retention_days * 86_400_000
    mark = await conn.fetchval("SELECT scrubbed_before_ms FROM gps_scrub_state WHERE id = 1")
    if mark is not None and mark >= cutoff:
        return 0
    # The scrub can run before the maintenance backfill; an address without a registry
    # row would be skipped and then fall behind the mark for good.
    await register_orphan_addresses(conn)
    total = 0
    for row in await conn.fetch("SELECT address FROM batteries ORDER BY address"):
        first = await conn.fetchval(
            "SELECT ts_ms FROM samples WHERE address = $1 ORDER BY address, ts LIMIT 1",
            row["address"])
        if first is None:
            continue
        lo = max(int(first), int(mark) if mark is not None else 0)
        while lo < cutoff:
            hi = min(lo + GPS_SCRUB_CHUNK_MS, cutoff)
            status = await conn.execute(_SCRUB_CHUNK, row["address"], lo, hi,
                                        timeout=MAINTENANCE_TIMEOUT_S)
            total += int(status.rsplit(" ", 1)[-1])  # asyncpg status tag, e.g. "UPDATE 3"
            lo = hi
    await conn.execute(
        """INSERT INTO gps_scrub_state (id, scrubbed_before_ms) VALUES (1, $1)
           ON CONFLICT (id) DO UPDATE SET scrubbed_before_ms =
             GREATEST(gps_scrub_state.scrubbed_before_ms, EXCLUDED.scrubbed_before_ms)""",
        cutoff)
    return total


# SRV-11 bounds for /web/samples: cap the caller-chosen range at 7 days (a wider
# request gets its start clamped up to end-7d) and hard-LIMIT the row count so an
# admin typo can't materialize millions of partition rows in one response.
# 20k full-width rows is already ~8 h of one pack at the 1.5 s stage rate and keeps the
# single-worker event loop responsive (100k rows serialized for seconds, starving
# ingest/WS/share); no WebUI consumer needs more (nothing in web/src calls /web/samples).
SAMPLES_MAX_RANGE_MS = 7 * 24 * 3600 * 1000
SAMPLES_MAX_ROWS = 20_000


async def samples_range(conn, address: str, from_ms: int, to_ms: int,
                        limit: int = SAMPLES_MAX_ROWS) -> list[dict]:
    from_ms = max(from_ms, to_ms - SAMPLES_MAX_RANGE_MS)
    a = datetime.fromtimestamp(from_ms / 1000, tz=timezone.utc)
    b = datetime.fromtimestamp(to_ms / 1000, tz=timezone.utc)
    rows = await conn.fetch(
        "SELECT * FROM samples WHERE address=$1 AND ts>=$2 AND ts<=$3 ORDER BY ts LIMIT $4",
        address, a, b, limit,
    )
    return [dict(r) for r in rows]


async def create_enrollment_code(conn, code_hash, created_by, expires_at) -> None:
    await conn.execute(
        "INSERT INTO enrollment_codes (code_hash, created_by, expires_at) VALUES ($1,$2,$3)",
        code_hash, created_by, expires_at)


async def claim_code(conn, code_hash, device_id, now):
    return await conn.fetchrow(
        """UPDATE enrollment_codes SET used_at=$2, device_id=$3
           WHERE code_hash=$1 AND used_at IS NULL AND expires_at > $2
           RETURNING code_hash""",
        code_hash, now, device_id)


async def create_device(conn, install_uuid, public_key_spki: bytes, label) -> str | None:
    """Insert a new device, or re-key an existing NON-revoked one (legit re-enroll of the
    same phone). Revocation is durable (T2.4/SRV-7): the DO UPDATE's WHERE guard makes the
    upsert a no-op for a revoked install_uuid — nothing is written, the key is untouched,
    and None is returned so the caller can refuse the enrollment."""
    return await conn.fetchval(
        """INSERT INTO devices (install_uuid, public_key_spki, label) VALUES ($1,$2,$3)
           ON CONFLICT (install_uuid) DO UPDATE SET public_key_spki=EXCLUDED.public_key_spki,
             label=EXCLUDED.label
           WHERE devices.revoked = false
           RETURNING id""",
        install_uuid, public_key_spki, label)


async def get_device(conn, device_id):
    return await conn.fetchrow("SELECT * FROM devices WHERE id=$1", device_id)


async def list_devices(conn) -> list[dict]:
    rows = await conn.fetch(
        "SELECT id, install_uuid, label, created_at, last_seen_at, revoked, user_agent "
        "FROM devices ORDER BY created_at")
    return [dict(r) for r in rows]


async def touch_device(conn, device_id: str, user_agent: str | None) -> None:
    """A live upload stored telemetry: last_seen_at (the deadman's ingest signal, see
    routers/api_device.py) and the app build that sent it (DATA-28). A request without a
    User-Agent keeps the previous value."""
    await conn.execute(
        "UPDATE devices SET last_seen_at = now(), user_agent = COALESCE($2, user_agent) "
        "WHERE id = $1", device_id, user_agent)


async def store_phone_power(conn, device_id: str, level: int, plugged: int,
                            charge_mah: int | None, fault: bool,
                            fault_since_ms: int | None, at_ms: int) -> None:
    """The phone's latest charger snapshot. phone_status_at is server time. The fault
    start is server now() minus the fault's age, where the age is at_ms - fault_since_ms:
    both are readings of the same phone clock, so their difference does not depend on any
    phone-vs-server clock skew. The age is floored at zero, so the start is never in the
    future, and it is kept only while the fault is set."""
    await conn.execute(
        "UPDATE devices SET phone_level = $2, phone_plugged = $3, phone_charge_mah = $4, "
        "phone_fault = $5, phone_status_at = now(), "
        "phone_fault_since = CASE WHEN $5 AND $6::bigint IS NOT NULL "
        "THEN now() - make_interval(secs => (GREATEST(0, $7::bigint - $6::bigint) / 1000.0)::float8) "
        "END WHERE id = $1",
        device_id, level, plugged, charge_mah, fault, fault_since_ms, at_ms)


async def record_user_agent(conn, device_id: str, user_agent: str) -> None:
    """The app build behind an upload that is not live telemetry (a config push);
    last_seen_at is left alone."""
    await conn.execute("UPDATE devices SET user_agent = $2 WHERE id = $1", device_id, user_agent)


async def revoke_device(conn, device_id) -> None:
    await conn.execute("UPDATE devices SET revoked=true WHERE id=$1", device_id)


async def restore_device(conn, device_id) -> bool:
    """Undo a revoke. Only the flag changes; the device's key is untouched, so its phone
    works again without re-enrolling. False when no such device exists."""
    row = await conn.fetchrow(
        "UPDATE devices SET revoked=false WHERE id=$1 RETURNING id", device_id)
    return row is not None


async def delete_device_row(conn, device_id) -> bool:
    """Hard-delete the device row only; samples keep their device_id. CLI use only.

    Enrollment codes that the device claimed are kept; they are first detached from it
    (device_id set to NULL) in the same transaction as the delete."""
    async with conn.transaction():
        await conn.execute(
            "UPDATE enrollment_codes SET device_id = NULL WHERE device_id = $1", device_id)
        row = await conn.fetchrow("DELETE FROM devices WHERE id=$1 RETURNING id", device_id)
    return row is not None


HISTORY_BUCKET_MS = ROLLUP_BUCKET_MS  # 30-minute buckets — history buckets ARE rollup buckets

# SRV-16: fleet-wide windows. samples' only index is the (address, ts, ...) key and PG16
# has no skip scan, so a window filtered on ts alone seq-scans the WHOLE month-to-date
# partition however small the window (measured at month end: a 15 h share trail read 81 k
# buffers / 437 ms). Driving each read per pack from the small batteries registry makes it
# one (address, ts) range scan per pack (5 k buffers / 35 ms). Completeness rests on the
# registry invariant (insert_samples). tests/test_query_plans.py pins the cost. A LATERAL
# subquery with its own GROUP BY stays correlated by construction; one without needs the
# OFFSET 0 fence (see _GPS_TRACK_ALL). ts predicates only (SRV-28): ts is ts_ms at ms
# precision, so it alone prunes partitions and keeps the planner's estimates honest.
_HISTORY_RAW = """
SELECT b.address, h.bucket_ms, h.soc
  FROM batteries b
  CROSS JOIN LATERAL (
    SELECT (s.ts_ms / $2) * $2 AS bucket_ms, avg(s.soc)::real AS soc
      FROM samples s
     WHERE s.address = b.address
       AND s.ts >= to_timestamp($1::double precision / 1000.0)
       AND s.link_event IS NULL AND s.soc IS NOT NULL
     GROUP BY 1
  ) h
 ORDER BY b.address, h.bucket_ms
"""

# SRV-14 routed variant: rollup rows for the fully-rolled middle [$2, $3), raw for the
# partial head bucket [$1, $2) (the window start is rarely bucket-aligned; raw keeps the
# pure-raw partial-bucket semantics) and for the live tail [$3, now). The three parts
# are disjoint, so summing sums/counts per bucket reproduces avg(soc) exactly.
# soc_n > 0 mirrors the raw soc IS NOT NULL filter: a bucket whose every soc was NULL
# yields no row, same as raw. All three parts are read per pack (the rollup part through
# samples_rollup's (address, bucket_ms) key, SRV-27).
_HISTORY_ROUTED = """
SELECT b.address, p.bucket_ms, (sum(p.soc_sum) / nullif(sum(p.soc_n), 0))::real AS soc
  FROM batteries b
  CROSS JOIN LATERAL (
    SELECT (s.ts_ms / $4) * $4 AS bucket_ms,
           sum(s.soc::float8) AS soc_sum, count(s.soc)::bigint AS soc_n
      FROM samples s
     WHERE s.address = b.address
       AND s.ts >= to_timestamp($1::double precision / 1000.0)
       AND s.ts < to_timestamp($2::double precision / 1000.0)
       AND s.link_event IS NULL AND s.soc IS NOT NULL
     GROUP BY 1
    UNION ALL
    SELECT r.bucket_ms, r.soc_sum, r.soc_n::bigint
      FROM samples_rollup r
     WHERE r.address = b.address AND r.bucket_ms >= $2 AND r.bucket_ms < $3 AND r.soc_n > 0
    UNION ALL
    SELECT (s.ts_ms / $4) * $4, sum(s.soc::float8), count(s.soc)::bigint
      FROM samples s
     WHERE s.address = b.address
       AND s.ts >= to_timestamp($3::double precision / 1000.0)
       AND s.link_event IS NULL AND s.soc IS NOT NULL
     GROUP BY 1
  ) p
 GROUP BY b.address, p.bucket_ms
 ORDER BY b.address, p.bucket_ms
"""


async def history_series(conn, since_ms: int) -> list[dict]:
    """Per-pack 30-minute-bucketed average SOC since since_ms (real telemetry only).

    Returns flat rows {address, bucket_ms, soc} ordered by address, bucket_ms — the
    route groups them into one series per pack. Bounded by the window, not row-capped.

    Buckets strictly below the rollup high-water mark are served from samples_rollup
    (SRV-14, ~48 rows/pack/day); the partial head bucket and the live tail come from
    raw, so results are identical to the pure-raw computation (see tests/test_rollup.py).

    Every part is read per pack from the batteries registry (SRV-16); see _HISTORY_RAW."""
    hw = await get_high_water_ms(conn)
    b = HISTORY_BUCKET_MS
    ru_lo = -(-since_ms // b) * b  # first FULL bucket at/after since_ms
    if hw <= ru_lo:
        rows = await conn.fetch(_HISTORY_RAW, since_ms, b)
    else:
        rows = await conn.fetch(_HISTORY_ROUTED, since_ms, ru_lo, hw, b)
    return [dict(r) for r in rows]


# 1-minute buckets of one pack's charging rows since $2. Served by the partial covering
# index samples_charging_idx (schema.sql): keep this WHERE implying its predicate
# (current_a > 0.1 AND link_event IS NULL) and the select list inside its columns
# (ts_ms, soc, temp_c), or the lookup falls back to reading whole partitions.
_CHARGE_SESSION_BUCKETS = """
SELECT (ts_ms / 60000) * 60000 AS bucket_ms,
       avg(soc)::real AS soc, max(temp_c)::real AS temp_max
  FROM samples
 WHERE address = $1
   AND ts >= to_timestamp($2::double precision / 1000.0)
   AND link_event IS NULL AND current_a > 0.1
 GROUP BY bucket_ms ORDER BY bucket_ms
"""


async def charge_session_buckets(conn, address: str, since_ms: int) -> list[dict]:
    """1-minute buckets of charging-only rows (current_a > 0.1) since since_ms.

    Deliberately NOT routed through samples_rollup (SRV-14): session detection needs
    1-minute granularity (the CC->CV shape and cv_tail_min), which 30-min sums can't
    reconstruct, and the rollup doesn't segregate charging rows anyway. The ts predicate
    alone prunes partitions (ts is ts_ms at ms precision)."""
    rows = await conn.fetch(_CHARGE_SESSION_BUCKETS, address, since_ms)
    return [dict(r) for r in rows]


def trend_bucket_ms(span_ms: int) -> int:
    """Adaptive bucket size for /web/trends, coarsened as the requested span grows so a
    multi-month range doesn't return an unbounded number of points."""
    D = 86_400_000
    if span_ms <= 2 * D:
        return 1_800_000       # 30 min
    if span_ms <= 14 * D:
        return 21_600_000      # 6 h
    if span_ms <= 92 * D:
        return 86_400_000      # 1 day
    return 604_800_000         # 7 days


_TREND_RAW = """
SELECT (ts_ms / $4) * $4 AS bucket_ms,
       avg(soh)::real AS soh,
       avg((cell_max_v - cell_min_v) * 1000)::real AS cell_spread_mv,
       avg(temp_c)::real AS temp_avg, min(temp_c)::real AS temp_min, max(temp_c)::real AS temp_max
  FROM samples
 WHERE address = $1
   AND ts >= to_timestamp($2::double precision / 1000.0)
   AND ts < to_timestamp($3::double precision / 1000.0)
   AND link_event IS NULL
 GROUP BY bucket_ms ORDER BY bucket_ms
"""

# SRV-14 routed variant: 30-min rollup rows for the fully-rolled middle [$3, $4)
# re-aggregated into the request's coarser bucket $6 (sums+counts make that exact),
# raw for the partial head [$2, $3) and tail [$4, $5). A trend bucket straddling a
# boundary is reassembled from both sides: the parts are disjoint over samples, so
# summing per-metric sums/counts per trend bucket reproduces the raw avg()s.
# Raw-part expressions mirror _TREND_RAW verbatim (float4 subtraction first, float8
# accumulation — what avg(float4) does internally); soh sums stay integer-exact and
# the outer ::numeric division matches avg(int)'s numeric result.
_TREND_ROUTED = """
WITH parts AS (
  SELECT (ts_ms / $6) * $6 AS bucket_ms,
         sum(soh)::bigint AS soh_sum, count(soh)::bigint AS soh_n,
         sum(((cell_max_v - cell_min_v) * 1000)::float8) AS spread_sum,
         count(cell_max_v - cell_min_v)::bigint AS spread_n,
         sum(temp_c::float8) AS temp_sum, count(temp_c)::bigint AS temp_n,
         min(temp_c) AS temp_min, max(temp_c) AS temp_max
    FROM samples
   WHERE address = $1
     AND ts >= to_timestamp($2::double precision / 1000.0)
     AND ts < to_timestamp($3::double precision / 1000.0)
     AND link_event IS NULL
   GROUP BY bucket_ms
  UNION ALL
  SELECT (bucket_ms / $6) * $6, soh_sum, soh_n::bigint, spread_sum, spread_n::bigint,
         temp_sum, temp_n::bigint, temp_min, temp_max
    FROM samples_rollup
   WHERE address = $1 AND bucket_ms >= $3 AND bucket_ms < $4
  UNION ALL
  SELECT (ts_ms / $6) * $6 AS bucket_ms,
         sum(soh)::bigint, count(soh)::bigint,
         sum(((cell_max_v - cell_min_v) * 1000)::float8),
         count(cell_max_v - cell_min_v)::bigint,
         sum(temp_c::float8), count(temp_c)::bigint,
         min(temp_c), max(temp_c)
    FROM samples
   WHERE address = $1
     AND ts >= to_timestamp($4::double precision / 1000.0)
     AND ts < to_timestamp($5::double precision / 1000.0)
     AND link_event IS NULL
   GROUP BY bucket_ms
)
SELECT bucket_ms,
       (sum(soh_sum)::numeric / nullif(sum(soh_n), 0))::real AS soh,
       (sum(spread_sum) / nullif(sum(spread_n), 0))::real AS cell_spread_mv,
       (sum(temp_sum) / nullif(sum(temp_n), 0))::real AS temp_avg,
       min(temp_min)::real AS temp_min, max(temp_max)::real AS temp_max
  FROM parts GROUP BY bucket_ms ORDER BY bucket_ms
"""


async def trend_series(conn, address: str, from_ms: int, to_ms: int, bucket_ms: int) -> list[dict]:
    """Per-pack bucketed SOH / cell-spread / temperature trend for /web/trends.
    ts predicates only: they prune partitions exactly (SRV-28).

    Routed through samples_rollup (SRV-14) whenever the requested bucket is a multiple
    of 30 min — every size trend_bucket_ms returns (30 min / 6 h / 1 d / 7 d) qualifies,
    so the guard only matters for hypothetical future callers. Buckets below the
    high-water mark come from the rollup, the partial head/tail from raw; results are
    identical to pure raw (see tests/test_rollup.py)."""
    if bucket_ms % ROLLUP_BUCKET_MS == 0:
        hw = await get_high_water_ms(conn)
        rb = ROLLUP_BUCKET_MS
        ru_lo = -(-from_ms // rb) * rb            # first FULL 30-min bucket in-window
        ru_hi = min(hw, (to_ms // rb) * rb)       # last FULL rolled bucket before to_ms
        if ru_hi > ru_lo:
            rows = await conn.fetch(_TREND_ROUTED, address, from_ms, ru_lo, ru_hi,
                                    to_ms, bucket_ms)
            return [dict(r) for r in rows]
    rows = await conn.fetch(_TREND_RAW, address, from_ms, to_ms, bucket_ms)
    return [dict(r) for r in rows]


async def track_series(conn, address: str, from_ms: int, to_ms: int) -> list[dict]:
    """15-second buckets of GPS-carrying real telemetry (lat/lon present) with discharge context
    and the bucket's mean accuracy radius (`acc`) — the Journey map weights fixes by it.
    Coarse fixes (accuracy radius > GPS_ACCURACY_MAX_M) are gated out; NULL accuracy passes.
    ts predicates only: they prune partitions exactly (SRV-28)."""
    rows = await conn.fetch(
        """SELECT (ts_ms / 15000) * 15000 AS bucket_ms,
                  avg(lat)::double precision AS lat, avg(lon)::double precision AS lon,
                  avg(power_w)::real AS power_w, avg(current_a)::real AS current_a, avg(soc)::real AS soc,
                  avg(gps_accuracy_m)::real AS acc
             FROM samples
            WHERE address = $1
              AND ts >= to_timestamp($2::double precision / 1000.0)
              AND ts < to_timestamp($3::double precision / 1000.0)
              AND link_event IS NULL AND lat IS NOT NULL AND lon IS NOT NULL
              AND (gps_accuracy_m IS NULL OR gps_accuracy_m <= $4)
            GROUP BY bucket_ms ORDER BY bucket_ms""",
        address, from_ms, to_ms, GPS_ACCURACY_MAX_M,
    )
    return [dict(r) for r in rows]


async def first_sample_ms(conn, address: str) -> int | None:
    """Earliest real-telemetry timestamp for a pack, used by /web/trends to bound the
    selectable history range on the client. Written as an ORDER BY address, ts LIMIT 1
    lookup (a forward descent of the samples PK's (address, ts) prefix, SRV-15) instead
    of min(ts_ms), which would seq-scan every partition."""
    return await conn.fetchval(
        """SELECT ts_ms FROM samples WHERE address = $1 AND link_event IS NULL
           ORDER BY address ASC, ts ASC LIMIT 1""", address)


async def get_notes(conn) -> list[dict]:
    rows = await conn.fetch("SELECT base_id, body, updated_at_ms FROM web_notes ORDER BY base_id")
    return [dict(r) for r in rows]


async def upsert_note(conn, base_id: str, body: str, updated_at_ms: int) -> None:
    await conn.execute(
        """INSERT INTO web_notes (base_id, body, updated_at_ms) VALUES ($1, $2, $3)
           ON CONFLICT (base_id) DO UPDATE SET body = EXCLUDED.body, updated_at_ms = EXCLUDED.updated_at_ms""",
        base_id, body, updated_at_ms)


async def create_location_share(conn, token_hash: str, name: str, created_by: str,
                                created_at_ms: int, expires_at_ms: int) -> int:
    row = await conn.fetchrow(
        """INSERT INTO location_shares (token_hash, name, created_by, created_at, expires_at)
           VALUES ($1, $2, $3, $4, $5) RETURNING id""",
        token_hash, name, created_by, created_at_ms, expires_at_ms)
    return int(row["id"])


async def get_location_share(conn, token_hash: str) -> dict | None:
    row = await conn.fetchrow(
        """SELECT id, name, created_at, expires_at, revoked_at
             FROM location_shares WHERE token_hash = $1""", token_hash)
    return dict(row) if row else None


async def touch_location_share(conn, share_id: int, now_ms: int) -> None:
    await conn.execute(
        """UPDATE location_shares
              SET last_access_ms = $2, access_count = access_count + 1
            WHERE id = $1""", share_id, now_ms)


async def list_location_shares(conn, now_ms: int, keep_ended_ms: int) -> list[dict]:
    """Active shares plus anything that ended (revoked or expired) within keep_ended_ms.
    end-of-life = revoked_at when revoked, else expires_at — COALESCE covers both."""
    rows = await conn.fetch(
        """SELECT id, name, created_at, expires_at, revoked_at, last_access_ms, access_count
             FROM location_shares
            WHERE COALESCE(revoked_at, expires_at) > $1::bigint - $2::bigint
            ORDER BY created_at DESC""", now_ms, keep_ended_ms)
    return [dict(r) for r in rows]


async def revoke_location_share(conn, share_id: int, now_ms: int) -> None:
    await conn.execute(
        "UPDATE location_shares SET revoked_at = $2 WHERE id = $1 AND revoked_at IS NULL",
        share_id, now_ms)


# Fleet-wide GPS buckets for the public share trail. The inner select has no GROUP BY, so
# without the OFFSET 0 fence the planner de-correlates the LATERAL straight back into the
# month-wide scan (measured: 450 ms vs 35 ms). Keep the fence.
_GPS_TRACK_ALL = """
SELECT (s.ts_ms / 15000) * 15000 AS bucket_ms,
       avg(s.lat)::double precision AS lat, avg(s.lon)::double precision AS lon,
       avg(s.power_w)::real AS power_w, avg(s.current_a)::real AS current_a
  FROM batteries b
  CROSS JOIN LATERAL (
    SELECT s.ts_ms, s.lat, s.lon, s.power_w, s.current_a
      FROM samples s
     WHERE s.address = b.address
       AND s.ts >= to_timestamp($1::double precision / 1000.0)
       AND s.ts < to_timestamp($2::double precision / 1000.0)
       AND s.link_event IS NULL AND s.lat IS NOT NULL AND s.lon IS NOT NULL
       AND (s.gps_accuracy_m IS NULL OR s.gps_accuracy_m <= $3)
    OFFSET 0
  ) s
 GROUP BY 1 ORDER BY 1
"""


async def gps_track_all(conn, from_ms: int, to_ms: int) -> list[dict]:
    """15-second buckets of GPS fixes across the whole fleet. Feeds the public
    location-share guest page: coordinates plus per-bucket discharge context
    (power/current — the 2026-07-14 trail-detail relaxation) and deliberately
    nothing else (no SOC, voltage, temperature, or cells). Read per pack (SRV-16)."""
    rows = await conn.fetch(_GPS_TRACK_ALL, from_ms, to_ms, GPS_ACCURACY_MAX_M)
    return [dict(r) for r in rows]


async def latest_gps_fix(conn, since_ms: int, to_ms: int) -> dict | None:
    """Newest accuracy-gated GPS fix across the fleet in [since_ms, to_ms), as
    {ts_ms, lat, lon}, or None. Feeds the share feed's `last` marker when today's trail
    is empty (C5/WEB-20: GNSS is held off overnight).

    Driven from the small `batteries` registry with a LATERAL `ORDER BY ts DESC LIMIT 1`
    per pack, the same shape as recent_discharge_by_address. Each pack is one bounded
    backward walk of the PK's (address, ts) prefix, never a fleet-wide window scan of
    the month-to-date partition (SRV-16). Only `ts` predicates, which prune partitions
    exactly: ts is ts_ms at ms precision (SRV-28). Measured on a 3.79 M-row month with
    GNSS off for 11 h: 8x Index Scan Backward, 24 ms."""
    row = await conn.fetchrow(
        """SELECT s.ts_ms, s.lat, s.lon
             FROM batteries b
             JOIN LATERAL (
                SELECT s.ts_ms, s.lat, s.lon FROM samples s
                 WHERE s.address = b.address
                   AND s.ts >= to_timestamp($1::double precision / 1000.0)
                   AND s.ts < to_timestamp($2::double precision / 1000.0)
                   AND s.link_event IS NULL AND s.lat IS NOT NULL AND s.lon IS NOT NULL
                   AND (s.gps_accuracy_m IS NULL OR s.gps_accuracy_m <= $3)
                 ORDER BY s.ts DESC
                 LIMIT 1
             ) s ON true
            ORDER BY s.ts_ms DESC
            LIMIT 1""",
        since_ms, to_ms, GPS_ACCURACY_MAX_M,
    )
    return dict(row) if row else None


# ---- read-only API keys (desktop widgets; see app/auth/api_key.py) ----

async def get_api_key(conn, key_hash: str):
    """Look the key up BY HASH — never by comparing the secret itself."""
    return await conn.fetchrow(
        "SELECT id, name, revoked_at FROM api_keys WHERE key_hash = $1", key_hash)


async def touch_api_key(conn, key_id) -> None:
    await conn.execute(
        "UPDATE api_keys SET last_used_at = now() WHERE id = $1", key_id)


async def create_api_key(conn, name: str, key_hash: str) -> str:
    row = await conn.fetchrow(
        "INSERT INTO api_keys (name, key_hash) VALUES ($1, $2) RETURNING id",
        name, key_hash)
    return str(row["id"])


async def list_api_keys(conn) -> list[dict]:
    rows = await conn.fetch(
        """SELECT id, name, created_at, last_used_at, revoked_at
           FROM api_keys ORDER BY created_at""")
    return [dict(r) for r in rows]


async def revoke_api_key(conn, key_id) -> bool:
    row = await conn.fetchrow(
        """UPDATE api_keys SET revoked_at = now()
           WHERE id = $1 AND revoked_at IS NULL RETURNING id""", key_id)
    return row is not None
