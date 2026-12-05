import { describe, expect, it } from "vitest";
import { createStore } from "./store";
import { isPackStale } from "./freshness";

describe("store", () => {
  it("keeps the newest sample per address", () => {
    const s = createStore();
    s.applySnapshot([{ address: "A", ts_ms: 100, soc: 50, alias: "2012 · A" }]);
    s.applySample({ address: "A", ts_ms: 200, soc: 60 });
    expect(s.getFleet()["A"].soc).toBe(60);
    s.applySample({ address: "A", ts_ms: 150, soc: 99 }); // older -> ignored
    expect(s.getFleet()["A"].soc).toBe(60);
    expect(s.getFleet()["A"].alias).toBe("2012 · A"); // meta preserved
  });

  it("preserves last-known telemetry on link_event samples", () => {
    const s = createStore();
    s.applySample({
      address: "A", ts_ms: 100, soc: 72, voltage_v: 13.28, temp_c: 21,
      current_a: -4.1, power_w: 54, eta_full_min: null,
    });
    // Link transition: server rematerializes all telemetry as explicit nulls.
    s.applySample({
      address: "A", ts_ms: 200, link_event: "Disconnected",
      state: null, soc: null, current_a: null, power_w: null, voltage_v: null,
      temp_c: null, soh: null, cycles: null, eta_full_min: null,
    });
    const a = s.getFleet()["A"];
    expect(a.ts_ms).toBe(100); // WEB-22: freshness stays the TELEMETRY time
    expect(a.link_event).toBe("Disconnected");
    expect(a.link_ts_ms).toBe(200);
    expect(a.soc).toBe(72); // last-known telemetry preserved
    expect(a.voltage_v).toBe(13.28);
    expect(a.temp_c).toBe(21);
    expect(a.power_w).toBe(54);
  });

  it("clears eta_full_min when a normal sample carries an explicit null", () => {
    const s = createStore();
    s.applySample({ address: "A", ts_ms: 100, soc: 90, eta_full_min: 42 });
    s.applySample({ address: "A", ts_ms: 200, soc: 91, eta_full_min: null });
    expect(s.getFleet()["A"].eta_full_min).toBeNull(); // charging stopped -> ETA cleared
    expect(s.getFleet()["A"].soc).toBe(91);
  });

  it("still ignores out-of-order samples, including link events", () => {
    const s = createStore();
    s.applySample({ address: "A", ts_ms: 200, soc: 60 });
    s.applySample({ address: "A", ts_ms: 150, soc: 99 }); // older normal -> ignored
    expect(s.getFleet()["A"].soc).toBe(60);
    s.applySample({ address: "A", ts_ms: 150, link_event: "Disconnected", soc: null }); // older link event -> ignored
    expect(s.getFleet()["A"].link_event).toBeNull();
    expect(s.getFleet()["A"].ts_ms).toBe(200);
  });

  it("newer telemetry clears the link event", () => {
    const s = createStore();
    s.applySample({ address: "A", ts_ms: 100, soc: 60 });
    s.applySample({ address: "A", ts_ms: 200, link_event: "Disconnected" });
    s.applySample({ address: "A", ts_ms: 300, soc: 59 });
    const a = s.getFleet()["A"];
    expect(a.link_event).toBeNull();
    expect(a.link_ts_ms).toBeNull();
    expect(a.ts_ms).toBe(300);
  });

  // Review Focus: a reading delayed in the phone's outbox lands after the disconnect it
  // predates. It is still the newest telemetry, but the pack must stay disconnected.
  it("an older reading that arrives after a Disconnected keeps the pack disconnected", () => {
    const s = createStore();
    s.applySample({ address: "A", ts_ms: 100, soc: 60 });
    s.applySample({ address: "A", ts_ms: 200, link_event: "Disconnected" });
    s.applySample({ address: "A", ts_ms: 150, soc: 58 });
    const a = s.getFleet()["A"];
    expect(a.soc).toBe(58);
    expect(a.ts_ms).toBe(150);
    expect(a.link_event).toBe("Disconnected");
    expect(a.link_ts_ms).toBe(200);
  });

  // A reading and a Disconnected stamped the same millisecond: the tie goes to "gone",
  // whichever of the two arrives first, so the pack never reads live off a tie.
  it("a Disconnected at the same ms as a reading wins, in either arrival order", () => {
    const first = createStore();
    first.applySample({ address: "A", ts_ms: 100, soc: 60 });
    first.applySample({ address: "A", ts_ms: 200, link_event: "Disconnected" });
    first.applySample({ address: "A", ts_ms: 200, soc: 58 }); // same-ms reading lands after
    expect(first.getFleet()["A"].soc).toBe(58);
    expect(first.getFleet()["A"].link_event).toBe("Disconnected");
    expect(isPackStale(first.getFleet()["A"], 200)).toBe(true);

    const second = createStore();
    second.applySample({ address: "A", ts_ms: 200, soc: 58 });
    second.applySample({ address: "A", ts_ms: 200, link_event: "Disconnected" }); // same-ms event lands after
    expect(second.getFleet()["A"].soc).toBe(58);
    expect(second.getFleet()["A"].link_event).toBe("Disconnected");
    expect(second.getFleet()["A"].link_ts_ms).toBe(200);
    expect(isPackStale(second.getFleet()["A"], 200)).toBe(true);
  });

  it("drops a link event for a pack it has no telemetry for", () => {
    const s = createStore();
    s.applySample({ address: "A", ts_ms: 100, link_event: "Connected" });
    expect(s.getFleet()["A"]).toBeUndefined();
  });

  // The WS reconnect / REST fallback re-applies the server snapshot, whose rows are
  // telemetry only (fleet_snapshot skips link rows) — it must not undo a newer disconnect.
  it("a snapshot at the same telemetry time keeps a newer Disconnected", () => {
    const s = createStore();
    s.applySnapshot([{ address: "A", ts_ms: 100, soc: 60, link_event: null, alias: "2012 · A" }]);
    s.applySample({ address: "A", ts_ms: 200, link_event: "Disconnected" });
    s.applySnapshot([{ address: "A", ts_ms: 100, soc: 60, link_event: null, alias: "2012 · A" }]);
    expect(s.getFleet()["A"].link_event).toBe("Disconnected");
  });

  it("notifies subscribers on change", () => {
    const s = createStore();
    let calls = 0;
    s.subscribe(() => { calls++; });
    s.applySample({ address: "B", ts_ms: 1, soc: 10 });
    expect(calls).toBe(1);
  });

  // WEB-8: the REST fallback applies snapshots too — a late/stale REST
  // response must never regress telemetry a fresher WS sample already wrote.
  it("a stale snapshot item cannot regress a fresher sample (REST fallback race)", () => {
    const s = createStore();
    s.applySample({ address: "A", ts_ms: 300, soc: 61, voltage_v: 13.1 });
    s.applySnapshot([{ address: "A", ts_ms: 200, soc: 55, voltage_v: 12.9, alias: "2012 · A", group_id: "2012" }]);
    const a = s.getFleet()["A"];
    expect(a.ts_ms).toBe(300);
    expect(a.soc).toBe(61); // fresher WS telemetry kept
    expect(a.alias).toBe("2012 · A"); // meta still refreshed
    expect(a.group_id).toBe("2012");
    // An equal-or-newer snapshot still applies in full (WS reconnect path).
    s.applySnapshot([{ address: "A", ts_ms: 400, soc: 62, alias: "2012 · A" }]);
    expect(s.getFleet()["A"].soc).toBe(62);
  });

  // WEB-8: getVersion is the useSyncExternalStore snapshot — it must bump on
  // every notified change and hold steady when a sample is ignored.
  it("bumps the version on change, not on ignored samples", () => {
    const s = createStore();
    const v0 = s.getVersion();
    s.applySample({ address: "A", ts_ms: 100, soc: 50 });
    const v1 = s.getVersion();
    expect(v1).toBeGreaterThan(v0);
    s.applySample({ address: "A", ts_ms: 50, soc: 99 }); // older → ignored, no notify
    expect(s.getVersion()).toBe(v1);
  });

  // A pack the phone removed from its roster is no longer in the server's snapshot. The
  // snapshot is the set of packs: an open tab must not keep showing one that left it.
  it("a snapshot replaces the set of packs: one it no longer lists is dropped", () => {
    const s = createStore();
    s.applySnapshot([
      { address: "A", ts_ms: 100, soc: 50, group_id: "2012" },
      { address: "B", ts_ms: 100, soc: 60, group_id: "2024" },
    ]);
    s.applySample({ address: "C", ts_ms: 150, soc: 70 }); // known only from a live sample
    const v = s.getVersion();
    s.applySnapshot([{ address: "A", ts_ms: 200, soc: 49, group_id: "2012" }]);
    expect(Object.keys(s.getFleet())).toEqual(["A"]);
    expect(s.getFleet()["A"].soc).toBe(49);
    expect(s.getVersion()).toBeGreaterThan(v);
  });

  it("an empty snapshot drops nothing: more likely a hiccup than a fleet with no packs", () => {
    const s = createStore();
    s.applySnapshot([{ address: "A", ts_ms: 100, soc: 50 }, { address: "B", ts_ms: 100, soc: 60 }]);
    s.applySnapshot([]);
    expect(Object.keys(s.getFleet()).sort()).toEqual(["A", "B"]);
    expect(s.getFleet()["A"].soc).toBe(50);
  });

  it("a stale snapshot drops the pack it omits without regressing the pack it lists", () => {
    const s = createStore();
    s.applySnapshot([{ address: "A", ts_ms: 100, soc: 50 }, { address: "B", ts_ms: 100, soc: 60 }]);
    s.applySample({ address: "A", ts_ms: 300, soc: 61 });
    s.applySnapshot([{ address: "A", ts_ms: 200, soc: 55, alias: "2012 · A" }]);
    expect(s.getFleet()["B"]).toBeUndefined();
    expect(s.getFleet()["A"].ts_ms).toBe(300);
    expect(s.getFleet()["A"].soc).toBe(61); // fresher telemetry kept
    expect(s.getFleet()["A"].alias).toBe("2012 · A"); // meta still refreshed
  });

  it("a dropped pack comes back when it reports again", () => {
    const s = createStore();
    s.applySnapshot([{ address: "A", ts_ms: 100, soc: 50 }, { address: "B", ts_ms: 100, soc: 60 }]);
    s.applySnapshot([{ address: "A", ts_ms: 200, soc: 49 }]);
    s.applySample({ address: "B", ts_ms: 50, soc: 58 }); // no memory of the dropped pack's ts
    expect(s.getFleet()["B"].soc).toBe(58);
  });
});
