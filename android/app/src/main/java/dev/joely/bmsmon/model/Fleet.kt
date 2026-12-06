package dev.joely.bmsmon.model

/**
 * Poll cadences. The stage rate is set to match the official Redodo app: an HCI capture of Redodo
 * actively viewing one battery's live detail page showed it polls `0x13` status every ~1.5 s
 * (mean 1.487 s, range 1.43–1.53 s, rock-steady). See docs/ble-connectivity-investigation.md.
 */
const val STAGE_POLL_MS = 1500L
const val SLOW_POLL_MS = 10_000L

/** Default minutes the active (discharging) base holds the stage after its last discharge. */
const val DEFAULT_STAGE_HOLD_MIN = 15
val STAGE_HOLD_OPTIONS_MIN = listOf(5, 10, 15, 30, 60)

/** How long a manual pin holds the stage. */
const val PIN_HOLD_MS = 30 * 60 * 1000L

/**
 * Power (W) at which the inner wattage ring reads "full", per pack. Calibrated from real
 * usage logging on the 2012 daily driver. With a fuller log (~96 k samples, ~5.5 k discharge):
 * per-pack discharge is p50 ~53 W, p90 ~127 W, p95 ~164 W, p99 ~341 W, with brief hard-pull
 * spikes to ~882 W (67 A). 300 W (≈p98) keeps everyday cruising expressive on the ring while
 * only genuine hard pulls peg it — the exact wattage always stays in the numeric readout, so a
 * pegged ring never hides the real draw. (Earlier, sparser data read p99 ~259 W → was 250 W.)
 */
const val POWER_RING_FULL_W = 300f

/** What's on the main stage: a whole base (2 packs) or a single battery. */
sealed interface StageTarget {
    data class Base(val groupId: String) : StageTarget
    data class Single(val address: String) : StageTarget
}

fun StageTarget.addresses(roster: Roster): Set<String> = when (this) {
    is StageTarget.Base -> roster.groupById(groupId)?.targets?.map { it.address }?.toSet() ?: emptySet()
    is StageTarget.Single -> setOf(address)
}

data class StageInputs(
    val fleet: Map<String, BatteryStatus>,
    val dailyDriverId: String,
    val dynamicEnabled: Boolean,
    val manualStage: StageTarget?,
    val manualPinnedAt: Long,
    val lastDischargeAt: Map<String, Long>,
    val holdMs: Long,
    val current: StageTarget,
    val now: Long,
    val groups: List<BatteryGroup>,
    /**
     * The seize level ([seizeThresholdFor]) when alerts and "Pull low packs to stage" are both on,
     * else null; see [seizeCandidate] for who may seize. The engine fills it from
     * [StageConfig.seizeThreshold] — pushed by the ViewModel, or rebuilt from the persisted
     * settings by the headless restore plan.
     */
    val seizeThreshold: Int? = null,
)

/** The group that owns [address] (case-insensitive), or null if it's ungrouped. */
private fun groupForAddress(groups: List<BatteryGroup>, address: String): BatteryGroup? =
    groups.firstOrNull { g -> g.targets.any { it.address.equals(address, ignoreCase = true) } }

/**
 * Resolve which target owns the stage:
 *  - a low pack's seize wins ([seizeCandidate]: never off a base in use, never while charging);
 *  - then a manual pin (permanently if dynamic is off, else for PIN_HOLD_MS);
 *  - otherwise dynamic:
 *      1. a base discharging right now (the active chair),
 *      2. a base that discharged within [holdMs] keeps the stage even if it's now idle OR
 *         briefly out of BLE range (you're still using it),
 *      3. only once that hold expires, switch to a charging base if there is one,
 *      4. if everything is idle, don't change the stage at all.
 *  Daily driver breaks ties.
 */
fun resolveStage(i: StageInputs): StageTarget {
    // Low-pack safety override (UI-19 rules — see seizeCandidate): a low pack pulls the stage to its
    // base ahead of a manual pin, so a pack draining too low can't sit hidden off-stage. When it
    // recovers (or starts charging) this branch yields and normal pin/auto resolution takes back over.
    seizeCandidate(i)?.let { addr ->
        val g = groupForAddress(i.groups, addr)
        return if (g != null) StageTarget.Base(g.id) else StageTarget.Single(addr)
    }
    i.manualStage?.let { pin ->
        if (!i.dynamicEnabled) return pin
        if (i.now - i.manualPinnedAt < PIN_HOLD_MS) return pin
    }
    if (!i.dynamicEnabled) return i.current

    fun pick(act: GroupActivity): BatteryGroup? {
        val matches = i.groups.filter { groupActivity(it, i.fleet) == act }
        if (matches.isEmpty()) return null
        return matches.firstOrNull { it.id == i.dailyDriverId } ?: matches.first()
    }

    // 1. discharging right now = the active chair
    pick(GroupActivity.Discharging)?.let { return StageTarget.Base(it.id) }

    // 2. hold: most recent discharge within the window keeps the stage (idle or out of range)
    i.groups
        .mapNotNull { g -> i.lastDischargeAt[g.id]?.let { ts -> g to ts } }
        .filter { i.now - it.second < i.holdMs }
        .maxByOrNull { it.second }
        ?.let { return StageTarget.Base(it.first.id) }

    // 3. hold expired, nothing discharging -> a charging base may take over
    pick(GroupActivity.Charging)?.let { return StageTarget.Base(it.id) }

    // 4. everything idle -> leave the stage where it is
    return i.current
}

/**
 * The pack the low-pack seize pulls onto the stage, or null (UI-19).
 *  - Candidates: reachable packs at or below [StageInputs.seizeThreshold] that are not charging. A
 *    pack taking charge is not draining, so there is nothing to warn about: its capacity
 *    notification is suppressed too. Regen — charge-direction current within [REGEN_WINDOW_MS] of
 *    its base discharging — is driving, not charging, and still counts.
 *  - The seize never displaces a base in use ([inUseGroupIds]): while any base is in use, only packs
 *    on a base in use may seize. That keeps the case the seize exists for — a low in-use base
 *    overriding a manual pin — and stops an idle spare on the shelf from taking the stage away from
 *    the chair being driven. Every discharging base is in use, so a draining pack on a second
 *    discharging base can't stay hidden off-stage.
 *  - Lowest SOC wins; the daily driver, then the address, break ties.
 */
internal fun seizeCandidate(i: StageInputs): String? {
    val thr = i.seizeThreshold ?: return null
    val inUse = inUseGroupIds(i)
    return i.fleet.entries
        .mapNotNull { (addr, s) ->
            val t = s.telemetry?.takeIf { s.reachable && it.soc <= thr } ?: return@mapNotNull null
            val g = groupForAddress(i.groups, addr)
            if (inUse.isNotEmpty() && g?.id !in inUse) return@mapNotNull null
            if (chargingNotRegen(t, g?.let { i.lastDischargeAt[it.id] }, i.now)) return@mapNotNull null
            addr to t.soc
        }
        .minWithOrNull(
            compareBy<Pair<String, Float>> { it.second }
                .thenByDescending { groupForAddress(i.groups, it.first)?.id == i.dailyDriverId }
                .thenBy { it.first },
        )
        ?.first
}

/** The bases in use: every base discharging now; if none is, the one with the newest discharge
 *  strictly inside the stage hold — the hold rule of [resolveStage]. Empty when nothing is in use. */
private fun inUseGroupIds(i: StageInputs): Set<String> {
    val discharging = i.groups.filter { groupActivity(it, i.fleet) == GroupActivity.Discharging }.map { it.id }.toSet()
    if (discharging.isNotEmpty()) return discharging
    return setOfNotNull(
        i.groups
            .mapNotNull { g -> i.lastDischargeAt[g.id]?.let { g to it } }
            .filter { i.now - it.second < i.holdMs }
            .maxByOrNull { it.second }
            ?.first?.id,
    )
}

/**
 * Charging, and not regen. A superset of [isRegen] on purpose: any charge-direction state or current
 * within [REGEN_WINDOW_MS] of the base discharging counts as regen here, with no [REGEN_EPS] floor, so a
 * low pack on a chair being driven errs toward seizing. Do not tighten it to match [isRegen].
 */
private fun chargingNotRegen(t: Telemetry, groupLastDischargeAt: Long?, now: Long): Boolean {
    val charging = t.state == BatteryState.Charging || t.current > CURRENT_EPS
    val regen = groupLastDischargeAt != null && now - groupLastDischargeAt < REGEN_WINDOW_MS
    return charging && !regen
}

/**
 * Per-battery fleet status, keyed by address in the ViewModel. [etaFullMin] is the engine-computed
 * time-to-full estimate for this pack's latest sample — computed ONCE per poll in MonitorEngine
 * (the same value that is uploaded to the cloud) and only displayed by the UI, so the stage and
 * the telemetry stream can never diverge.
 */
data class BatteryStatus(
    val telemetry: Telemetry? = null,
    val reachable: Boolean = false,
    val etaFullMin: Float? = null,
    /** Discharge-remaining estimate for the latest sample — engine-computed once per poll,
     *  same single-writer pattern as [etaFullMin]. Null while charging or with no capacity. */
    val range: PackRange? = null,
    /** When this parked pack should be recharged (wall-clock ms, [rechargeByMs]): engine-computed
     *  once per poll and uploaded as the same value. Null for the daily driver and while charging. */
    val rechargeByMs: Long? = null,
    /** `SystemClock.elapsedRealtime()` of this pack's last PARSED frame this monitoring session;
     *  null for a restored seed or a pack not heard from yet. Stamped only by MonitorEngine.onPoll
     *  (UI-16) and never persisted, so nothing restored from settings can ever read LIVE. */
    val lastFrameAtElapsedMs: Long? = null,
    /** Poll cadence in force when that frame arrived (stage vs background) — the window
     *  [freshness] judges it by, so a pack just promoted to the stage isn't called STALE before
     *  its first fast poll. */
    val frameIntervalMs: Long = SLOW_POLL_MS,
)

/**
 * Mark [disabled] packs unreachable (and clear their regen flags) in one synchronous step, so
 * reachability has a single writer: a just-disconnected pack can never transiently render as
 * connected while its BLE worker is still tearing down. Address comparison is case-insensitive.
 * Last-known telemetry is kept so the pack still renders (dimmed) as DISCONNECTED.
 */
fun applyDisabled(
    fleet: Map<String, BatteryStatus>,
    regenAddrs: Set<String>,
    disabled: Set<String>,
): Pair<Map<String, BatteryStatus>, Set<String>> {
    val norm = disabled.map { it.uppercase() }.toSet()
    val nextFleet = fleet.mapValues { (addr, s) ->
        if (s.reachable && addr.uppercase() in norm) s.copy(reachable = false) else s
    }
    val nextRegen = regenAddrs.filterNot { it.uppercase() in norm }.toSet()
    return nextFleet to nextRegen
}

enum class GroupActivity { Discharging, Charging, Idle, Unknown }

private const val CURRENT_EPS = 0.05f

// Regen / current dump: a brief charge-direction current while the pack was discharging
// moments ago (active driving) — distinct from steady charging (parked on a charger).
// Validated against real driving: 34 captured regen bursts ran 1.0–22.3 A (up to ~297 W),
// cleanly separated from the noise floor, so EPS=0.1 A never marginally misfires and the 30 s
// window correctly ties each burst to active driving. Left as-is.
const val REGEN_EPS = 0.1f
const val REGEN_WINDOW_MS = 30_000L

/**
 * True when [t] shows charge-direction current but the pack's base discharged within the
 * last [REGEN_WINDOW_MS] — i.e. regenerative braking dumping current in mid-use, not a
 * steady charge. [groupLastDischargeAt] is the base's last-seen-discharging timestamp.
 */
fun isRegen(t: Telemetry, groupLastDischargeAt: Long?, now: Long): Boolean =
    t.current > REGEN_EPS && groupLastDischargeAt != null && (now - groupLastDischargeAt) < REGEN_WINDOW_MS

/**
 * One pack on the stage, with its live regen flag. [connected] is false when the pack has no reading
 * from THIS session that may drive the stage (unreachable, only the restored seed, or silent past
 * [STALE_MAX_MS] — see [freshness]) — the stage then shows it as DISCONNECTED instead of a
 * misleading 0%/low-battery state. [telemetry] is the last-known reading when present.
 */
data class StageItem(
    val telemetry: Telemetry,
    val regen: Boolean,
    val connected: Boolean = true,
    val etaFullMin: Float? = null,
    val range: PackRange? = null,
    /** Non-null when [connected] but STALE (UI-16): this session's last reading, older than the
     *  pack's live window — the stage keeps the number but mutes it and says how old it is. */
    val staleAgeMs: Long? = null,
)

/**
 * The stage's base-level discharge line ("~37–50 mi · ~9–13h use · ~5–9 days"), or null when it
 * doesn't apply: empty stage, any staged pack disconnected (no fake numbers — DISCONNECTED
 * semantics), or any pack without an estimate (charging: the recharge ETA owns the slot).
 * Min across packs: the weaker pack of a series pair ends the trip.
 */
fun stageRangeLine(items: List<StageItem>): String? {
    if (items.isEmpty() || items.any { !it.connected }) return null
    val ranges = items.map { it.range ?: return null }
    return formatRangeLine(minRange(ranges))
}

fun hasReachable(group: BatteryGroup, fleet: Map<String, BatteryStatus>): Boolean =
    group.targets.any { fleet[it.address]?.reachable == true }

/** Activity of a base, derived from its reachable batteries' BMS state (current as backup). */
fun groupActivity(group: BatteryGroup, fleet: Map<String, BatteryStatus>): GroupActivity {
    val tele = group.targets.mapNotNull { t ->
        fleet[t.address]?.takeIf { it.reachable }?.telemetry
    }
    if (tele.isEmpty()) return GroupActivity.Unknown
    if (tele.any { it.state == BatteryState.Discharging || it.current < -CURRENT_EPS }) return GroupActivity.Discharging
    if (tele.any { it.state == BatteryState.Charging || it.current > CURRENT_EPS }) return GroupActivity.Charging
    return GroupActivity.Idle
}

fun GroupActivity.isActive(): Boolean = this == GroupActivity.Discharging || this == GroupActivity.Charging
