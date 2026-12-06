import { decodeSnapshot, decodeTempConfigs, decodeRangeConfigs, decodeHistory, decodeTrends, decodeChargeSessions, decodeNotes, decodeTrack } from "./decode";
import type { DeviceRow, FleetItem } from "./types";
import type { TempConfig } from "./temp";
import type { RangeConfigRow } from "./range";
import type { HistSeries } from "./v2/history";
import type { TrendSeries, ChargeSession, NoteRow } from "./v2/trends";
import type { Track } from "./v2/track";
import type { PhoneAlert } from "./v2/model/phoneAlert";
import type { RosterBase } from "./v2/fleet";

const j = async (r: Response): Promise<unknown> => {
  if (!r.ok) throw new Error(String(r.status));
  return r.json();
};

const isObj = (x: unknown): x is Record<string, unknown> =>
  typeof x === "object" && x !== null;

// WEB-4: minimal runtime shape checks at the REST boundary. Failures throw so
// the existing catch-paths (keep last-known / show error) handle them.
export const getFleet = async (): Promise<{ fleet: FleetItem[] }> => {
  const r = await fetch("/web/fleet").then(j);
  const fleet = isObj(r) ? decodeSnapshot(r.fleet) : null;
  if (!fleet) throw new Error("malformed /web/fleet response");
  return { fleet };
};

export const getTempConfig = async (): Promise<{ configs: TempConfig[] }> => {
  const r = await fetch("/web/temp-config").then(j);
  const configs = isObj(r) ? decodeTempConfigs(r.configs) : null;
  if (!configs) throw new Error("malformed /web/temp-config response");
  return { configs };
};

export const getRangeConfig = async (): Promise<{ configs: RangeConfigRow[] }> => {
  const r = await fetch("/web/range-config").then(j);
  const configs = isObj(r) ? decodeRangeConfigs(r.configs) : null;
  if (!configs) throw new Error("malformed /web/range-config response");
  return { configs };
};

// GET /web/alert-config — the phone's synced low-SOC stage-seize threshold.
// When no phone has pushed config the server returns
// {seize_soc: null, alerts_on: true, updated_at_ms: 0}.
export interface AlertConfig {
  seize_soc: number | null;
  alerts_on: boolean;
  updated_at_ms: number;
}

export const DEFAULT_ALERT_CONFIG: AlertConfig = {
  seize_soc: null, alerts_on: true, updated_at_ms: 0,
};

export const getAlertConfig = async (): Promise<AlertConfig> => {
  const r = await fetch("/web/alert-config").then(j);
  if (!isObj(r) ||
      !(r.seize_soc === null || Number.isFinite(r.seize_soc)) ||
      typeof r.alerts_on !== "boolean" || !Number.isFinite(r.updated_at_ms)) {
    throw new Error("malformed /web/alert-config response");
  }
  return {
    seize_soc: r.seize_soc as number | null,
    alerts_on: r.alerts_on,
    updated_at_ms: r.updated_at_ms as number,
  };
};

// GET /web/bases — every base in the phone's roster, with or without packs. `bases` is []
// (and updated_at_ms 0) until the phone has uploaded a roster. Entries without a usable id
// are dropped; a base with no usable name is named by its id.
// daily_driver is the phone's daily-driver base id (it follows the chair being driven), null
// when the phone has named none.
export const getBases = async (): Promise<{
  bases: RosterBase[]; updated_at_ms: number; daily_driver: string | null;
}> => {
  const r = await fetch("/web/bases").then(j);
  if (!isObj(r) || !Array.isArray(r.bases)) throw new Error("malformed /web/bases response");
  const bases: RosterBase[] = [];
  for (const b of r.bases as unknown[]) {
    if (!isObj(b) || typeof b.id !== "string" || b.id === "") continue;
    bases.push({ id: b.id, name: typeof b.name === "string" && b.name !== "" ? b.name : b.id });
  }
  return {
    bases, updated_at_ms: Number.isFinite(r.updated_at_ms) ? (r.updated_at_ms as number) : 0,
    daily_driver: typeof r.daily_driver === "string" && r.daily_driver !== "" ? r.daily_driver : null,
  };
};

export const getDevices = async (): Promise<{ devices: DeviceRow[] }> => {
  const r = await fetch("/web/devices").then(j);
  if (!isObj(r) || !Array.isArray(r.devices) ||
      !r.devices.every((d) => isObj(d) && typeof d.id === "string")) {
    throw new Error("malformed /web/devices response");
  }
  return { devices: r.devices as unknown as DeviceRow[] };
};

export const mintCode = async (): Promise<{ code: string; expires_at: string }> => {
  const r = await fetch("/web/enroll-codes", { method: "POST" }).then(j);
  if (!isObj(r) || typeof r.code !== "string") {
    throw new Error("malformed /web/enroll-codes response");
  }
  return r as { code: string; expires_at: string };
};

export const revokeDevice = (id: string): Promise<unknown> =>
  fetch(`/web/devices/${encodeURIComponent(id)}`, { method: "DELETE" }).then(j);

/** Un-revoke a device (admin): its existing key can upload again, no re-enrollment.
 *  POST /web/devices/{id}/restore answers {restored: id}; 404 for an unknown device. */
export const restoreDevice = async (id: string): Promise<void> => {
  const r = await fetch(`/web/devices/${encodeURIComponent(id)}/restore`, { method: "POST" }).then(j);
  if (!isObj(r) || r.restored !== id) throw new Error("malformed /web/devices restore response");
};

export const getHistory = async (hours = 24): Promise<{ series: HistSeries[] }> => {
  const r = await fetch(`/web/history?hours=${hours}`).then(j);
  const series = isObj(r) ? decodeHistory((r as { series?: unknown }).series) : null;
  if (!series) throw new Error("malformed /web/history response");
  return { series };
};

export const getTrends = async (address: string, fromMs: number, toMs: number): Promise<TrendSeries> => {
  const r = await fetch(`/web/trends?address=${encodeURIComponent(address)}&from_ms=${fromMs}&to_ms=${toMs}`).then(j);
  const s = decodeTrends(r);
  if (!s) throw new Error("malformed /web/trends response");
  return s;
};

export const getChargeSessions = async (address: string, days = 30): Promise<{ sessions: ChargeSession[] }> => {
  const r = await fetch(`/web/charge-sessions?address=${encodeURIComponent(address)}&days=${days}`).then(j);
  const sessions = isObj(r) ? decodeChargeSessions((r as { sessions?: unknown }).sessions) : null;
  if (!sessions) throw new Error("malformed /web/charge-sessions response");
  return { sessions };
};

export const getNotes = async (): Promise<{ notes: NoteRow[] }> => {
  const r = await fetch("/web/notes").then(j);
  const notes = isObj(r) ? decodeNotes((r as { notes?: unknown }).notes) : null;
  if (!notes) throw new Error("malformed /web/notes response");
  return { notes };
};

export const putNote = (baseId: string, body: string): Promise<unknown> =>
  fetch("/web/notes", { method: "POST", headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ base_id: baseId, body }) }).then(j);

export const getTrack = async (address: string, fromMs: number, toMs: number): Promise<Track> => {
  const r = await fetch(`/web/track?address=${encodeURIComponent(address)}&from_ms=${fromMs}&to_ms=${toMs}`).then(j);
  const t = decodeTrack(r);
  if (!t) throw new Error("malformed /web/track response");
  return t;
};

export interface ShareRow {
  id: number;
  name: string;
  created_at: number;
  expires_at: number;
  revoked_at: number | null;
  last_access_ms: number | null;
  access_count: number;
}

export const createShare = async (
  name: string,
  duration: "1h" | "1d" | "1w",
): Promise<{ id: number; name: string; expires_at: number; path: string }> => {
  const r = await fetch("/web/shares", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ name, duration }),
  }).then(j);
  if (!isObj(r) || typeof r.path !== "string") throw new Error("malformed /web/shares response");
  return r as { id: number; name: string; expires_at: number; path: string };
};

export const getShares = async (): Promise<{ shares: ShareRow[] }> => {
  const r = await fetch("/web/shares").then(j);
  if (!isObj(r) || !Array.isArray(r.shares)) throw new Error("malformed /web/shares response");
  return { shares: r.shares as ShareRow[] };
};

export const revokeShare = async (id: number): Promise<unknown> =>
  fetch(`/web/shares/${id}`, { method: "DELETE" }).then(j);

// ---- read-only API keys for the desktop widgets ----

export interface ApiKeyRow {
  id: string;
  name: string;
  created_at: string;
  last_used_at: string | null;
  revoked_at: string | null;
}

/** Mint a key. The plaintext comes back exactly once — only its sha256 is stored,
 *  so the caller must show it immediately or it is gone. */
export const createApiKey = async (
  name: string,
): Promise<{ id: string; name: string; key: string }> => {
  const r = await fetch("/web/api-keys", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ name }),
  }).then(j);
  if (!isObj(r) || typeof r.key !== "string") throw new Error("malformed /web/api-keys response");
  return r as { id: string; name: string; key: string };
};

export const getApiKeys = async (): Promise<{ keys: ApiKeyRow[] }> => {
  const r = await fetch("/web/api-keys").then(j);
  if (!isObj(r) || !Array.isArray(r.keys)) throw new Error("malformed /web/api-keys response");
  return { keys: r.keys as ApiKeyRow[] };
};

export const revokeApiKey = async (id: string): Promise<unknown> =>
  fetch(`/web/api-keys/${id}`, { method: "DELETE" }).then(j);

// ---- phone battery alert threshold (viewer GET, admin PUT) ----

const decodePhoneAlert = (r: unknown): PhoneAlert => {
  if (isObj(r) && (r.low_pct === null || typeof r.low_pct === "number")
      && typeof r.updated_at_ms === "number"
      && (r.updated_by === "phone" || r.updated_by === "web" || r.updated_by === "default")) {
    return { low_pct: r.low_pct, updated_at_ms: r.updated_at_ms, updated_by: r.updated_by,
             ...(typeof r.can_edit === "boolean" ? { can_edit: r.can_edit } : {}) };
  }
  throw new Error("malformed /web/phone-alert response");
};

export const getPhoneAlert = async (): Promise<PhoneAlert> =>
  decodePhoneAlert(await fetch("/web/phone-alert").then(j));

export const putPhoneAlert = async (lowPct: number | null): Promise<PhoneAlert> =>
  decodePhoneAlert(await fetch("/web/phone-alert", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ low_pct: lowPct }),
  }).then(j));
