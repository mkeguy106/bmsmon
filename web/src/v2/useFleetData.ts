import { useEffect, useMemo, useRef, useState, useSyncExternalStore } from "react";
import { createStore } from "../store";
import { connectLive } from "../ws";
import { getBases, getFleet, getRangeConfig } from "../api";
import { selectRangeParams, type RangeParams } from "../range";
import { anyFresh } from "../freshness";
import { useStaleAddrs } from "../useStaleAddrs";
import type { Session } from "../liveLink";
import { visibleInterval } from "../visiblePoll";
import type { FleetItem } from "../types";
import { DAILY_DRIVER_BASE, stableRosterBases, type RosterBase } from "./fleet";

// Pack staleness (90 s without telemetry, or a reported disconnect) is defined once in
// ../freshness.ts and shared with v1. The REST fallback polls the fleet snapshot every
// 10 s while the WS is down; applySnapshot merges through the store's ts-guard so a
// late/stale REST response can never regress fresher WS data.
const REST_FALLBACK_MS = 10_000;
/** How often the phone's roster of bases (GET /web/bases) is re-read. */
export const ROSTER_POLL_MS = 60_000;

/** Read the roster now, then on every visible ROSTER_POLL_MS tick, handing each answer to
 *  [apply]. A failed read applies nothing, so the caller keeps the roster it has. Returns the
 *  stop function; an answer that lands after it is dropped. */
export function pollRosterBases(
  apply: (bases: RosterBase[], dailyDriver: string | null) => void,
  get: typeof getBases = getBases,
  every: (fn: () => void, ms: number) => () => void = visibleInterval,
): () => void {
  let alive = true;
  const load = () => { get().then((r) => { if (alive) apply(r.bases, r.daily_driver); }).catch(() => {}); };
  load();
  const stop = every(load, ROSTER_POLL_MS);
  return () => { alive = false; stop(); };
}

export interface FleetData {
  items: FleetItem[];
  staleAddrs: Set<string>;
  /** The live socket is delivering (ws.ts: from its first snapshot until it closes). */
  live: boolean;
  gps: boolean;
  /** At least one pack has fresh telemetry, i.e. the phone is uploading (WEB-27). */
  synced: boolean;
  /** The web session as the live link last judged it (liveLink.ts). */
  session: Session;
  rangeParams: Map<string, RangeParams>;
  /** Every base in the phone's roster, with or without packs (GET /web/bases); [] until the
   *  phone has uploaded one. The array is replaced only when its content changes. */
  rosterBases: RosterBase[];
  /** The phone's daily-driver base id (GET /web/bases); base 2012 until the phone names one. */
  dailyDriver: string;
}

/**
 * The single live-data hook for v2. Owns the store + WS subscription + REST
 * fallback + the read-only learned-range config and roster polls. Call ONCE at the top of
 * the v2 App and pass the result down — a second call would open a second store
 * and a second WS.
 */
export function useFleetData(): FleetData {
  const store = useRef(createStore()).current;
  // The store's version counter is the snapshot; useSyncExternalStore re-renders
  // exactly once per change (no manual force-counter).
  const v = useSyncExternalStore(store.subscribe, store.getVersion);
  const [live, setLive] = useState(false);
  const [session, setSession] = useState<Session>("ok");
  const [rangeParams, setRangeParams] = useState<Map<string, RangeParams>>(new Map());
  const [rosterBases, setRosterBases] = useState<RosterBase[]>([]);
  const [dailyDriver, setDailyDriver] = useState<string>(DAILY_DRIVER_BASE);

  useEffect(() => connectLive(
    (f) => store.applySnapshot(f), store.applySample, setLive, { onSession: setSession }), [store]);
  useEffect(() => {
    if (live) return;
    // Visibility-gated: a hidden tab skips the fallback poll and catches up on refocus
    // (the WS reconnect path in ws.ts handles its own visibilitychange).
    return visibleInterval(() => { getFleet().then((r) => store.applySnapshot(r.fleet)).catch(() => {}); }, REST_FALLBACK_MS);
  }, [live, store]);
  useEffect(() => {
    let alive = true;
    const load = () => getRangeConfig().then((r) => { if (alive) setRangeParams(selectRangeParams(r.configs)); }).catch(() => {});
    load();
    const stop = visibleInterval(load, 60_000);
    return () => { alive = false; stop(); };
  }, []);
  // The same array back when a poll changed nothing, so React skips the re-render.
  useEffect(() => pollRosterBases((next, dd) => {
    setRosterBases((prev) => stableRosterBases(prev, next));
    setDailyDriver(dd ?? DAILY_DRIVER_BASE);
  }), []);

  // v (the store version) is the real dependency: the fleet only changes when it bumps.
  const items = useMemo(
    () => Object.values(store.getFleet()).sort((a, b) => (a.alias ?? "").localeCompare(b.alias ?? "")),
    [store, v]);

  // Judged in the same render as the items, so no pack ever paints live before its freshness
  // is known; identity-stable, so nothing downstream re-renders on the coarse tick.
  const staleAddrs = useStaleAddrs(items);

  const gps = useMemo(
    () => items.some((i) => !staleAddrs.has(i.address) && i.lat != null), [items, staleAddrs]);
  const synced = useMemo(() => anyFresh(items, staleAddrs), [items, staleAddrs]);

  // Stable data-object identity: consumers (and their effects) only see a new
  // object when one of the fields actually changed.
  return useMemo(
    () => ({ items, staleAddrs, live, gps, synced, session, rangeParams, rosterBases, dailyDriver }),
    [items, staleAddrs, live, gps, synced, session, rangeParams, rosterBases, dailyDriver]);
}
