import { describe, expect, it } from "vitest";
import { renderToStaticMarkup } from "react-dom/server";
import { DEFAULT_V2_SETTINGS } from "../settings";
import { SettingsView } from "./SettingsView";

const render = (packCount: number, baseCount: number) => renderToStaticMarkup(
  <SettingsView settings={DEFAULT_V2_SETTINGS} patch={() => {}} packCount={packCount} baseCount={baseCount} />,
).replace(/<!-- -->/g, "");

describe("Settings › About fleet line", () => {
  it("counts the fleet as it is, not a fixed 8 packs · 4 bases", () => {
    // Base 2024's packs are gone: 6 packs, and still 4 bases (the empty one counts).
    const html = render(6, 4);
    expect(html).toContain("6 packs · 4 bases");
    expect(html).not.toContain("8 packs");
  });
  it("uses the singular for one", () => {
    expect(render(1, 1)).toContain("1 pack · 1 base<");
    expect(render(0, 0)).toContain("0 packs · 0 bases");
  });
});
