import type { Base, BasePack, BaseStatus } from "../fleet";
import { Ago } from "../../components/Ago";
import { baseLastSeenMs } from "../fleet";
import { Bar, Chip } from "./Atoms";
import { socColor, sohColor } from "../colors";
import { bmsShort, socLabel } from "../../estimate";
import { baseReadyAtMs, baseRechargeByMs } from "../model/recharge";
import { ChargeLeft } from "./ChargeLeft";
import { RechargeBy } from "./RechargeBy";

const STATUS_DOT: Record<BaseStatus, string> = {
  "in-use": "var(--ok)",
  charging: "var(--warn)",
  backup: "var(--ok)",
  spares: "var(--text-4)",
  offline: "var(--text-4)",
};
const STATUS_TAG: Record<BaseStatus, string> = {
  "in-use": "IN USE",
  charging: "CHARGING",
  backup: "BACKUP",
  spares: "SPARES",
  offline: "OFFLINE",
};

function PackRow({ pack, onStage }: { pack: BasePack; onStage: () => void }) {
  const { item, letter, connected } = pack;
  const soc = item.soc;
  return (
    <button
      type="button"
      onClick={onStage}
      title={connected ? undefined : "Last-known reading: this pack is not reporting"}
      style={{
        display: "flex", alignItems: "center", gap: 8, width: "100%",
        padding: "6px 4px", border: "none", borderRadius: 6, background: "transparent",
        color: "inherit", cursor: "pointer", font: "inherit", textAlign: "left",
        opacity: connected ? 1 : 0.55,
      }}
      onMouseEnter={(e) => { e.currentTarget.style.background = "var(--hover)"; }}
      onMouseLeave={(e) => { e.currentTarget.style.background = "transparent"; }}
    >
      <span className="mono" style={{ fontSize: 11, width: 12, color: "var(--text-3)" }}>{letter}</span>
      {/* An offline pack keeps its LAST-KNOWN SOC, muted (WEB-29). */}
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
      <span style={{ width: 8, height: 8, borderRadius: "50%", background: sohColor(item.soh) }}
        title={item.soh != null ? `SOH ${Math.round(item.soh)}%` : "SOH —"} />
    </button>
  );
}

/** A base the phone's roster lists that has no packs. Nothing to stage, so nothing to tap:
 *  a quiet card saying so, with no status dot colour and no last-seen time. */
function EmptyBaseCard({ base }: { base: Base }) {
  return (
    <div className="card" style={{ padding: 12, border: "1px solid var(--border)" }}>
      <div style={{ display: "flex", alignItems: "center", gap: 8, marginBottom: 8 }}>
        <span style={{ width: 9, height: 9, borderRadius: "50%", boxSizing: "border-box",
          border: "1px solid var(--text-4)" }} />
        <span className="mono" style={{ fontSize: 12, fontWeight: 600, flex: 1, color: "var(--text-3)" }}>
          Base {base.id}
        </span>
        <Chip tone="var(--text-4)">NO BATTERIES</Chip>
      </div>
      <div className="mono" style={{ fontSize: 11, color: "var(--text-4)", padding: "0 4px" }}>
        0% · disconnected
      </div>
    </div>
  );
}

export function CommandFleetRail({ bases, stageBaseId, onStage }: {
  bases: Base[]; stageBaseId: string; onStage: (id: string) => void;
}) {
  return (
    <div style={{ width: "100%", display: "flex", flexDirection: "column",
      gap: 12, overflowY: "auto", padding: "2px 2px 12px" }}>
      <div className="eyebrow" style={{ padding: "0 4px" }}>Fleet</div>
      {bases.map((base) => {
        if (base.empty) return <EmptyBaseCard key={base.id} base={base} />;
        const staged = base.id === stageBaseId;
        const readyAtMs = baseReadyAtMs(base);
        const rechargeByMs = baseRechargeByMs(base);
        return (
          <div key={base.id} className="card" style={{ padding: 12,
            border: staged ? "1px solid var(--border-strong)" : "1px solid var(--border)" }}>
            <button
              type="button"
              onClick={() => onStage(base.id)}
              style={{
                display: "flex", alignItems: "center", gap: 8, width: "100%",
                padding: 0, marginBottom: 8, border: "none", background: "transparent",
                color: "inherit", cursor: "pointer", font: "inherit", textAlign: "left",
              }}
            >
              <span style={{ width: 9, height: 9, borderRadius: "50%", background: STATUS_DOT[base.status] }} />
              <span className="mono" style={{ fontSize: 12, fontWeight: 600, flex: 1 }}>Base {base.id}</span>
              {staged && <Chip tone="var(--text)">Stage</Chip>}
              <Chip tone={STATUS_DOT[base.status]}>{STATUS_TAG[base.status]}</Chip>
            </button>
            <div style={{ display: "flex", flexDirection: "column", gap: 2 }}>
              {base.packs.map((p) => (
                <PackRow key={p.item.address} pack={p} onStage={() => onStage(base.id)} />
              ))}
            </div>
            {readyAtMs != null && (
              <div className="mono" style={{ fontSize: 10, color: "var(--text-3)", marginTop: 6 }}>
                <ChargeLeft readyAtMs={readyAtMs} />
              </div>
            )}
            {rechargeByMs != null && readyAtMs == null && (
              <div className="mono" style={{ fontSize: 10, color: "var(--text-3)", marginTop: 6 }}>
                <RechargeBy byMs={rechargeByMs} />
              </div>
            )}
            {base.status === "offline" && baseLastSeenMs(base) != null && (
              <div className="mono" style={{ fontSize: 10, color: "var(--text-4)", marginTop: 6 }}>
                last seen <Ago tsMs={baseLastSeenMs(base)!} />
              </div>
            )}
          </div>
        );
      })}
    </div>
  );
}
