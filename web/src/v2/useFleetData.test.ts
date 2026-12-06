import { describe, expect, it, vi } from "vitest";
import type { RosterBase } from "./fleet";
import { ROSTER_POLL_MS, pollRosterBases } from "./useFleetData";

const tick = () => new Promise<void>((r) => setTimeout(r, 0));
const roster = (...ids: string[]): RosterBase[] => ids.map((id) => ({ id, name: id }));

/** A fake visibleInterval: hands back the poll so the test can fire a tick. */
function fakeEvery() {
  const h = { fire: () => {}, ms: 0, stopped: false };
  const every = (fn: () => void, ms: number) => {
    h.fire = fn; h.ms = ms;
    return () => { h.stopped = true; };
  };
  return { h, every };
}

describe("pollRosterBases (GET /web/bases)", () => {
  it("hands over the phone's daily driver with the bases", async () => {
    const get = vi.fn(async () => ({ bases: roster("2012", "2016"), updated_at_ms: 1, daily_driver: "2016" }));
    const { every } = fakeEvery();
    const got: (string | null)[] = [];
    pollRosterBases((_b, dd) => got.push(dd), get, every);
    await tick();
    expect(got).toEqual(["2016"]);
  });

  it("loads at once, then again on every 60 s tick", async () => {
    const answers = [roster("2012"), roster("2012", "2024")];
    const get = vi.fn(async () => ({ bases: answers.shift()!, updated_at_ms: 1, daily_driver: null }));
    const { h, every } = fakeEvery();
    const got: RosterBase[][] = [];
    pollRosterBases((b) => got.push(b), get, every);
    await tick();
    expect(got).toEqual([roster("2012")]);
    expect(h.ms).toBe(ROSTER_POLL_MS);
    expect(ROSTER_POLL_MS).toBe(60_000);
    h.fire();
    await tick();
    expect(got).toEqual([roster("2012"), roster("2012", "2024")]);
    expect(get).toHaveBeenCalledTimes(2);
  });

  it("a failed fetch applies nothing, so the previous roster stands", async () => {
    let fail = false;
    const get = vi.fn(async () => {
      if (fail) throw new Error("503");
      return { bases: roster("2024"), updated_at_ms: 1, daily_driver: null };
    });
    const { h, every } = fakeEvery();
    const got: RosterBase[][] = [];
    pollRosterBases((b) => got.push(b), get, every);
    await tick();
    fail = true;
    h.fire();
    await tick();
    expect(get).toHaveBeenCalledTimes(2);
    expect(got).toEqual([roster("2024")]);
  });

  it("stops the interval, and an answer that lands after the stop is not applied", async () => {
    const get = vi.fn(async () => ({ bases: roster("2024"), updated_at_ms: 1, daily_driver: null }));
    const { h, every } = fakeEvery();
    const got: RosterBase[][] = [];
    const stop = pollRosterBases((b) => got.push(b), get, every);
    stop(); // before the first answer resolves
    await tick();
    expect(h.stopped).toBe(true);
    expect(got).toEqual([]);
  });
});
