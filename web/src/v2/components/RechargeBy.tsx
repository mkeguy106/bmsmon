import { useNow } from "../../useNow";
import { rechargeByLabel, rechargeDue } from "../model/recharge";

/**
 * A parked base's or pack's recharge-by line (model/recharge.ts): "recharge by Jan 15, 2027",
 * or "recharge now" in the warning colour once the date has come. [stacked] puts the date on
 * its own line, for a narrow column. Owns its clock tick.
 */
export function RechargeBy({ byMs, stacked = false }: { byMs: number; stacked?: boolean }) {
  const now = useNow(60_000);
  const label = rechargeByLabel(byMs, now);
  if (rechargeDue(byMs, now)) return <span style={{ color: "var(--warn)", fontWeight: 600 }}>{label}</span>;
  if (!stacked) return <span>{label}</span>;
  const date = label.slice("recharge by ".length);
  return <span style={{ whiteSpace: "nowrap" }}>recharge by<br />{date}</span>;
}
