import type { FleetItem } from "../types";

/** The daily driver until the phone names one (GET /web/bases `daily_driver`). The phone's
 *  follows the chair being driven; read it from `Base.dailyDriver` / `FleetData.dailyDriver`. */
export const DAILY_DRIVER_BASE = "2012";

export const isCharging = (i: FleetItem): boolean => (i.current_a ?? 0) > 0.1;
export const isDischarging = (i: FleetItem): boolean => (i.current_a ?? 0) < -0.1;

/** Cell spread in mV: from the real 4 cells when present, else cell_max_v − cell_min_v, else null. */
export function deltaMv(i: FleetItem): number | null {
  if (i.cells && i.cells.length > 0) return (Math.max(...i.cells) - Math.min(...i.cells)) * 1000;
  if (i.cell_min_v != null && i.cell_max_v != null) return (i.cell_max_v - i.cell_min_v) * 1000;
  return null;
}

export interface BasePack { item: FleetItem; letter: string; connected: boolean }
export type BaseStatus = "in-use" | "charging" | "backup" | "spares" | "offline";
export interface Base {
  id: string; label: string; packs: BasePack[]; status: BaseStatus;
  /** A base the phone's roster lists that has no packs (GET /web/bases): packs is [] and
   *  status "offline". It is shown, but never staged and never counted in a pack figure. */
  empty: boolean;
  /** The phone's daily driver (the chair in use day to day); every other base is parked. */
  dailyDriver: boolean;
}
/** One base of the phone's roster, with or without packs (GET /web/bases). */
export interface RosterBase { id: string; name: string }

/** [prev] itself when [next] holds the same bases in the same order, so a poll that changed
 *  nothing hands consumers the array they already have. */
export function stableRosterBases(prev: RosterBase[], next: RosterBase[]): RosterBase[] {
  const same = prev.length === next.length &&
    prev.every((b, n) => b.id === next[n].id && b.name === next[n].name);
  return same ? prev : next;
}

const LETTERS = ["A", "B", "C", "D"];

function baseStatus(packs: BasePack[]): BaseStatus {
  const live = packs.filter((p) => p.connected);
  if (live.length === 0) return "offline";
  if (live.some((p) => isDischarging(p.item))) return "in-use";
  if (live.some((p) => isCharging(p.item))) return "charging";
  const anyFull = live.some((p) => (p.item.soc ?? 0) >= 99);
  return anyFull ? "backup" : "spares";
}

/** The fleet as bases: one per group of packs, plus one empty base for each roster base that
 *  has no packs. With no roster the result is the pack-built bases alone. [dailyDriver] is the
 *  phone's daily-driver base id: it is flagged and sorts first. */
export function groupBases(
  items: FleetItem[], staleAddrs: Set<string>, rosterBases: readonly RosterBase[] = [],
  dailyDriver: string = DAILY_DRIVER_BASE,
): Base[] {
  const byBase = new Map<string, FleetItem[]>();
  for (const i of items) {
    const gid = i.group_id ?? i.address;
    (byBase.get(gid) ?? byBase.set(gid, []).get(gid)!).push(i);
  }
  const bases: Base[] = [];
  for (const [id, group] of byBase) {
    const sorted = group.slice().sort((a, b) => (a.alias ?? "").localeCompare(b.alias ?? ""));
    const packs: BasePack[] = sorted.map((item, n) => ({
      item, letter: LETTERS[n] ?? String(n + 1), connected: !staleAddrs.has(item.address),
    }));
    bases.push({ id, label: `Base ${id}`, packs, status: baseStatus(packs), empty: false,
      dailyDriver: id === dailyDriver });
  }
  const seen = new Set(byBase.keys());
  for (const { id } of rosterBases) {
    if (seen.has(id)) continue;
    seen.add(id);
    bases.push({ id, label: `Base ${id}`, packs: [], status: "offline", empty: true,
      dailyDriver: id === dailyDriver });
  }
  return bases.sort((a, b) =>
    a.dailyDriver !== b.dailyDriver ? (a.dailyDriver ? -1 : 1) : a.id.localeCompare(b.id));
}

/** Newest telemetry timestamp across a base's packs — "last seen" for offline bases. */
export function baseLastSeenMs(base: Base): number | null {
  const ts = base.packs.map((p) => p.item.ts_ms).filter((t) => Number.isFinite(t));
  return ts.length ? Math.max(...ts) : null;
}
