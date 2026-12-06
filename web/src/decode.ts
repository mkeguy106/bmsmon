// WEB-4: hand-rolled runtime decoders for the two untrusted entry points (WS
// frames, REST responses). No schema library — the app stays zero-framework.
// Decoders coerce nothing: they validate the identity fields, whitelist known
// keys (unknown keys — including the WS "type" tag — are dropped), and
// tolerate null/undefined optionals. Garbage returns null (with a
// console.warn) so callers can drop a frame or throw without crashing.
import type { FleetItem, Sample } from "./types";
import { applyEstimate } from "./estimate";
import type { TempConfig } from "./temp";
import type { RangeConfigRow } from "./range";
import type { HistSeries } from "./v2/history";
import type { TrendSeries, ChargeSession, NoteRow } from "./v2/trends";
import type { Track } from "./v2/track";

// Explicit whitelists mirroring types.ts / temp.ts — when a field the UI reads
// is added there, add it here too or the decoder will strip it.
const SAMPLE_KEYS = [
  "address", "ts_ms", "state", "soc", "current_a", "power_w", "voltage_v",
  "temp_c", "soh", "cycles", "full_charge_ah", "remaining_ah", "regen", "link_event",
  "lat", "lon", "gps_accuracy_m", "eta_full_min",
  "cell_min_v", "cell_max_v", "mosfet_temp_c", "cells",
  "est_soc", "est_remaining_ah", "est_source", "recharge_by_ms",
] as const;
const FLEET_KEYS = [...SAMPLE_KEYS, "alias", "group_id"] as const;
// WEB-6: envelope fields are optional (older rows/servers omit them) and may
// be null — validated as optional numerics, never required.
const TEMP_ENVELOPE_KEYS = [
  "cutoff_cold_c", "cutoff_hot_c", "charge_lock_cold_c", "charge_lock_hot_c",
  "charge_resume_cold_c",
] as const;
const TEMP_CONFIG_KEYS = [
  "device_id", "profile_id", "cold_caution_c", "hot_caution_c",
  "cold_crit_c", "hot_crit_c", "unit", "updated_at_ms", "received_at",
  ...TEMP_ENVELOPE_KEYS,
] as const;

const isObj = (x: unknown): x is Record<string, unknown> =>
  typeof x === "object" && x !== null;

const pick = <T>(x: Record<string, unknown>, keys: readonly string[]): T => {
  const out: Record<string, unknown> = {};
  for (const k of keys) if (k in x) out[k] = x[k];
  return out as unknown as T;
};

const warn = (what: string, x: unknown): null => {
  console.warn(`bmsmon: dropping malformed ${what}`, x);
  return null;
};

const hasIdentity = (x: unknown): x is Record<string, unknown> =>
  isObj(x) && typeof x.address === "string" && Number.isFinite(x.ts_ms);

// A malformed `cells` (not an array, empty, or containing a non-finite/null
// entry) is dropped entirely so callers fall back to cell_min_v/cell_max_v
// rather than rendering garbage.
const normCells = <T extends { cells?: unknown }>(s: T): T => {
  const c = s.cells;
  if (!(Array.isArray(c) && c.length > 0 && c.every((x) => typeof x === "number" && Number.isFinite(x)))) {
    if ("cells" in (s as object)) delete (s as { cells?: unknown }).cells;
  }
  return s;
};

// A recharge-by time that is not a positive finite number reads as none. The key is always
// set, so a sample without one (the pack's base became the daily driver) clears the stored date.
const normRechargeBy = <T extends { recharge_by_ms?: unknown }>(s: T): T => {
  const v = s.recharge_by_ms;
  (s as { recharge_by_ms?: number | null }).recharge_by_ms =
    typeof v === "number" && Number.isFinite(v) && v > 0 ? v : null;
  return s;
};

/** A sample is only usable with a string address and a finite ts_ms. */
export function decodeSample(x: unknown): Sample | null {
  if (!hasIdentity(x)) return warn("sample", x);
  return applyEstimate(normRechargeBy(normCells(pick<Sample>(x, SAMPLE_KEYS))));
}

/** Snapshot items additionally carry alias/group_id meta. */
export function decodeFleetItem(x: unknown): FleetItem | null {
  if (!hasIdentity(x)) return warn("fleet item", x);
  return applyEstimate(normRechargeBy(normCells(pick<FleetItem>(x, FLEET_KEYS))));
}

/** null when the snapshot itself is malformed; individually bad items are dropped. */
export function decodeSnapshot(x: unknown): FleetItem[] | null {
  if (!Array.isArray(x)) return warn("snapshot", x);
  const out: FleetItem[] = [];
  for (const item of x) {
    const d = decodeFleetItem(item);
    if (d) out.push(d);
  }
  return out;
}

const optionalNum = (v: unknown): boolean => v == null || Number.isFinite(v);

const validTempConfig = (x: unknown): x is Record<string, unknown> =>
  isObj(x) &&
  typeof x.device_id === "string" && typeof x.profile_id === "string" &&
  Number.isFinite(x.cold_caution_c) && Number.isFinite(x.hot_caution_c) &&
  Number.isFinite(x.cold_crit_c) && Number.isFinite(x.hot_crit_c) &&
  typeof x.unit === "string" && Number.isFinite(x.updated_at_ms) &&
  TEMP_ENVELOPE_KEYS.every((k) => optionalNum(x[k]));

/**
 * Strict: any malformed config invalidates the whole response — the caller
 * throws and the UI keeps its last-known config (better than silently showing
 * Redodo defaults because a bad config row got dropped).
 */
export function decodeTempConfigs(x: unknown): TempConfig[] | null {
  if (!Array.isArray(x) || !x.every(validTempConfig)) return warn("temp-config", x);
  return x.map((c) => pick<TempConfig>(c, TEMP_CONFIG_KEYS));
}

const RANGE_CONFIG_KEYS = [
  "device_id", "address", "wh_per_day_lo", "wh_per_day_hi", "active_w_lo", "active_w_hi",
  "wh_per_mile_lo", "wh_per_mile_hi", "learned_days", "updated_at_ms",
] as const;

const validRangeConfig = (x: unknown): x is Record<string, unknown> =>
  isObj(x) && typeof x.device_id === "string" && typeof x.address === "string" &&
  Number.isFinite(x.wh_per_day_lo) && Number.isFinite(x.wh_per_day_hi) &&
  Number.isFinite(x.active_w_lo) && Number.isFinite(x.active_w_hi) &&
  Number.isFinite(x.wh_per_mile_lo) && Number.isFinite(x.wh_per_mile_hi) &&
  Number.isFinite(x.updated_at_ms) &&
  (x.learned_days == null || Number.isFinite(x.learned_days));

/** Strict like decodeTempConfigs: any malformed row invalidates the response. */
export function decodeRangeConfigs(x: unknown): RangeConfigRow[] | null {
  if (!Array.isArray(x) || !x.every(validRangeConfig)) return warn("range-config", x);
  return x.map((c) => {
    const row = pick<RangeConfigRow>(c, RANGE_CONFIG_KEYS);
    return { ...row, learned_days: row.learned_days ?? 0 };
  });
}

/** null when the response itself is malformed; individually bad points are dropped. */
export function decodeHistory(x: unknown): HistSeries[] | null {
  if (!Array.isArray(x)) return warn("history", x);
  const out: HistSeries[] = [];
  for (const s of x) {
    if (!isObj(s) || typeof s.address !== "string" || !Array.isArray(s.points)) continue;
    const points = s.points.filter(
      (p): p is { t: number; soc: number } =>
        isObj(p) && Number.isFinite(p.t) && Number.isFinite(p.soc),
    );
    out.push({ address: s.address, points });
  }
  return out;
}

// WEB-8: nullable per-bucket trend metrics — null means "no samples in this
// bucket" (a real, expected gap), while a non-finite/non-null value is
// malformed and drops the whole point (undefined sentinel below).
const numOrNull = (v: unknown): number | null | undefined =>
  v == null ? null : (Number.isFinite(v) ? (v as number) : undefined);

/** null when the series itself is malformed; individually bad points are dropped. */
export function decodeTrends(x: unknown): TrendSeries | null {
  if (!isObj(x) || typeof x.address !== "string" || !Number.isFinite(x.bucket_ms) || !Array.isArray(x.points))
    return warn("trends", x);
  const first_ms = x.first_ms == null ? null : (Number.isFinite(x.first_ms) ? (x.first_ms as number) : null);
  const points = [];
  for (const p of x.points) {
    if (!isObj(p) || !Number.isFinite(p.t)) continue;
    const soh = numOrNull(p.soh), csm = numOrNull(p.cell_spread_mv),
      ta = numOrNull(p.temp_avg), tmn = numOrNull(p.temp_min), tmx = numOrNull(p.temp_max);
    if ([soh, csm, ta, tmn, tmx].some((v) => v === undefined)) continue;
    points.push({ t: p.t as number, soh, cell_spread_mv: csm, temp_avg: ta, temp_min: tmn, temp_max: tmx } as TrendSeries["points"][number]);
  }
  return { address: x.address, bucket_ms: x.bucket_ms as number, first_ms, points };
}

/** Tolerant like decodeHistory: individually malformed sessions are dropped, not fatal. */
export function decodeChargeSessions(x: unknown): ChargeSession[] | null {
  if (!Array.isArray(x)) return warn("charge-sessions", x);
  const out: ChargeSession[] = [];
  for (const s of x) {
    if (!isObj(s) || !Number.isFinite(s.start_ms) || !Number.isFinite(s.end_ms) ||
        !Number.isFinite(s.duration_min) || !Number.isFinite(s.cv_tail_min)) continue;
    out.push({ start_ms: s.start_ms as number, end_ms: s.end_ms as number,
      from_soc: numOrNull(s.from_soc) ?? null, duration_min: s.duration_min as number,
      cv_tail_min: s.cv_tail_min as number, peak_temp_c: numOrNull(s.peak_temp_c) ?? null });
  }
  return out;
}

/** Tolerant: individually malformed notes are dropped, not fatal. */
export function decodeNotes(x: unknown): NoteRow[] | null {
  if (!Array.isArray(x)) return warn("notes", x);
  const out: NoteRow[] = [];
  for (const n of x) {
    if (isObj(n) && typeof n.base_id === "string" && typeof n.body === "string" && Number.isFinite(n.updated_at_ms))
      out.push({ base_id: n.base_id, body: n.body, updated_at_ms: n.updated_at_ms as number });
  }
  return out;
}

/** null when the track itself is malformed; individually bad points (missing t/lat/lon) are dropped. */
export function decodeTrack(x: unknown): Track | null {
  if (!isObj(x) || typeof x.address !== "string" || !Array.isArray(x.points)) return warn("track", x);
  const points: Track["points"] = [];
  for (const p of x.points) {
    if (!isObj(p) || !Number.isFinite(p.t) || !Number.isFinite(p.lat) || !Number.isFinite(p.lon)) continue;
    points.push({ t: p.t as number, lat: p.lat as number, lon: p.lon as number,
      power_w: numOrNull(p.power_w) ?? null, current_a: numOrNull(p.current_a) ?? null,
      soc: numOrNull(p.soc) ?? null, acc: numOrNull(p.acc) ?? null });
  }
  return { address: x.address, points };
}
