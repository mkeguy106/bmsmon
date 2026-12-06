import { useMemo } from "react";
import type { FleetItem } from "../../types";
import type { TempUnit } from "../../temp";
import { formatTemp } from "../../temp";
import type { HistPoint } from "../history";
import type { FleetData } from "../useFleetData";
import { useHistory } from "../useHistory";
import { healthSummary, healthBoardOrder, packStatus, type PackStatus } from "../model/health";
import { groupBases, type Base, type BasePack, type BaseStatus } from "../fleet";
import { Bar, StatTile, Chip } from "../components/Atoms";
import { Ago } from "../../components/Ago";
import { Sparkline } from "../components/Sparkline";
import { socColor, sohColor } from "../colors";
import { bmsShort, socLabel } from "../../estimate";
import { baseReadyAtMs, packReadyAtMs, packRechargeByMs } from "../model/recharge";
import { ChargeLeft } from "../components/ChargeLeft";
import { RechargeBy } from "../components/RechargeBy";

const STATUS_COLOR: Record<PackStatus, string> = {
  "in-use": "var(--ok)", charging: "var(--warn)", low: "var(--live)",
  idle: "var(--text-4)", offline: "var(--text-4)",
};
const STATUS_TAG: Record<PackStatus, string> = {
  "in-use": "IN USE", charging: "CHARGING", low: "LOW", idle: "IDLE", offline: "OFFLINE",
};
// The hero card follows the base's real status — it used to be hardcoded "In use
// now", which reads as a lie next to an offline base's last-known numbers.
const HERO_HEADING: Record<BaseStatus, string> = {
  "in-use": "In use now", charging: "Charging", backup: "Ready · backup",
  spares: "Standing by", offline: "Last known · offline",
};


// PACK · CAPACITY · HEALTH · TEMP · CYCLES · trend sparkline · STATUS.
const BOARD_COLUMNS = "minmax(90px,1fr) minmax(120px,1.4fr) 64px 64px 56px 104px 96px";

/** Tile footnote: how much of the figure above is an offline pack's last reading. */
function lastKnownNote(staleCount: number): string | undefined {
  return staleCount > 0 ? `incl. ${staleCount} offline · last known` : undefined;
}

function HeroBarRow({ label, frac, text, color }: {
  label: string; frac: number; text: string; color: string;
}) {
  return (
    <div style={{ marginBottom: 8 }}>
      <div style={{ display: "flex", justifyContent: "space-between", marginBottom: 3 }}>
        <span className="eyebrow">{label}</span>
        <span className="mono" style={{ fontSize: 11, color: "var(--text-3)" }}>{text}</span>
      </div>
      <Bar frac={frac} color={color} />
    </div>
  );
}

function HeroPackCard({ pack }: { pack: BasePack }) {
  const { item, connected } = pack;
  // Offline packs keep their LAST-KNOWN telemetry (muted + timestamped) rather
  // than blanking to "—" — a pack out of BLE range still holds its charge, and
  // the stale number is the only capacity information there is. Mirrors v1's
  // "DISCONNECTED · updated <ago>" and Command's "last seen".
  const soc = item.soc;
  const capFrac = item.remaining_ah != null && item.full_charge_ah
    ? item.remaining_ah / item.full_charge_ah : null;
  const soh = item.soh;
  return (
    <div style={{ flex: "1 1 200px", minWidth: 180, opacity: connected ? 1 : 0.55 }}>
      <div className="mono" style={{ fontSize: 13, fontWeight: 600, marginBottom: connected ? 10 : 2 }}>
        {item.alias ?? item.address}
      </div>
      {!connected && (
        <div className="mono" style={{ fontSize: 10, color: "var(--text-4)", marginBottom: 8 }}>
          OFFLINE · last seen <Ago tsMs={item.ts_ms} />
        </div>
      )}
      <HeroBarRow label="SOC" frac={soc != null ? soc / 100 : 0}
        text={socLabel(item)} color={socColor(soc, connected)} />
      <HeroBarRow label="CAPACITY" frac={capFrac ?? 0}
        text={capFrac != null ? `${Math.round(capFrac * 100)}%` : "—"} color="var(--text-3)" />
      <HeroBarRow label="HEALTH" frac={soh != null ? soh / 100 : 0}
        text={soh != null ? `${Math.round(soh)}%` : "—"} color={sohColor(soh)} />
    </div>
  );
}

function BoardHeader() {
  return (
    <div style={{ display: "grid", gridTemplateColumns: BOARD_COLUMNS, gap: 10,
      padding: "8px 14px", borderBottom: "1px solid var(--border)" }}>
      <span className="eyebrow">Pack</span>
      <span className="eyebrow">Capacity</span>
      <span className="eyebrow">Health</span>
      <span className="eyebrow">Temp</span>
      <span className="eyebrow">Cycles</span>
      <span className="eyebrow">Trend</span>
      <span className="eyebrow">Status</span>
    </div>
  );
}

function BoardRow({ item, connected, points, unit }: {
  item: FleetItem; connected: boolean; points: HistPoint[] | undefined; unit: TempUnit;
}) {
  const status = packStatus(item, connected);
  // Last-known SOC survives the disconnect (see HeroPackCard) — socColor mutes
  // it to var(--text-4) so a stale bar never reads as a live one.
  const soc = item.soc;
  const soh = item.soh;
  const readyAtMs = status === "charging" ? packReadyAtMs({ item, connected }) : null;
  // A parked pack's recharge-by date holds while it is out of range.
  const rechargeByMs = status === "charging" ? null : packRechargeByMs(item);
  return (
    <div style={{ display: "grid", gridTemplateColumns: BOARD_COLUMNS, gap: 10,
      alignItems: "center", padding: "10px 14px", borderBottom: "1px solid var(--border)",
      opacity: connected ? 1 : 0.55 }}>
      <span className="mono" style={{ fontSize: 12, overflow: "hidden", textOverflow: "ellipsis",
        whiteSpace: "nowrap" }}>
        {item.alias ?? item.address}
      </span>
      <div style={{ display: "flex", alignItems: "center", gap: 8 }}>
        <span style={{ flex: 1 }}>
          <Bar frac={soc != null ? soc / 100 : 0} color={socColor(soc, connected)} />
        </span>
        <span className="mono" style={{ fontSize: 11, width: 38, textAlign: "right",
          color: connected ? "var(--text-2)" : "var(--text-4)" }}>
          {socLabel(item)}
        </span>
        <span className="mono" style={{ fontSize: 10, color: "var(--text-4)", whiteSpace: "nowrap" }}>
          {bmsShort(item)}
        </span>
      </div>
      <span className="mono" style={{ fontSize: 11, color: sohColor(soh) }}>
        {soh != null ? `${Math.round(soh)}%` : "—"}
      </span>
      <span className="mono" style={{ fontSize: 11, color: "var(--text-3)" }}>
        {item.temp_c != null ? formatTemp(item.temp_c, unit) : "—"}
      </span>
      <span className="mono" style={{ fontSize: 11, color: "var(--text-3)" }}>
        {item.cycles ?? "—"}
      </span>
      <Sparkline points={points} />
      <span style={{ display: "flex", flexDirection: "column", gap: 3, alignItems: "flex-start" }}>
        <Chip tone={STATUS_COLOR[status]}>{STATUS_TAG[status]}</Chip>
        {readyAtMs != null && (
          <span className="mono" style={{ fontSize: 10, color: "var(--text-3)", whiteSpace: "nowrap" }}>
            <ChargeLeft readyAtMs={readyAtMs} short />
          </span>
        )}
        {rechargeByMs != null && (
          <span className="mono" style={{ fontSize: 10, color: "var(--text-3)" }}>
            <RechargeBy byMs={rechargeByMs} stacked />
          </span>
        )}
        {!connected && (
          <span className="mono" style={{ fontSize: 10, color: "var(--text-4)" }}>
            <Ago tsMs={item.ts_ms} />
          </span>
        )}
      </span>
    </div>
  );
}

/** A base the phone's roster lists that has no packs: one muted line under the board. It has
 *  no pack, so it is in no summary tile. */
function EmptyBaseRow({ base }: { base: Base }) {
  return (
    <div style={{ display: "flex", alignItems: "center", gap: 10, padding: "10px 14px",
      borderBottom: "1px solid var(--border)", color: "var(--text-4)" }}>
      {/* Left-aligned: on a phone the board scrolls sideways, and a chip pushed to the far
          right would sit off screen. */}
      <span className="mono" style={{ fontSize: 12, whiteSpace: "nowrap" }}>Base {base.id}</span>
      <span style={{ whiteSpace: "nowrap" }}><Chip tone="var(--text-4)">NO BATTERIES</Chip></span>
      <span className="mono" style={{ fontSize: 11, whiteSpace: "nowrap" }}>0% · disconnected</span>
    </div>
  );
}

export function HealthView({ data, heroBase, unit, mobile }: {
  data: FleetData; heroBase: Base | null; unit: TempUnit; mobile: boolean;
}) {
  // 24 h sparkline history is consumed ONLY by this view, so the hook lives
  // here (not in App): sessions parked on Command never poll /web/history, and
  // the visibility-gated 180 s poll stops when the view unmounts on nav switch.
  // Remounting on re-entry re-fires the hook's immediate initial fetch.
  const history = useHistory();
  // Memoized on the actual inputs — items/staleAddrs are identity-stable in
  // useFleetData, so these only recompute when the fleet really changed.
  const summary = useMemo(
    () => healthSummary(data.items, data.staleAddrs), [data.items, data.staleAddrs]);
  const board = useMemo(
    () => healthBoardOrder(data.items, data.staleAddrs), [data.items, data.staleAddrs]);

  // Roster bases with no packs (GET /web/bases), in fleet order.
  const emptyBases = useMemo(
    () => groupBases(data.items, data.staleAddrs, data.rosterBases, data.dailyDriver).filter((b) => b.empty),
    [data.items, data.staleAddrs, data.rosterBases, data.dailyDriver]);

  const heroReadyAtMs = heroBase ? baseReadyAtMs(heroBase) : null;

  const boardTable = (
    <div>
      <BoardHeader />
      {board.map((item) => (
        <BoardRow key={item.address} item={item} connected={!data.staleAddrs.has(item.address)}
          points={history.get(item.address)} unit={unit} />
      ))}
      {emptyBases.map((b) => <EmptyBaseRow key={b.id} base={b} />)}
    </div>
  );

  return (
    <div style={{ display: "flex", flexDirection: "column", gap: 16 }}>
      <div style={{ display: "grid", gridTemplateColumns: mobile ? "1fr 1fr" : "repeat(4, 1fr)",
        gap: 12 }}>
        <StatTile label="PACKS READY" value={`${summary.ready}/${data.items.length}`}
          sub={lastKnownNote(summary.readyStale)} />
        <StatTile label="NEED RECHARGE" value={String(summary.needRecharge)}
          sub={lastKnownNote(summary.needRechargeStale)} />
        <StatTile label="DEGRADED" value={String(summary.degraded)} />
        <StatTile label="FLEET CAPACITY" value={`${Math.round(summary.capacityPct)}%`}
          sub={lastKnownNote(summary.staleCounted)} />
      </div>

      {heroBase && (
        <div className="card">
          <div className="eyebrow" style={{ marginBottom: 12 }}>
            {HERO_HEADING[heroBase.status]} · Base {heroBase.id}
            {heroReadyAtMs != null && <> · <ChargeLeft readyAtMs={heroReadyAtMs} /></>}
          </div>
          <div style={{ display: "flex", gap: 24, flexWrap: "wrap" }}>
            {heroBase.packs.map((p) => <HeroPackCard key={p.item.address} pack={p} />)}
          </div>
        </div>
      )}

      <div className="card" style={{ padding: 0 }}>
        {mobile ? (
          <div style={{ overflowX: "auto" }}>
            <div style={{ minWidth: 720 }}>{boardTable}</div>
          </div>
        ) : boardTable}
      </div>
    </div>
  );
}
