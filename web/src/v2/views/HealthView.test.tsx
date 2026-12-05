import { describe, expect, it } from "vitest";
import { renderToStaticMarkup } from "react-dom/server";
import type { FleetItem } from "../../types";
import { groupBases } from "../fleet";
import type { FleetData } from "../useFleetData";
import { HealthView } from "./HealthView";

const NOW = Date.now();
const pack = (address: string, group: string, o: Partial<FleetItem> = {}): FleetItem => ({
  address, group_id: group, alias: `${group} · ${address.slice(-1)}`, ts_ms: NOW,
  soc: 70, current_a: 8, eta_full_min: 192, regen: false, ...o,
});
function render(items: FleetItem[], stale: string[] = [], hero = "2016") {
  const staleAddrs = new Set(stale);
  const data = { items, staleAddrs } as unknown as FleetData;
  const heroBase = groupBases(items, staleAddrs).find((b) => b.id === hero) ?? null;
  return renderToStaticMarkup(<HealthView data={data} heroBase={heroBase} unit="F" mobile={false} />)
    .replace(/<!-- -->/g, "");
}

describe("HealthView time to full", () => {
  it("a charging pack's row and the charging hero base say how long is left", () => {
    const out = render([pack("16A", "2016"), pack("16B", "2016", { eta_full_min: 201 })]);
    expect(out).toContain("≈ 3h 12m left");
    expect(out).toContain("≈ 3h 21m left");
    // The hero base is done when its slower pack is.
    expect(out).toMatch(/Charging · Base 2016 · ≈ 3h 21m to full · ready by/);
  });
  it("a charging pack that stopped reporting shows no countdown", () => {
    const out = render([pack("16A", "2016", { ts_ms: NOW - 600_000 })], ["16A"]);
    expect(out).not.toContain("left");
    expect(out).not.toContain("to full");
  });
  it("nothing for packs that are not charging", () => {
    const out = render([pack("12A", "2012", { current_a: 0, eta_full_min: null })], [], "2012");
    expect(out).not.toContain("left");
    expect(out).not.toContain("to full");
  });
});

describe("HealthView pack count and empty bases", () => {
  const idle = (address: string, group: string, soc: number) =>
    pack(address, group, { soc, current_a: 0, eta_full_min: null });
  const three = [idle("12A", "2012", 95), idle("12B", "2012", 80), idle("16A", "2016", 50)];
  function renderWith(items: FleetItem[], roster: string[]) {
    const staleAddrs = new Set<string>();
    const data = { items, staleAddrs, rosterBases: roster.map((id) => ({ id, name: id })) } as unknown as FleetData;
    return renderToStaticMarkup(<HealthView data={data} heroBase={null} unit="F" mobile={false} />)
      .replace(/<!-- -->/g, "");
  }
  /** The four summary tiles: everything before the pack board's header row. */
  const tiles = (html: string) => html.slice(0, html.indexOf(">Pack<"));

  it("PACKS READY is out of the packs the fleet has, not a fixed 8", () => {
    const out = renderWith(three, []);
    expect(out).toContain("1/3");
    expect(out).not.toContain("/8");
  });
  it("lists each empty base once below the board: Base, NO BATTERIES, 0% · disconnected", () => {
    const out = renderWith(three, ["2012", "2016", "2023", "2024"]);
    // The board lists packs by ascending SOC, so 2012 · A (95%) is its last row.
    const afterBoard = out.slice(out.lastIndexOf("2012 · A"));
    for (const id of ["2023", "2024"]) {
      expect(afterBoard.split(`Base ${id}`).length - 1).toBe(1);
    }
    expect(afterBoard.split("NO BATTERIES").length - 1).toBe(2);
    expect(afterBoard.split(">0% · disconnected<").length - 1).toBe(2);
    // A base that has packs gets no such row.
    expect(out).not.toContain("Base 2012");
  });
  it("empty bases change no summary tile", () => {
    const withEmpty = renderWith(three, ["2012", "2016", "2023", "2024"]);
    expect(tiles(withEmpty)).toBe(tiles(renderWith(three, [])));
    expect(tiles(withEmpty)).toContain("1/3");
  });
  it("shows no empty-base row without a roster", () => {
    expect(renderWith(three, [])).not.toContain("NO BATTERIES");
  });
});
