import { describe, expect, it } from "vitest";
import { baseLastSeenMs, groupBases, deltaMv, stableRosterBases } from "./fleet";
import type { FleetItem } from "../types";

const mk = (o: Partial<FleetItem>): FleetItem => ({ address: "x", ts_ms: 1, ...o });

describe("groupBases", () => {
  const items = [
    mk({ address: "a1", alias: "2012-A", group_id: "2012", soc: 88, current_a: -4 }),
    mk({ address: "a2", alias: "2012-B", group_id: "2012", soc: 90, current_a: -3 }),
    mk({ address: "b1", alias: "2016-A", group_id: "2016", soc: 100, current_a: 5 }),
    mk({ address: "b2", alias: "2016-B", group_id: "2016", soc: 99, current_a: 4 }),
  ];
  it("groups by base, labels A/B by alias order, daily-driver first", () => {
    const bases = groupBases(items, new Set());
    expect(bases[0].id).toBe("2012");
    expect(bases[0].packs.map((p) => p.letter)).toEqual(["A", "B"]);
    expect(bases[0].status).toBe("in-use");
    expect(bases.find((b) => b.id === "2016")!.status).toBe("charging");
  });
  it("marks a base offline when all packs are stale", () => {
    const bases = groupBases(items, new Set(["b1", "b2"]));
    expect(bases.find((b) => b.id === "2016")!.status).toBe("offline");
  });

  // Empty bases: the phone's roster (GET /web/bases) lists a base whose packs are gone.
  const roster = [{ id: "2012", name: "2012" }, { id: "2016", name: "2016" }, { id: "2024", name: "2024" }];
  it("is unchanged with the roster omitted or empty", () => {
    const plain = groupBases(items, new Set());
    expect(plain.every((b) => b.empty === false)).toBe(true);
    expect(groupBases(items, new Set(), [])).toEqual(plain);
    expect(groupBases(items, new Set(), undefined)).toEqual(plain);
  });
  it("appends a roster base that has no packs: offline, empty, no packs", () => {
    const bases = groupBases(items, new Set(), roster);
    expect(bases.map((b) => b.id)).toEqual(["2012", "2016", "2024"]);
    expect(bases[2]).toEqual({ id: "2024", label: "Base 2024", packs: [], status: "offline", empty: true, dailyDriver: false });
    // A roster base that has packs is the pack-built base, untouched.
    expect(bases.slice(0, 2)).toEqual(groupBases(items, new Set()));
  });
  it("keeps the ordering rule across empty bases: daily driver first, then by id", () => {
    const only16 = items.filter((i) => i.group_id === "2016");
    const bases = groupBases(only16, new Set(), [{ id: "2024", name: "2024" }, { id: "2012", name: "2012" },
      { id: "2014", name: "2014" }]);
    expect(bases.map((b) => [b.id, b.empty])).toEqual(
      [["2012", true], ["2014", true], ["2016", false], ["2024", true]]);
  });
  it("lists a roster id once even when the roster repeats it", () => {
    const bases = groupBases(items, new Set(), [{ id: "2024", name: "2024" }, { id: "2024", name: "2024" }]);
    expect(bases.filter((b) => b.id === "2024")).toHaveLength(1);
  });
  it("an empty base has no last-seen time", () => {
    const empty = groupBases([], new Set(), roster).find((b) => b.id === "2024")!;
    expect(baseLastSeenMs(empty)).toBeNull();
  });
});

describe("stableRosterBases", () => {
  const a = [{ id: "2012", name: "2012" }, { id: "2024", name: "2024" }];
  it("keeps the previous array when the content is unchanged", () => {
    expect(stableRosterBases(a, [{ id: "2012", name: "2012" }, { id: "2024", name: "2024" }])).toBe(a);
  });
  it("takes the new array when an id, a name, the order or the length changed", () => {
    for (const next of [
      [{ id: "2012", name: "2012" }, { id: "2023", name: "2024" }],
      [{ id: "2012", name: "2012" }, { id: "2024", name: "Spare" }],
      [{ id: "2024", name: "2024" }, { id: "2012", name: "2012" }],
      [{ id: "2012", name: "2012" }],
      [],
    ]) expect(stableRosterBases(a, next)).toBe(next);
  });
});

describe("deltaMv", () => {
  it("returns spread in mV from cells", () => {
    expect(deltaMv(mk({ cells: [3.30, 3.34, 3.31, 3.32] }))).toBeCloseTo(40, 5);
  });
  it("falls back to cell_min_v/cell_max_v", () => {
    expect(deltaMv(mk({ cell_min_v: 3.30, cell_max_v: 3.35 }))).toBeCloseTo(50, 5);
  });
  it("returns null with no cell data", () => {
    expect(deltaMv(mk({}))).toBeNull();
  });
});

// The daily driver follows the chair being driven: the phone names it in its roster.
describe("groupBases daily driver", () => {
  const items = [
    mk({ address: "a1", alias: "2012-A", group_id: "2012" }),
    mk({ address: "b1", alias: "2016-A", group_id: "2016" }),
    mk({ address: "c1", alias: "2023-A", group_id: "2023" }),
  ];
  it("puts the phone's daily driver first and flags it", () => {
    const bases = groupBases(items, new Set(), [], "2016");
    expect(bases.map((b) => [b.id, b.dailyDriver])).toEqual(
      [["2016", true], ["2012", false], ["2023", false]]);
  });
  it("is base 2012 while the phone has named none", () => {
    expect(groupBases(items, new Set()).map((b) => [b.id, b.dailyDriver])).toEqual(
      [["2012", true], ["2016", false], ["2023", false]]);
  });
});
