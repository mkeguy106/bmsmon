import { describe, expect, it } from "vitest";
import { renderToStaticMarkup } from "react-dom/server";
import type { FleetItem } from "../../types";
import { groupBases } from "../fleet";
import { CommandFleetRail } from "./CommandFleetRail";

const NOW = Date.now();
const pack = (address: string, group: string, o: Partial<FleetItem> = {}): FleetItem => ({
  address, group_id: group, alias: `${group} · ${address.slice(-1)}`, ts_ms: NOW, soc: 70, current_a: 0, ...o,
});
const items = [pack("12A", "2012"), pack("12B", "2012")];
const render = (roster: string[], stale: string[] = []) => renderToStaticMarkup(
  <CommandFleetRail stageBaseId="2012" onStage={() => {}}
    bases={groupBases(items, new Set(stale), roster.map((id) => ({ id, name: id })))} />,
).replace(/<!-- -->/g, "");
const buttons = (html: string): number => html.split("<button").length - 1;

// A base the phone's roster still lists after its packs were given away.
describe("CommandFleetRail empty base", () => {
  it("shows the base with NO BATTERIES and one 0% · disconnected line", () => {
    const html = render(["2012", "2024"]);
    expect(html).toContain("Base 2024");
    expect(html).toContain("NO BATTERIES");
    expect(html.split("0% · disconnected").length - 1).toBe(1);
    // It is not also tagged like a base whose packs are merely out of range.
    expect(html).not.toContain("OFFLINE");
  });
  it("cannot be staged: it adds no button", () => {
    expect(buttons(render(["2012"]))).toBe(3); // the base header + its two packs
    expect(buttons(render(["2012", "2024"]))).toBe(3);
  });
  it("shows no last-seen line", () => {
    expect(render(["2012", "2024"])).not.toContain("last seen");
  });
  it("leaves a base with packs as it was", () => {
    expect(render(["2012"])).toBe(render([]));
    const html = render([], ["12A", "12B"]);
    expect(html).toContain("OFFLINE");
    expect(html).toContain("last seen");
    expect(html).not.toContain("NO BATTERIES");
  });
});
