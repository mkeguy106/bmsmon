import { afterEach, describe, expect, it, vi } from "vitest";
import { getBases, getPhoneAlert, putPhoneAlert, restoreDevice } from "./api";

const respond = (status: number, body: unknown) =>
  vi.fn(async () => new Response(JSON.stringify(body), {
    status, headers: { "Content-Type": "application/json" },
  }));

afterEach(() => { vi.unstubAllGlobals(); });

describe("restoreDevice (POST /web/devices/{id}/restore)", () => {
  it("POSTs to the encoded restore path and resolves on {restored: id}", async () => {
    const f = respond(200, { restored: "a/b" });
    vi.stubGlobal("fetch", f);
    await expect(restoreDevice("a/b")).resolves.toBeUndefined();
    expect(f).toHaveBeenCalledWith("/web/devices/a%2Fb/restore", { method: "POST" });
  });

  it("rejects with the HTTP status, e.g. 404 for an unknown device", async () => {
    vi.stubGlobal("fetch", respond(404, { detail: "device not found" }));
    await expect(restoreDevice("x")).rejects.toThrow("404");
  });

  it("rejects a body that does not confirm this device", async () => {
    vi.stubGlobal("fetch", respond(200, { restored: "someone-else" }));
    await expect(restoreDevice("x")).rejects.toThrow(/malformed/);
  });
});

describe("phone alert (GET/PUT /web/phone-alert)", () => {
  const body = { low_pct: 50, updated_at_ms: 5, updated_by: "web" };
  it("GET decodes the threshold", async () => {
    vi.stubGlobal("fetch", respond(200, body));
    await expect(getPhoneAlert()).resolves.toEqual(body);
  });
  it("GET accepts OFF (null)", async () => {
    vi.stubGlobal("fetch", respond(200, { ...body, low_pct: null }));
    await expect(getPhoneAlert()).resolves.toMatchObject({ low_pct: null });
  });
  it("rejects a malformed body", async () => {
    vi.stubGlobal("fetch", respond(200, { low_pct: "x" }));
    await expect(getPhoneAlert()).rejects.toThrow(/malformed/);
  });
  it("PUT sends the JSON body and returns the decoded answer", async () => {
    const f = respond(200, body);
    vi.stubGlobal("fetch", f);
    await expect(putPhoneAlert(50)).resolves.toEqual(body);
    expect(f).toHaveBeenCalledWith("/web/phone-alert", { method: "PUT",
      headers: { "Content-Type": "application/json" }, body: JSON.stringify({ low_pct: 50 }) });
  });
  it("PUT rejects with the status, e.g. 403 for a viewer", async () => {
    vi.stubGlobal("fetch", respond(403, {}));
    await expect(putPhoneAlert(null)).rejects.toThrow("403");
  });
});

describe("getBases (GET /web/bases)", () => {
  it("decodes the phone's roster of bases, with or without packs", async () => {
    const f = respond(200, { bases: [{ id: "2012", name: "2012" }, { id: "2024", name: "Spare" }],
      updated_at_ms: 1796490000000 });
    vi.stubGlobal("fetch", f);
    await expect(getBases()).resolves.toEqual({
      bases: [{ id: "2012", name: "2012" }, { id: "2024", name: "Spare" }],
      updated_at_ms: 1796490000000, daily_driver: null,
    });
    expect(f).toHaveBeenCalledWith("/web/bases");
  });
  it("accepts the no-roster-yet answer", async () => {
    vi.stubGlobal("fetch", respond(200, { bases: [], updated_at_ms: 0 }));
    await expect(getBases()).resolves.toEqual({ bases: [], updated_at_ms: 0, daily_driver: null });
  });
  it("drops entries without a string id, and names a base by its id when the name is unusable", async () => {
    vi.stubGlobal("fetch", respond(200, {
      bases: [{ id: 2012, name: "n" }, null, "2016", { name: "no id" }, { id: "" }, { id: "2024", name: 7 }],
      updated_at_ms: 5,
    }));
    await expect(getBases()).resolves.toEqual({ bases: [{ id: "2024", name: "2024" }], updated_at_ms: 5, daily_driver: null });
  });
  it("reads the phone's daily driver, and none when it is not a usable id", async () => {
    vi.stubGlobal("fetch", respond(200, { bases: [{ id: "2016", name: "2016" }], updated_at_ms: 5, daily_driver: "2016" }));
    expect((await getBases()).daily_driver).toBe("2016");
    for (const bad of [null, "", 2016, ["2016"]]) {
      vi.stubGlobal("fetch", respond(200, { bases: [], updated_at_ms: 5, daily_driver: bad }));
      expect((await getBases()).daily_driver).toBeNull();
    }
  });
  it("rejects a malformed body", async () => {
    vi.stubGlobal("fetch", respond(200, { bases: "2012" }));
    await expect(getBases()).rejects.toThrow(/malformed/);
    vi.stubGlobal("fetch", respond(200, [{ id: "2012" }]));
    await expect(getBases()).rejects.toThrow(/malformed/);
  });
  it("rejects with the HTTP status", async () => {
    vi.stubGlobal("fetch", respond(503, {}));
    await expect(getBases()).rejects.toThrow("503");
  });
});
