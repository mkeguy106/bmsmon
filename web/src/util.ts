/** Compact "time ago" for a past epoch-ms relative to [now]. */
export function relAgo(ms: number, now: number): string {
  const s = Math.max(0, Math.round((now - ms) / 1000));
  if (s < 45) return "just now";
  const m = Math.round(s / 60);
  if (m < 60) return `${m}m ago`;
  const h = Math.round(m / 60);
  if (h < 24) return `${h}h ago`;
  return `${Math.round(h / 24)}d ago`;
}

/**
 * Return [prev] unchanged when [next] has identical membership, else [next].
 * Keeps a recomputed Set's OBJECT IDENTITY stable across ticks so memo chains
 * keyed on it (deriveAlerts, groupBases, …) don't cascade when nothing changed.
 */
export function stableSet<T>(prev: Set<T>, next: Set<T>): Set<T> {
  if (prev === next) return prev;
  if (prev.size !== next.size) return next;
  for (const v of next) if (!prev.has(v)) return next;
  return prev;
}

/** A time to full under a minute. The phone sends 0 while a pack is estimated full and its
 *  charger still delivers; every display then says "finishing" instead of going blank. */
export function isFinishing(min: number | null | undefined): min is number {
  return min != null && Number.isFinite(min) && min >= 0 && min < 1;
}

/** "~2h 14m to full", or "finishing" under a minute. */
export function etaToFull(min: number): string {
  return isFinishing(min) ? "finishing" : `~${fmtEta(min)} to full`;
}

/** Compact "2h 14m" / "45m" for a minutes estimate (clamped at 0). */
export function fmtEta(minutes: number): string {
  const t = Math.max(0, Math.round(minutes));
  const h = Math.floor(t / 60);
  const m = t % 60;
  return h > 0 ? `${h}h ${m}m` : `${m}m`;
}
