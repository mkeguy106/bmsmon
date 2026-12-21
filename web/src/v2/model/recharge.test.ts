import { describe, expect, it } from "vitest";
import type { FleetItem } from "../../types";
import { groupBases } from "../fleet";
import {
  baseReadyAtMs, chargeLeftText, clockTime, fmtLeft, packReadyAtMs, rechargePhase, rechargePlan,
  type RechargeRow,
  baseRechargeByMs, rechargeByLabel, rechargeDue,
} from "./recharge";

const NOW = 50_000_000;
const MIN = 60_000;
const pack = (address: string, group: string, o: Partial<FleetItem> = {}): FleetItem => ({
  address, group_id: group, alias: `${group} · ${address.slice(-1)}`, ts_ms: NOW - 10_000,
  soc: 70, current_a: 8, eta_full_min: 120, ...o,
});
const plan = (items: FleetItem[], stale: string[] = []) => rechargePlan(groupBases(items, new Set(stale)));
const row = (o: Partial<RechargeRow>): RechargeRow => ({
  address: "x", label: "Base 2016 · A", soc: 70, live: false, tsMs: NOW, etaMin: 60,
  readyAtMs: NOW + 60 * MIN, ...o,
});

describe("rechargePlan", () => {
  it("anchors the ready time to the sample, not the clock (WEB-18)", () => {
    const [r] = plan([pack("16A", "2016", { ts_ms: NOW - 80_000, eta_full_min: 120 })]);
    expect(r).toEqual({
      address: "16A", label: "Base 2016 · A", soc: 70, live: true,
      tsMs: NOW - 80_000, etaMin: 120, readyAtMs: NOW - 80_000 + 120 * MIN,
    });
  });

  it("keeps a charging pack that went out of range, marked not live", () => {
    const rows = plan([pack("16B", "2016", { ts_ms: NOW - 3 * 3_600_000, eta_full_min: 60 })], ["16B"]);
    expect(rows.map((r) => [r.address, r.live])).toEqual([["16B", false]]);
  });

  it("keeps a live pack to the end of its charge, finishing included", () => {
    const rows = plan([pack("1A", "1", { soc: 99, eta_full_min: 12 }), pack("2A", "2", { soc: 100, eta_full_min: 0 })]);
    expect(rows.map((r) => [r.address, r.etaMin])).toEqual([["2A", 0], ["1A", 12]]);
  });

  it("drops an out-of-range pack last seen full or finishing", () => {
    expect(plan([pack("1A", "1", { soc: 99 }), pack("2A", "2", { soc: 98, eta_full_min: 0 })], ["1A", "2A"])).toEqual([]);
  });

  it("skips packs that are not charging toward full and garbage ETAs", () => {
    expect(plan([
      pack("2A", "2", { soc: null }),
      pack("3A", "3", { eta_full_min: null }),
      pack("4A", "4", { eta_full_min: -5 }),
      pack("5A", "5", { eta_full_min: Number.NaN }),
    ])).toEqual([]);
  });

  it("lists live rows first, then by ready time", () => {
    const rows = plan([
      pack("12A", "2012", { eta_full_min: 200 }),
      pack("16A", "2016", { eta_full_min: 10 }),
      pack("23A", "2023", { eta_full_min: 50 }),
    ], ["16A"]);
    expect(rows.map((r) => r.address)).toEqual(["23A", "12A", "16A"]);
  });
});

describe("rechargePhase", () => {
  // Review Focus: a spare last seen hours ago must read "was due" at its anchored time.
  it("is charging when live; due, then past-due, when last known", () => {
    expect(rechargePhase(row({ live: true, readyAtMs: NOW - MIN }), NOW)).toBe("charging");
    expect(rechargePhase(row({ readyAtMs: NOW + 1 }), NOW)).toBe("due");
    expect(rechargePhase(row({ readyAtMs: NOW }), NOW)).toBe("past-due");
    expect(rechargePhase(row({ readyAtMs: NOW - 5 * 3_600_000 }), NOW)).toBe("past-due");
  });
});

describe("packReadyAtMs / baseReadyAtMs", () => {
  const bases = (items: FleetItem[], stale: string[] = []) => groupBases(items, new Set(stale));

  it("a charging base is ready when its slower live pack is", () => {
    const [b] = bases([
      pack("16A", "2016", { eta_full_min: 187 }),
      pack("16B", "2016", { ts_ms: NOW - 20_000, eta_full_min: 201 }),
    ]);
    expect(b.packs.map(packReadyAtMs)).toEqual([NOW - 10_000 + 187 * MIN, NOW - 20_000 + 201 * MIN]);
    expect(baseReadyAtMs(b)).toBe(NOW - 20_000 + 201 * MIN);
  });

  it("leaves out a pack that stopped reporting: its figure is no longer counting down", () => {
    const [b] = bases([
      pack("16A", "2016", { eta_full_min: 187 }),
      pack("16B", "2016", { eta_full_min: 400 }),
    ], ["16B"]);
    expect(packReadyAtMs(b.packs[1])).toBeNull();
    expect(baseReadyAtMs(b)).toBe(NOW - 10_000 + 187 * MIN);
  });

  it("is null for a base that is not charging, whatever a pack still carries", () => {
    const [inUse] = bases([
      pack("12A", "2012", { current_a: -4, eta_full_min: null }),
      pack("12B", "2012", { current_a: 0, eta_full_min: 30 }),
    ]);
    expect(inUse.status).toBe("in-use");
    expect(baseReadyAtMs(inUse)).toBeNull();
  });

  it("is null while no live pack carries a usable estimate", () => {
    for (const eta of [null, -5, Number.NaN, Number.POSITIVE_INFINITY]) {
      const [b] = bases([pack("16A", "2016", { eta_full_min: eta })]);
      expect(b.status).toBe("charging");
      expect(baseReadyAtMs(b)).toBeNull();
    }
  });
});

// 0 from the phone: estimated full, the charger still delivering.
describe("a finishing pack", () => {
  it("is ready at its sample, and the base waits for its slower pack", () => {
    const fin = groupBases([pack("16A", "2016", { eta_full_min: 0 }), pack("16B", "2016", { eta_full_min: 9 })], new Set())[0];
    expect(packReadyAtMs(fin.packs[0])).toBe(NOW - 10_000);
    expect(baseReadyAtMs(fin)).toBe(NOW - 10_000 + 9 * MIN);
    const both = groupBases([pack("16A", "2016", { eta_full_min: 0 }), pack("16B", "2016", { eta_full_min: 0 })], new Set())[0];
    expect(chargeLeftText(baseReadyAtMs(both)!, NOW)).toBe("finishing");
  });
  it("reads finishing even when the page clock ticks up to 30 s behind the sample", () => {
    expect(chargeLeftText(NOW + 30_000, NOW)).toBe("finishing");
    expect(chargeLeftText(NOW + 30_000, NOW, true)).toBe("finishing");
    expect(chargeLeftText(NOW + 9 * MIN, NOW, true)).toBe("≈ 9 min left");
    expect(chargeLeftText(NOW + 9 * MIN, NOW)).toMatch(/^≈ 9 min to full · ready by /);
  });
});

describe("fmtLeft / clockTime", () => {
  it("minutes under an hour, hours and zero-padded minutes above", () => {
    expect(fmtLeft(0.4)).toBe("0 min");
    expect(fmtLeft(45)).toBe("45 min");
    expect(fmtLeft(59.6)).toBe("1h 00m");
    expect(fmtLeft(192)).toBe("3h 12m");
  });
  it("adds the weekday only when the time is not today", () => {
    const noon = new Date(2026, 10, 26, 12, 0).getTime();
    expect(clockTime(noon + 3 * 3_600_000, noon)).not.toMatch(/Thu|Fri/);
    expect(clockTime(noon + 20 * 3_600_000, noon)).toMatch(/Fri/);
  });
});

// A base the phone's roster lists with no packs (GET /web/bases).
describe("recharge with an empty base", () => {
  const bases = groupBases([pack("16A", "2016")], new Set(), [{ id: "2016", name: "2016" }, { id: "2024", name: "2024" }]);
  const empty = bases.find((b) => b.empty)!;
  it("adds no plan row and has no ready time", () => {
    expect(rechargePlan(bases)).toEqual(plan([pack("16A", "2016")]));
    expect(rechargePlan([empty])).toEqual([]);
    expect(baseReadyAtMs(empty)).toBeNull();
    // Even if something marked it charging, there is no pack to be ready.
    expect(baseReadyAtMs({ ...empty, status: "charging" })).toBeNull();
  });
});

// A parked pack's recharge-by date comes from the phone (recharge_by_ms on its sample).
describe("baseRechargeByMs / rechargeByLabel", () => {
  const BY = Date.UTC(2027, 0, 15, 18);
  const NOW0 = Date.UTC(2026, 11, 6, 12);
  const p = (address: string, o: Partial<FleetItem> = {}): FleetItem =>
    ({ address, group_id: "2016", alias: `2016 · ${address}`, ts_ms: NOW0, soc: 96, current_a: 0, ...o });
  const base = (items: FleetItem[], stale: string[] = []) => groupBases(items, new Set(stale))[0];

  it("is the earlier of the base's packs", () => {
    expect(baseRechargeByMs(base([p("A", { recharge_by_ms: BY + 86_400_000 }), p("B", { recharge_by_ms: BY })]))).toBe(BY);
  });
  it("counts a pack that is out of range: the base still needs its charge", () => {
    expect(baseRechargeByMs(base([p("A", { recharge_by_ms: BY + 1 }), p("B", { recharge_by_ms: BY })], ["B"]))).toBe(BY);
  });
  it("is null when no pack carries one (the daily driver, a charging base, an old app)", () => {
    expect(baseRechargeByMs(base([p("A"), p("B", { recharge_by_ms: null })]))).toBeNull();
  });
  it("reads as a date, or as now once the date has come", () => {
    expect(rechargeByLabel(BY, NOW0, "en-US", "UTC")).toBe("recharge by Jan 15, 2027");
    expect(rechargeByLabel(BY, BY, "en-US", "UTC")).toBe("recharge now");
    expect(rechargeByLabel(BY, BY + 86_400_000, "en-US", "UTC")).toBe("recharge now");
    expect(rechargeDue(BY, BY)).toBe(true);
    expect(rechargeDue(BY, NOW0)).toBe(false);
  });
});
