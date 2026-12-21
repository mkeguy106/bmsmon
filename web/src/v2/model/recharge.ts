// The Command aside's recharge plan: every pack charging toward full, anchored to the sample
// that carried its ETA (WEB-18). It used to compute "ready by" as now + ETA, so a spare that
// went out of range while charging read as charging live with a ready time that slid
// forward forever. A pack that is not live stays listed, marked last known, because "are my
// spares ready?" is exactly the question asked from away from home.
import type { Base, BasePack } from "../fleet";
import type { FleetItem } from "../../types";
import { isFinishing } from "../../util";

export interface RechargeRow {
  address: string;
  label: string;
  soc: number | null;
  live: boolean;
  /** When the ETA was computed: the sample's own timestamp. */
  tsMs: number;
  etaMin: number;
  /** tsMs + ETA. Never re-anchored to the clock. */
  readyAtMs: number;
}

/** Live packs with an ETA, to the end of the charge (0 = finishing), and packs that went out of
 *  range below 99% with one still ahead; live rows first, then by ready time. */
export function rechargePlan(bases: readonly Base[]): RechargeRow[] {
  const rows: RechargeRow[] = [];
  for (const b of bases) {
    for (const p of b.packs) {
      const eta = p.item.eta_full_min;
      if (eta == null || !Number.isFinite(eta) || eta < 0 || p.item.soc == null) continue;
      if (!p.connected && (eta === 0 || p.item.soc >= 99)) continue;
      rows.push({
        address: p.item.address, label: `Base ${b.id} · ${p.letter}`, soc: p.item.soc,
        live: p.connected, tsMs: p.item.ts_ms, etaMin: eta, readyAtMs: p.item.ts_ms + eta * 60_000,
      });
    }
  }
  return rows.sort((a, b) => (a.live !== b.live ? (a.live ? -1 : 1) : a.readyAtMs - b.readyAtMs));
}

/** "charging": live. "due": last known, its ready time still ahead. "past-due": last known
 *  and the ready time has passed; it has probably finished, but nobody has seen it. */
export type RechargePhase = "charging" | "due" | "past-due";

export function rechargePhase(r: RechargeRow, nowMs: number): RechargePhase {
  if (r.live) return "charging";
  return nowMs < r.readyAtMs ? "due" : "past-due";
}

/** When a live pack with a usable ETA is expected full: its sample's time plus the ETA, never
 *  re-anchored to the clock. Null for a pack that is not reporting (its figure has stopped
 *  counting down) or carries no ETA. A finishing pack (ETA 0) is ready at its own sample. */
export function packReadyAtMs(p: Pick<BasePack, "item" | "connected">): number | null {
  const eta = p.item.eta_full_min;
  if (!p.connected || eta == null || !Number.isFinite(eta) || eta < 0) return null;
  return p.item.ts_ms + eta * 60_000;
}

/** When a charging base is expected full: its slowest live pack, the rule baseView() and the
 *  widget feed (`_eta_full_min`, server/app/routers/api_widget.py) use. Null unless the base's
 *  status is charging. */
export function baseReadyAtMs(base: Base): number | null {
  if (base.status !== "charging") return null;
  let latest: number | null = null;
  for (const p of base.packs) {
    const r = packReadyAtMs(p);
    if (r != null && (latest == null || r > latest)) latest = r;
  }
  return latest;
}

/** "45 min" / "3h 12m" for a minutes-left figure. */
export function fmtLeft(min: number): string {
  const m = Math.max(0, Math.round(min));
  if (m < 60) return `${m} min`;
  return `${Math.floor(m / 60)}h ${String(m % 60).padStart(2, "0")}m`;
}

/** Time left to an anchored ready time: "≈ 3h 12m to full · ready by 6:40 PM", "≈ 3h 12m left"
 *  when [short], "finishing" in the last minute and once it has passed. A page clock ticking
 *  every 30 s runs behind the newest sample, so a finishing pack's ready time can read up to
 *  half a minute ahead: the minute covers it. */
export function chargeLeftText(readyAtMs: number, nowMs: number, short = false): string {
  const min = Math.max(0, (readyAtMs - nowMs) / 60_000);
  if (isFinishing(min)) return "finishing";
  return short ? `≈ ${fmtLeft(min)} left` : `≈ ${fmtLeft(min)} to full · ready by ${clockTime(readyAtMs, nowMs)}`;
}

/** A clock time, with the weekday when it is not today ("Tue 5:00 PM"). */
export function clockTime(ms: number, nowMs: number): string {
  const d = new Date(ms);
  const n = new Date(nowMs);
  const today = d.getFullYear() === n.getFullYear() && d.getMonth() === n.getMonth()
    && d.getDate() === n.getDate();
  return today
    ? d.toLocaleTimeString([], { hour: "numeric", minute: "2-digit" })
    : d.toLocaleString([], { weekday: "short", hour: "numeric", minute: "2-digit" });
}

/** When a parked pack should be recharged, as the phone worked it out; null when it sent none. */
export function packRechargeByMs(item: FleetItem): number | null {
  const v = item.recharge_by_ms;
  return v != null && Number.isFinite(v) && v > 0 ? v : null;
}

/** When a parked base should be recharged: its earlier pack's date, last-known readings
 *  included (a base the phone is away from still needs its charge). The widget feed's rule
 *  (`_recharge_by_ms`, server/app/routers/api_widget.py). Null when no pack carries one: the
 *  daily driver, a charging base, an app that sends none. */
export function baseRechargeByMs(base: Base): number | null {
  let first: number | null = null;
  for (const p of base.packs) {
    const r = packRechargeByMs(p.item);
    if (r != null && (first == null || r < first)) first = r;
  }
  return first;
}

/** Whether the recharge-by time has come. */
export const rechargeDue = (byMs: number, nowMs: number): boolean => byMs <= nowMs;

/** "recharge by Jan 15, 2027", or "recharge now" once the date has come. */
export function rechargeByLabel(byMs: number, nowMs: number, locale?: string, timeZone?: string): string {
  if (rechargeDue(byMs, nowMs)) return "recharge now";
  const date = new Date(byMs).toLocaleDateString(locale, { day: "numeric", month: "short", year: "numeric", timeZone });
  return `recharge by ${date}`;
}
