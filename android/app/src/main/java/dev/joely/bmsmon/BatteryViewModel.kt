package dev.joely.bmsmon

import android.app.Application
import android.os.SystemClock
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.joely.bmsmon.ble.hasBlePermissions
import dev.joely.bmsmon.monitor.MonitoringService
import dev.joely.bmsmon.sensor.AmbientLightSensor
import dev.joely.bmsmon.data.PackHealth
import dev.joely.bmsmon.data.SettingsStore
import dev.joely.bmsmon.data.buildPackHealth
import dev.joely.bmsmon.data.formatDbSizeMb
import dev.joely.bmsmon.ble.profile.BatteryProfile
import dev.joely.bmsmon.ble.profile.ProfileRegistry
import dev.joely.bmsmon.cloud.CloudJson
import dev.joely.bmsmon.cloud.UploadStatus
import dev.joely.bmsmon.ble.profile.RedodoBekenProfile
import dev.joely.bmsmon.model.ACK_REARM_MARGIN_PCT
import dev.joely.bmsmon.model.AlertConfig
import dev.joely.bmsmon.model.AlertKind
import dev.joely.bmsmon.model.BatteryGroup
import dev.joely.bmsmon.model.BatteryState
import dev.joely.bmsmon.model.GaugeSide
import dev.joely.bmsmon.model.TempRank
import dev.joely.bmsmon.model.TempSide
import dev.joely.bmsmon.model.TempThresholds
import dev.joely.bmsmon.model.TempZone
import dev.joely.bmsmon.model.pickStageAlert
import dev.joely.bmsmon.model.RangeParams
import dev.joely.bmsmon.model.CAP_SEVERITY_CRITICAL
import dev.joely.bmsmon.model.CAP_SEVERITY_WARNING
import dev.joely.bmsmon.model.DEFAULT_DIM_LEVEL
import dev.joely.bmsmon.model.SEVERITY_NONE
import dev.joely.bmsmon.model.nextChargeHold
import dev.joely.bmsmon.model.tempSeverity
import dev.joely.bmsmon.model.TempUnit
import dev.joely.bmsmon.model.formatDelta
import dev.joely.bmsmon.model.tempMarginToCutoffC
import dev.joely.bmsmon.model.tempZone
import dev.joely.bmsmon.model.BatteryStatus
import dev.joely.bmsmon.model.DEFAULT_GROUP_ID
import dev.joely.bmsmon.model.DEFAULT_ROSTER
import dev.joely.bmsmon.model.DEFAULT_SEIZE_SOC
import dev.joely.bmsmon.model.PhoneAlertLocal
import dev.joely.bmsmon.model.isPhoneAlertLevel
import dev.joely.bmsmon.model.phoneAlertEditable
import dev.joely.bmsmon.model.shouldEnqueuePhoneAlert
import dev.joely.bmsmon.model.DEFAULT_STAGE_HOLD_MIN
import dev.joely.bmsmon.model.Freshness
import dev.joely.bmsmon.model.GroupActivity
import dev.joely.bmsmon.model.PackSoc
import dev.joely.bmsmon.model.Roster
import dev.joely.bmsmon.model.StageConfig
import dev.joely.bmsmon.model.StageItem
import dev.joely.bmsmon.model.StageTarget
import dev.joely.bmsmon.model.Telemetry
import dev.joely.bmsmon.model.addBattery
import dev.joely.bmsmon.model.addGroup
import dev.joely.bmsmon.model.addresses
import dev.joely.bmsmon.model.allTargets
import dev.joely.bmsmon.model.assignGroup
import dev.joely.bmsmon.model.batteryAt
import dev.joely.bmsmon.model.decisionView
import dev.joely.bmsmon.model.drivesAlerts
import dev.joely.bmsmon.model.heldCapAcks
import dev.joely.bmsmon.model.evalStageAlert
import dev.joely.bmsmon.model.freshness
import dev.joely.bmsmon.model.freshnessLabels
import dev.joely.bmsmon.model.groupActivity
import dev.joely.bmsmon.model.groupById
import dev.joely.bmsmon.model.groupViews
import dev.joely.bmsmon.model.removeBattery
import dev.joely.bmsmon.model.renameBattery
import dev.joely.bmsmon.model.renameGroup
import dev.joely.bmsmon.model.normalizeSeizeSoc
import dev.joely.bmsmon.model.seizeThresholdFor
import dev.joely.bmsmon.model.targetFor
import dev.joely.bmsmon.ui.theme.DefaultAccent
import dev.joely.bmsmon.ui.theme.DefaultPower
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

enum class Screen { Home, Settings, Detail, History, Review, Timeline }
enum class Mode { Dark, Light }
enum class SortKey { Activity, Soc, Base }
enum class FilterKey { ReachableOnly, ActiveOnly, ByBase, DailyDriverOnly }

/** Every selectable low-battery alert level, most severe last (full 5% ladder). */
val ALERT_THRESHOLDS =
    listOf(95, 90, 85, 80, 75, 70, 65, 60, 55, 50, 45, 40, 35, 30, 25, 20, 15, 10, 5)

/** Levels enabled on a fresh install (the original low set; high marks default OFF). */
val DEFAULT_THRESHOLDS = listOf(30, 25, 20, 15, 10, 5)

/** Default critical tier (red / fast pulse). User-configurable. */
const val DEFAULT_CRITICAL_THRESHOLD = 15

/** Throttle for writing the last-known telemetry snapshot to disk while monitoring. */
private const val TELE_SAVE_INTERVAL_MS = 15_000L

/** How often the freshness ticker re-checks what the stage renders (it publishes only on change). */
private const val FRESHNESS_TICK_MS = 1_000L

/**
 * The resolved low-battery alert for the current stage. [flashing] drives the screen wash;
 * [activeThreshold] is the most-severe crossed level; [target] is the stage it was computed for,
 * so an ACKNOWLEDGE that lands after the stage moved on can be recognised and dropped
 * ([UiState.withAcknowledged]).
 */
data class StageAlert(
    val flashing: Boolean,
    val critical: Boolean,
    val lowSoc: Int,
    val activeThreshold: Int?,
    val target: StageTarget,
    val kind: AlertKind = AlertKind.CAPACITY,
    val headline: String = "BATTERY CAPACITY",
    val detail: String = "",
    val tempAckKey: String? = null,
    val tempActive: Boolean = false,
    /** A condition is present (flashing OR acknowledged). Drives the persistent ack'd strip. */
    val present: Boolean = false,
)

data class UiState(
    val screen: Screen = Screen.Home,
    val mode: Mode = Mode.Dark,                 // effective (rendered) theme
    val appearance: Appearance = Appearance.System,
    val autoLuxThreshold: Float = DEFAULT_AUTO_LUX,
    val currentLux: Float? = null,
    val hasLightSensor: Boolean = true,
    val accent: Color = DefaultAccent,
    val power: Color = DefaultPower,
    val monitoring: Boolean = false,
    val dailyDriverId: String = DEFAULT_GROUP_ID,
    val roster: Roster = DEFAULT_ROSTER,
    val fleet: Map<String, BatteryStatus> = emptyMap(),
    /** UI clock for freshness (UI-16): SystemClock.elapsedRealtime(), the same base as
     *  BatteryStatus.lastFrameAtElapsedMs. Advanced on every engine emission and by the VM's
     *  freshness ticker — only when something it renders changes (see [freshnessTick]). */
    val nowElapsedMs: Long = 0L,
    val dynamicStage: Boolean = true,
    val stageHoldMinutes: Int = DEFAULT_STAGE_HOLD_MIN,
    val manualStage: StageTarget? = null,
    val manualPinnedAt: Long = 0,
    val lastDischargeAt: Map<String, Long> = emptyMap(),
    val stageTarget: StageTarget = StageTarget.Base(DEFAULT_GROUP_ID),
    val pinned: Boolean = false,
    val regenAddrs: Set<String> = emptySet(),
    val disabled: Set<String> = emptySet(),
    val sortKey: SortKey = SortKey.Activity,
    val filters: Set<FilterKey> = emptySet(),
    val filterBaseId: String = DEFAULT_GROUP_ID,
    val logging: Boolean = false,
    val peakPowerW: Float = 0f,
    val peakCurrentA: Float = 0f,
    val dbSize: String = "",
    // low-battery alerts
    val alertsOn: Boolean = true,
    val enabledThresholds: Set<Int> = DEFAULT_THRESHOLDS.toSet(),
    val acknowledgedThresholds: Set<Int> = emptySet(),
    val criticalThreshold: Int = DEFAULT_CRITICAL_THRESHOLD,
    // When on (and alerts on), a reachable, non-charging pack at/below the seize level (`seizeSoc`)
    // seizes the main stage — over a manual pin, never off a base in use (UI-19, seizeCandidate) — so
    // a too-low pack can't hide off-stage.
    val seizeLowToStage: Boolean = true,
    val seizeSoc: Int = DEFAULT_SEIZE_SOC,
    /** The phone-battery alarm threshold shared with the server and the WebUI (last change wins). */
    val phoneAlert: PhoneAlertLocal = PhoneAlertLocal(),
    // temperature alerts (per-profile thresholds; unit reuses tempFahrenheit below)
    val tempAlertsEnabled: Boolean = true,
    val tempThresholdsByProfile: Map<String, TempThresholds> = emptyMap(),
    val acknowledgedTempKeys: Set<String> = emptySet(),
    // Charging-suppression hysteresis (UI-9): when the stage's lowest pack last read Charging,
    // and whether the latched hold is active (advanced on every engine emission via withChargeHold).
    val stageChargeLastAt: Long = 0,
    val stageChargeHold: Boolean = false,
    val showTempGauge: Boolean = true,
    val tempGaugeSide: GaugeSide = GaugeSide.LEFT,
    val cloudSyncAlerts: Boolean = true,
    val keepScreenOn: Boolean = true,
    // Mirrored from MonitorState (engine is the single writer): is the phone on external power and
    // above the low-battery latch? Gates keepScreenOn AND locked in App.kt — see PowerPolicy.
    val screenHoldAllowed: Boolean = false,
    val chargerFault: Boolean = false,    // mirrored from the engine; read-only line in Battery saver
    val tempFahrenheit: Boolean = true,
    val detailAddress: String? = null,
    val reviewAddress: String? = null,     // pack open in the Health & Usage Review screen
    val timelineSession: Long? = null,     // session open in the Session timeline drill-down
    // Which Home pager page is showing (0 = stage, 1 = all batteries). Remembered so the detail
    // screen's back button returns to the page you came from.
    val homePage: Int = 0,
    val locked: Boolean = false,
    val csvImported: Boolean = false,
    // Which system-info items to replicate at the top while locked (screen pinning hides the real
    // status bar). Per-item, all on by default.
    val lockShowTime: Boolean = true,
    val lockShowWifi: Boolean = true,
    val lockShowBattery: Boolean = true,
    /** Leaving locked mode asks for the phone's own unlock (spec 2026-12-03-lock-unlock-auth). */
    val lockRequireAuth: Boolean = false,
    // Settings › Battery saver. Defaults are a user decision: refresh-rate cap and GPS-pause on,
    // dimming OFF — the app's whole purpose is showing pack state clearly at a glance outdoors.
    val lockLowRefresh: Boolean = true,
    val lockDimScreen: Boolean = false,
    val lockDimLevel: Float = DEFAULT_DIM_LEVEL,
    val gpsPauseParked: Boolean = true,
    val cloudEnabled: Boolean = false,
    val apiBaseUrl: String? = null,
    val enrolled: Boolean = false,
    val gpsEnabled: Boolean = false,
    /**
     * Live cloud upload status, straight from the TelemetryReporter (not mirrored through the engine):
     * the queue, the sign-in and clock state, the holds, the re-send of local history, and the
     * all-time eviction (DATA-19) and server-fault skip (DATA-22) counters.
     */
    val cloud: UploadStatus = UploadStatus(),
    /** An enrollment is in flight (the Enroll buttons show progress and ignore taps). */
    val enrolling: Boolean = false,
    /** Why the last enrollment failed, in words the user can act on (DATA-25); null = none. */
    val enrollError: String? = null,
) {
    val isDark get() = mode == Mode.Dark
    val dailyDriver: BatteryGroup
        get() = roster.groupById(dailyDriverId) ?: BatteryGroup(dailyDriverId, dailyDriverId, emptyList())
    val stageGroupId: String? get() = (stageTarget as? StageTarget.Base)?.groupId

    /** The seize level, or null while the seize is off (alerts or "Pull low packs to stage" off).
     *  Shared rule with the headless restore (T1.2) — see seizeThresholdFor; which packs may seize
     *  at it is seizeCandidate's rule (Fleet.kt). */
    val seizeThreshold: Int? get() = seizeThresholdFor(alertsOn, seizeLowToStage, seizeSoc)

    /** The user's capacity ladder, as the alerts and the SOC severity colors read it. */
    val alertConfig: AlertConfig get() = AlertConfig(alertsOn, enabledThresholds, criticalThreshold)

    /** App-wide temperature unit (reuses the existing °C/°F preference). */
    val tempUnit: TempUnit get() = if (tempFahrenheit) TempUnit.F else TempUnit.C

    /** Battery profile backing the current stage (Redodo today); carries the temp envelope/defaults. */
    fun stageProfile(): BatteryProfile {
        val name = stageTarget.addresses(roster).firstOrNull()?.let { roster.batteryAt(it)?.advertisedName }
        return ProfileRegistry.profileFor(name) ?: RedodoBekenProfile
    }

    /** Resolved temperature thresholds for [profileId] — stored overrides, else the profile defaults. */
    fun tempThresholdsFor(profileId: String): TempThresholds =
        tempThresholdsByProfile[profileId]
            ?: (ProfileRegistry.all.firstOrNull { it.id == profileId } ?: RedodoBekenProfile)
                .tempEnvelope.defaults

    /** The 1–2 stage packs with their regen flags. A pack shows a number only when it is
     *  alert-driving ([drivesAlerts]) — its reading is from THIS session (UI-16): LIVE, or STALE with
     *  a known age (muted, "UPDATED Ns AGO"). The restored seed, packs silent past STALE_MAX_MS and
     *  absent packs read DISCONNECTED (no %), never as a live-looking number. */
    fun stageItems(): List<StageItem> {
        val targets = when (val t = stageTarget) {
            is StageTarget.Base -> roster.groupById(t.groupId)?.targets ?: emptyList()
            is StageTarget.Single -> roster.targetFor(t.address)?.let { listOf(it) } ?: emptyList()
        }
        return targets.map { tg ->
            val status = fleet[tg.address]
            val f = freshness(status, nowElapsedMs)
            val connected = f.drivesAlerts()   // implies reachable + telemetry
            val tel = status?.telemetry?.copy(name = tg.name)
                ?: Telemetry(tg.name, 0f, 0f, 0f, 0f, 0f, 0f, 0f)
            val regenFlag = f is Freshness.Live && tg.address in regenAddrs   // same rule as stageRegen
            // The ETA is computed by the engine (once per poll — the exact value that is uploaded)
            // and carried on BatteryStatus; the stage only displays it.
            val eta = if (connected) status?.etaFullMin else null
            val range = if (connected) status?.range else null
            StageItem(
                tel, regen = regenFlag, connected = connected, etaFullMin = eta, range = range,
                staleAgeMs = (f as? Freshness.Stale)?.ageMs,
            )
        }
    }

    /** True when any pack on the stage is currently dumping regen current. Regen is a momentary
     *  event, so only a LIVE pack counts — the ring of a STALE pack is muted ([stageItems]) and the
     *  header must agree with it. */
    val stageRegen: Boolean
        get() {
            fun regenerating(addr: String) =
                addr in regenAddrs && freshness(fleet[addr], nowElapsedMs) is Freshness.Live
            return when (val t = stageTarget) {
                is StageTarget.Base -> roster.groupById(t.groupId)?.targets?.any { regenerating(it.address) } ?: false
                is StageTarget.Single -> regenerating(t.address)
            }
        }

    val stageLabel: String
        get() = when (val t = stageTarget) {
            is StageTarget.Base -> roster.groupById(t.groupId)?.label ?: t.groupId
            is StageTarget.Single -> roster.batteryAt(t.address)?.alias ?: t.address
        }

    /** The header's activity word, decided on the same view the engine uses ([decisionView]): LIVE
     *  plus in-session STALE readings, never the restored seed or a pack silent past STALE_MAX. */
    val stageActivity: GroupActivity
        get() = (stageTarget as? StageTarget.Base)?.let {
            roster.groupById(it.groupId)?.let { g -> groupActivity(g, decisionView(fleet, nowElapsedMs)) }
        } ?: GroupActivity.Unknown

    /**
     * Low-battery alert for the stage, driven off its alert-driving packs' real telemetry — this
     * session's readings only (UI-16, see [stagePacks]): the restored seed never flashes, a STALE
     * low pack holds the alert it raised, a pack silent past STALE_MAX_MS drops out.
     * Mirrors the handoff state machine: the most-severe crossed (and un-acked) threshold
     * flashes; a charging low pack suppresses it; acks only count while still crossed.
     */
    fun stageAlert(): StageAlert {
        val none = StageAlert(false, false, 100, null, stageTarget)
        if (!monitoring) return none
        val packs = stagePacks()
        if (packs.isEmpty()) return none

        // --- capacity (existing low-battery behavior) ---
        val capEval = capacityEval(packs)
        // Suppressed while charging OR within the latched hold after charging (UI-9) — the
        // Idle/Charging flap at the charger must not strobe the overlay.
        val suppressed = capEval.charging || stageChargeHold
        val capAck = acknowledgedThresholds.intersect(capEval.crossed)
        val capFlashing = !suppressed &&
            capEval.activeThreshold != null && capEval.activeThreshold !in capAck
        val capSeverity = when {
            capEval.activeThreshold == null || suppressed -> SEVERITY_NONE
            capEval.critical -> CAP_SEVERITY_CRITICAL
            else -> CAP_SEVERITY_WARNING
        }

        // --- temperature (worst alert-driving stage pack; flashes only at rank >= CRITICAL) ---
        val worst = stageWorstTemp()
        val tempRank = worst?.third?.rank ?: TempRank.SAFE
        val tempPresent = tempAlertsEnabled && tempRank.ordinal >= TempRank.CRITICAL.ordinal
        val tempSide = if (worst?.third?.side == TempSide.COLD) "COLD" else "HOT"
        val tempRankStr = if (tempRank == TempRank.CUTOFF) "CUTOFF" else "CRITICAL"
        val tempAckKey = "temp:$tempSide:$tempRankStr"
        val tempFlashing = tempPresent && tempAckKey !in acknowledgedTempKeys

        // Worst *un-acked* alert wins (a flashing alert beats an acked one, so an acked temp
        // CRITICAL can't suppress an un-acked capacity flash); ties go to temperature.
        val pick = pickStageAlert(
            capSeverity, capFlashing,
            if (tempPresent) tempSeverity(tempRank) else SEVERITY_NONE, tempFlashing,
        )
        if (pick == AlertKind.TEMPERATURE && worst != null) {
            val (addr, tel, zone) = worst
            val name = roster.batteryAt(addr)?.alias ?: tel.name
            val detail = if (zone.rank == TempRank.CUTOFF) {
                "$tempRankStr · $tempSide · $name · LOAD DISCONNECTED"
            } else {
                val margin = tempMarginToCutoffC(tel.temp, zone.side, stageProfile().tempEnvelope)
                "$tempRankStr · $tempSide · $name · ${formatDelta(margin, tempUnit)} TO CUTOFF"
            }
            return StageAlert(
                flashing = tempFlashing, critical = true,
                lowSoc = tel.soc.roundToInt(), activeThreshold = null, target = stageTarget,
                kind = AlertKind.TEMPERATURE, headline = "TEMPERATURE", detail = detail,
                tempAckKey = tempAckKey, tempActive = true, present = true,
            )
        }

        return StageAlert(
            flashing = capFlashing, critical = capEval.critical, lowSoc = capEval.lowSoc,
            activeThreshold = capEval.activeThreshold, target = stageTarget,
            kind = AlertKind.CAPACITY, headline = "BATTERY CAPACITY",
            detail = "LOW BATTERY · ${capEval.lowSoc}% · BELOW ${capEval.activeThreshold ?: 0}%",
            present = capEval.activeThreshold != null && !suppressed,
        )
    }

    /**
     * The stage's alert-driving packs ([drivesAlerts]: this session's LIVE or STALE readings), with
     * their addresses.
     *
     * Alert-driving implies reachable, which is also what excludes *disabled* packs from alerting
     * (UI-8): `engine.setDisabled` marks a disconnected pack unreachable synchronously in
     * MonitorState (see `applyDisabled`), and the engine never marks it reachable again (M1), so a
     * user-disconnected stage pack can never drive an alert.
     * Deliberate consequence (accepted, documented): an UNREACHABLE low pack raises no alert at
     * all — the DISCONNECTED stage rendering is the only signal. We alert on data, not absence.
     *
     * Freshness (UI-16): only readings from THIS session drive the stage alert — LIVE, or STALE
     * with a known age, which can hold an alert its own LIVE frame raised but never escalate one.
     * The restored seed and DISCONNECTED packs (incl. silent past STALE_MAX_MS) never do.
     */
    private fun stagePacks(): List<Pair<String, Telemetry>> =
        stageTarget.addresses(roster).mapNotNull { a ->
            fleet[a]?.takeIf { freshness(it, nowElapsedMs).drivesAlerts() }?.telemetry?.let { a to it }
        }

    /** Advance the charging-suppression latch (UI-9) off the stage's lowest alert-driving pack. */
    fun withChargeHold(now: Long): UiState {
        val lowest = stagePacks().minByOrNull { it.second.soc }?.second
        val hold = nextChargeHold(
            charging = lowest?.state == BatteryState.Charging,
            discharging = lowest?.state == BatteryState.Discharging,
            lastChargingAt = stageChargeLastAt, now = now,
        )
        return if (hold.lastChargingAt == stageChargeLastAt && hold.holdActive == stageChargeHold) this
        else copy(stageChargeLastAt = hold.lastChargingAt, stageChargeHold = hold.holdActive)
    }

    /** Worst temperature zone among the alert-driving stage packs (null when none are reporting). */
    fun stageWorstTemp(): Triple<String, Telemetry, TempZone>? {
        val profile = stageProfile()
        val thr = tempThresholdsFor(profile.id)
        return stagePacks()
            .map { (addr, t) -> Triple(addr, t, tempZone(t.temp, thr, profile.tempEnvelope)) }
            .maxByOrNull { it.third.rank.ordinal }
    }

    /** The capacity evaluation of the stage's alert-driving [packs] against the user's ladder —
     *  the single definition behind both [stageAlert] and [withCapAcksPruned]. A pack in
     *  [regenAddrs] still reads `Charging` here by default (the flash suppression keeps UI-9's
     *  rule); [withCapAcksPruned] passes `countRegenAsCharging = false` (see there). */
    private fun capacityEval(
        packs: List<Pair<String, Telemetry>>,
        countRegenAsCharging: Boolean = true,
    ) = evalStageAlert(
        packs.map { (addr, t) ->
            PackSoc(t.soc, t.state == BatteryState.Charging && (countRegenAsCharging || addr !in regenAddrs))
        },
        alertConfig,
    )

    /**
     * Re-arm temperature acks: once the stage's worst alert-driving pack recovers below CRITICAL,
     * any acknowledged temp keys are cleared so the same condition flashes again if it recurs later
     * (mirrors the headless AlertNotifier, which resets its dedup key when the rank drops below
     * CRITICAL).
     *
     * Judged on the alert-driving stage packs only ([stagePacks]). When there are none — every link
     * down, packs still on the restored seed, or silent past STALE_MAX_MS — there is no reading to
     * judge a recovery by, so the acks are untouched: a dropout of the whole stage never re-arms. If
     * only some of the stage's packs drop out, the remaining ones decide: the acks clear once none
     * of them is at CRITICAL or worse.
     */
    fun withTempAcksPruned(): UiState {
        if (acknowledgedTempKeys.isEmpty()) return this
        val worst = stageWorstTemp() ?: return this
        return if (worst.third.rank.ordinal < TempRank.CRITICAL.ordinal)
            copy(acknowledgedTempKeys = emptySet()) else this
    }

    /**
     * Re-arm capacity acks (UI-15) — the capacity twin of [withTempAcksPruned]. Acks used to be
     * add-only for the life of the process and global across bases: after one ACKNOWLEDGE at 30 %,
     * every later 30 % crossing — the next day, or a different base seized onto the stage — stayed
     * silent on the stage, and warning-tier notifications are a silent channel, so the overlay is
     * their only attention signal.
     *  - the stage target changed from [prevTarget] (seize, swap, pin) -> clear: an ack belongs to
     *    the base it was given on;
     *  - the stage's lowest alert-driving pack is charging -> clear: that episode is over. A regen
     *    burst is NOT a charge: the BMS reports state=Charging on 86 of 531 regen samples (16 %,
     *    last 30 days of production data), so a pack in [regenAddrs] does not count as charging
     *    here — otherwise a burst mid-drive would clear the ack and the rung would re-flash ~30 s
     *    later, in the middle of the outing. (The flash suppression and the charge hold still treat
     *    that state as charging, exactly as before.)
     *  - otherwise, with at least one alert-driving pack, keep a rung only while the stage's lowest
     *    alert-driving pack reads below rung + [ACK_REARM_MARGIN_PCT] ([heldCapAcks]), so a genuine
     *    recovery re-arms the next crossing but a 1 % regen uptick at the rung does not (M4).
     * Like the temperature acks, the judging reading must be alert-driving ([stagePacks]): if none
     * of the stage's packs is (whole-stage dropout, seed, silent past STALE_MAX_MS) the acks are
     * untouched — a link blip must not re-arm. If only some packs drop out, the remaining ones
     * decide, so a partner that never crossed the rung lets the ack clear.
     */
    fun withCapAcksPruned(prevTarget: StageTarget): UiState {
        if (acknowledgedThresholds.isEmpty()) return this
        if (stageTarget != prevTarget) return copy(acknowledgedThresholds = emptySet())
        val packs = stagePacks()
        if (packs.isEmpty()) return this
        val eval = capacityEval(packs, countRegenAsCharging = false)
        val kept = if (eval.charging) {
            emptySet()
        } else {
            heldCapAcks(acknowledgedThresholds, packs.minOf { it.second.soc }, alertConfig)
        }
        return if (kept == acknowledgedThresholds) this else copy(acknowledgedThresholds = kept)
    }

    /** Acknowledge exactly the alert the overlay DISPLAYED (UI-25) — never one re-derived at tap
     *  time, which could silence a rung or temperature key the user never saw. An alert shown on
     *  another stage than the current one (a seize or swap landed between the render and the tap)
     *  is dropped: an ack belongs to the base it was given on. */
    fun withAcknowledged(shown: StageAlert): UiState = when {
        shown.target != stageTarget -> this
        shown.kind == AlertKind.TEMPERATURE && shown.tempAckKey != null ->
            copy(acknowledgedTempKeys = acknowledgedTempKeys + shown.tempAckKey)
        shown.kind == AlertKind.CAPACITY && shown.activeThreshold != null ->
            copy(acknowledgedThresholds = acknowledgedThresholds + shown.activeThreshold)
        else -> this
    }

    /**
     * The VM-owned alert state advanced off the stage as it stands: the charging-suppression latch
     * (UI-9), the temperature ack re-arm and the capacity ack re-arm (UI-15). The one chain run on
     * every engine emission and on every freshness tick, so the two can never drift apart.
     * [prevTarget] is the stage before this step — a stage change clears the capacity acks; the
     * default (no change) is right for a tick, which never moves the stage.
     */
    fun withStageDerivations(nowMs: Long, prevTarget: StageTarget = stageTarget): UiState =
        withChargeHold(nowMs).withTempAcksPruned().withCapAcksPruned(prevTarget)

    /**
     * One step of the ViewModel's freshness ticker. Freshness and the overlay's charge hold (UI-9)
     * are time-driven, but the engine publishes only when its state changes: during total BLE
     * silence nothing would re-render a LIVE pack as STALE, and a latched hold would never expire
     * — a real low alert from a STALE pack would stay suppressed. This advances the UI clock to
     * [elapsedMs] and the stage-alert state to [nowMs] (wall clock, as on every engine emission),
     * but returns `this` — no publish, no recomposition — unless something rendered changed: a
     * freshness label, the hold, or either ack set (a pack going silent can re-arm an ack, and a
     * pruned set that was not published would be lost). An all-LIVE fleet, or a charging stage
     * whose latch merely re-stamps its timestamp, costs nothing (UI-26).
     */
    fun freshnessTick(nowMs: Long, elapsedMs: Long): UiState {
        val next = copy(nowElapsedMs = elapsedMs).withStageDerivations(nowMs)
        val changed = next.stageChargeHold != stageChargeHold ||
            next.acknowledgedTempKeys != acknowledgedTempKeys ||
            next.acknowledgedThresholds != acknowledgedThresholds ||
            freshnessLabels(fleet, elapsedMs, monitoring) != freshnessLabels(fleet, nowElapsedMs, monitoring)
        return if (changed) next else this
    }
}

class BatteryViewModel(app: Application) : AndroidViewModel(app) {

    // Monitoring (BLE + logging) runs in the process-lifetime engine, kept alive in the background
    // by MonitoringService — not in viewModelScope, so it survives this ViewModel being cleared.
    private val engine = (app as BmsApp).engine
    private val store = SettingsStore(app)
    private val lightSensor = AmbientLightSensor(app)
    private var foreground = true
    private var lastSystemDark = true
    private var autoCandidate: Mode? = null
    private var autoCandidateSince = 0L

    // Last range-params map pushed to the cloud (updatedMs stripped) — dedups the config enqueue
    // (the engine re-learns every 6 h; identical results must not re-POST just because the
    // timestamp moved).
    private var lastPushedRangeParams: Map<String, RangeParams> = emptyMap()

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private fun clockMs() = System.currentTimeMillis()

    // The freshness ticker (see startFreshnessTicker). Main thread only: init, onAppForeground,
    // onAppBackground. Declared BEFORE init, which starts it — a later initializer would null it.
    private var freshnessJob: Job? = null

    init {
        // `op lock-off` over adb (the way out if the phone-unlock prompt cannot run).
        viewModelScope.launch { dev.joely.bmsmon.agent.LockRequests.off.collect { setLocked(false) } }
        // The engine detects the daily driver from the base being driven; mirror it here.
        viewModelScope.launch {
            engine.dailyDriverDetected.collect { id -> if (id != _state.value.dailyDriverId) setDailyDriver(id) }
        }
        // `op remove-battery` over adb: the same removal as the list's own "Remove battery".
        viewModelScope.launch {
            dev.joely.bmsmon.agent.RosterRequests.remove.collect { a ->
                if (_state.value.roster.batteryAt(a) != null) removeBattery(a)
            }
        }
        viewModelScope.launch {
            val p = store.load()
            _state.update { s ->
                val roster = p.roster ?: DEFAULT_ROSTER
                val dd = roster.groupById(p.dailyDriverId ?: s.dailyDriverId)
                    ?: roster.groupViews().firstOrNull()
                    ?: BatteryGroup(DEFAULT_GROUP_ID, DEFAULT_GROUP_ID, emptyList())
                val appearance = p.appearance?.let { runCatching { Appearance.valueOf(it) }.getOrNull() }
                    ?: legacyAppearance(p.manualMode, p.darkMode)
                val resolvedAppearance =
                    if (appearance == Appearance.Auto && !lightSensor.hasSensor()) Appearance.System else appearance
                val effectiveMode = when (resolvedAppearance) {
                    Appearance.Dark -> Mode.Dark
                    Appearance.Light -> Mode.Light
                    Appearance.System, Appearance.Auto -> s.mode  // corrected once system/sensor reports
                }
                s.copy(
                    accent = p.accentArgb?.let { Color(it) } ?: s.accent,
                    power = p.powerArgb?.let { Color(it) } ?: s.power,
                    roster = roster,
                    appearance = resolvedAppearance,
                    autoLuxThreshold = p.autoLuxThreshold ?: s.autoLuxThreshold,
                    hasLightSensor = lightSensor.hasSensor(),
                    mode = effectiveMode,
                    dailyDriverId = dd.id,
                    dynamicStage = p.dynamicStage ?: s.dynamicStage,
                    stageHoldMinutes = p.stageHoldMinutes ?: s.stageHoldMinutes,
                    logging = p.logging,
                    csvImported = p.csvImported,
                    alertsOn = p.alertsOn,
                    enabledThresholds = p.enabledThresholds ?: s.enabledThresholds,
                    criticalThreshold = p.criticalThreshold ?: s.criticalThreshold,
                    seizeLowToStage = p.seizeLowToStage,
                    seizeSoc = p.seizeSoc,
                    phoneAlert = p.phoneAlert,
                    keepScreenOn = p.keepScreenOn,
                    tempFahrenheit = p.tempFahrenheit,
                    tempAlertsEnabled = p.tempAlertsEnabled,
                    tempThresholdsByProfile = p.tempThresholdsByProfile,
                    showTempGauge = p.showTempGauge,
                    tempGaugeSide = runCatching { GaugeSide.valueOf(p.tempGaugeSide ?: "LEFT") }
                        .getOrDefault(GaugeSide.LEFT),
                    cloudSyncAlerts = p.cloudSyncAlerts,
                    locked = p.locked,
                    lockShowTime = p.lockShowTime,
                    lockShowWifi = p.lockShowWifi,
                    lockShowBattery = p.lockShowBattery,
                    lockRequireAuth = p.lockRequireAuth,
                    lockLowRefresh = p.lockLowRefresh,
                    lockDimScreen = p.lockDimScreen,
                    lockDimLevel = p.lockDimLevel,
                    gpsPauseParked = p.gpsPauseParked,
                    // Per-battery disconnects persist across restarts.
                    disabled = p.disabledAddrs ?: emptySet(),
                    cloudEnabled = p.cloudEnabled,
                    gpsEnabled = p.gpsEnabled ?: p.cloudEnabled,
                    apiBaseUrl = p.apiBaseUrl,
                    enrolled = p.enrolled,
                    sortKey = p.sortKey?.let { runCatching { SortKey.valueOf(it) }.getOrNull() } ?: s.sortKey,
                    filters = p.filters?.mapNotNull { runCatching { FilterKey.valueOf(it) }.getOrNull() }?.toSet()
                        ?: s.filters,
                    // Restore the *actual* main stage from last run (validated against the current
                    // roster) so launch reconnects to what was on stage, not just the daily driver.
                    stageTarget = p.lastStage?.let { ls ->
                        when (ls) {
                            is StageTarget.Base -> ls.takeIf { roster.groupById(it.groupId) != null }
                            is StageTarget.Single -> ls.takeIf { roster.targetFor(it.address) != null }
                        }
                    } ?: StageTarget.Base(dd.id),
                    filterBaseId = p.filterBaseId ?: dd.id,
                    // Seed the fleet with the last-known reading per battery (dimmed/not reachable
                    // until the first live connect), so All Batteries isn't blank on launch.
                    fleet = p.lastTelemetry.mapValues { (_, tel) -> BatteryStatus(telemetry = tel, reachable = false) },
                )
            }
            // T1.2: the engine owns the stage. Give it the roster it resolves against, the restored
            // lastStage as a starting point (ignored if a headless restore already started it), and
            // the inputs — then adopt whatever stage it holds. The restored stage is read before
            // any engine call: the mirror below runs inline on Main.immediate and overwrites it.
            val restoredStage = _state.value.stageTarget
            engine.setRoster(_state.value.roster)
            engine.seedStage(restoredStage)
            pushStageConfig()
            engine.state.value.let { es ->
                _state.update { it.copy(stageTarget = es.stageTarget, pinned = es.stagePinned) }
            }
            // Resume monitoring if it was on before the app was killed/restarted.
            if (p.monitoring && hasBlePermissions(getApplication())) startMonitoring()
            updateSensor()
        }
        // Mirror the engine's state into the UI while we're alive — the engine is the single
        // source of truth for the fleet (reachability included) and the stage (T1.2); the cloud
        // upload status is read from the reporter below. The VM never mutates the fleet or
        // resolves the stage itself. While monitoring is off the engine keeps the last-known
        // fleet marked unreachable, so packs render dimmed as DISCONNECTED (no demo data); on a
        // fresh launch (engine fleet empty) the VM's persisted seed is kept instead. (The old
        // 30 s re-resolve ticker is gone: the
        // engine's own STAGE_TICK_MS tick expires pins and holds, headless or not.)
        viewModelScope.launch {
            engine.state.collect { es ->
                val prevTarget = _state.value.stageTarget
                _state.update { s ->
                    val mirrored = s.copy(
                        monitoring = es.monitoring,
                        screenHoldAllowed = es.holdScreen,
                        chargerFault = es.chargerFault,
                        stageTarget = es.stageTarget,
                        pinned = es.stagePinned,
                        nowElapsedMs = SystemClock.elapsedRealtime(),
                    )
                    if (es.monitoring) {
                        mirrored.copy(
                            fleet = es.fleet,
                            regenAddrs = es.regenAddrs,
                            lastDischargeAt = es.lastDischargeAt,
                            peakPowerW = es.peakPowerW,
                            peakCurrentA = es.peakCurrentA,
                        )
                    } else if (es.fleet.isNotEmpty()) {
                        mirrored.copy(fleet = es.fleet, regenAddrs = es.regenAddrs)
                    } else {
                        // Engine has no fleet (fresh process): keep the persisted seed, dimmed.
                        mirrored.copy(fleet = s.fleet.mapValues { (_, st) -> st.copy(reachable = false) })
                    }
                }
                applyStageDerivations(prevTarget)
                if (es.monitoring) {
                    val now = clockMs()
                    if (now - lastTeleSaveAt > TELE_SAVE_INTERVAL_MS) {
                        lastTeleSaveAt = now
                        persistLastTelemetry()
                    }
                }
                // Learned range params changed → ride the one-way config push so the WebUI's
                // formula twin uses the same bands (latest-wins per address server-side).
                val strippedNew = es.rangeParamsByAddress.mapValues { it.value.copy(updatedMs = 0L) }
                if (strippedNew.isNotEmpty() && strippedNew != lastPushedRangeParams) {
                    lastPushedRangeParams = strippedNew
                    enqueueTempConfig(_state.value.stageProfile().id)
                }
            }
        }
        // Upload status comes from the reporter itself (the process-lifetime uploader), live: the
        // sign-in, key and clock states (DATA-17/20), the holds, the re-send of local history and the
        // persisted eviction / skip counters (DATA-19/22).
        viewModelScope.launch {
            getApplication<BmsApp>().reporter.status.collect { st -> _state.update { it.copy(cloud = st) } }
        }
        // The phone-battery threshold follows the settings store, so a server answer adopted by the
        // uploader reaches the UI. A dirty pick with no push pending (a dropped push, or a newer local
        // pick the server hasn't seen) gets one enqueued, which the push's own backoff throttles.
        viewModelScope.launch {
            store.persisted.collect { p ->
                _state.update { if (it.phoneAlert == p.phoneAlert) it else it.copy(phoneAlert = p.phoneAlert) }
                if (shouldEnqueuePhoneAlert(p.phoneAlert, p.pendingTempConfig, p.cloudSyncAlerts, p.enrolled)) {
                    enqueueCapacityConfig()
                }
            }
        }
        startFreshnessTicker()
    }

    /**
     * Freshness is time-based (UI-16): with no engine emission (every frame stopped) nothing would
     * ever re-render a LIVE pack as STALE, or let the overlay's charge hold expire. Re-check once a
     * second, but publish only when something rendered actually changes (freshnessTick) — an
     * all-LIVE fleet costs no recomposition at all (UI-26). Runs only while the Activity is in the
     * foreground ([onAppForeground]/[onAppBackground]): nothing renders in the background, the
     * engine's own tick and notifier carry alerts there, and the first tick on return runs at once,
     * so the UI catches up before the user can read it.
     */
    private fun startFreshnessTicker() {
        if (freshnessJob?.isActive == true) return
        freshnessJob = viewModelScope.launch {
            while (true) {
                val nowMs = clockMs()
                val elapsedMs = SystemClock.elapsedRealtime()
                _state.update { it.freshnessTick(nowMs, elapsedMs) }
                delay(FRESHNESS_TICK_MS)
            }
        }
    }

    // --- navigation / theme ---
    fun goSettings() {
        _state.update { it.copy(screen = Screen.Settings) }
        refreshDbSize()
    }
    fun refreshDbSize() = viewModelScope.launch {
        val bytes = engine.history.dbSizeBytes()   // off-main internally; true file+WAL size
        _state.update { it.copy(dbSize = formatDbSizeMb(bytes)) }
    }
    fun goHome() = _state.update { it.copy(screen = Screen.Home) }
    fun goHistory() = _state.update { it.copy(screen = Screen.History) }

    fun sessionsFor(address: String) = engine.history.sessions(address)
    fun allSessions() = engine.history.allSessions()

    // --- history redesign: navigation + derived-health loaders ---
    fun openReview(address: String) = _state.update { it.copy(screen = Screen.Review, reviewAddress = address) }
    fun closeReview() = _state.update { it.copy(screen = Screen.Detail) }   // back to the live detail
    fun openTimeline(sessionId: Long) = _state.update { it.copy(screen = Screen.Timeline, timelineSession = sessionId) }
    fun closeTimeline() = _state.update { it.copy(screen = Screen.Review) }

    /**
     * Build one pack's derived health (resistance, V–I cloud, cell Δ, usage). Main-safe (DATA-15 /
     * UI-17): the repository runs the aggregates and the stride walk on IO and returns only
     * O(bins + sessions + ~700 points); the residual math runs on Default. This used to load the
     * pack's entire 14-day history as full rows and analyse it on Main.
     */
    suspend fun loadPackHealth(address: String): PackHealth {
        val alias = _state.value.roster.batteryAt(address)?.alias ?: address
        val sessions = engine.history.sessions(address).first()
        val inputs = engine.history.healthInputs(address)
        return withContext(Dispatchers.Default) { buildPackHealth(address, alias, sessions, inputs) }
    }

    /** Build derived health for every roster pack that has recorded sessions (Group health). */
    suspend fun loadFleetHealth(): List<PackHealth> =
        _state.value.roster.allTargets()
            .map { loadPackHealth(it.address) }
            .filter { it.sessionCount > 0 }

    /** Load one session's rollups + peak-pooled timeline buckets for the drill-down. Main-safe: the
     *  timeline streams in bounded pages on IO (DATA-15) instead of loading the whole session. */
    suspend fun loadTimeline(sessionId: Long): Triple<String, dev.joely.bmsmon.data.db.SessionEntity, List<dev.joely.bmsmon.data.TimelineBucket>>? {
        val session = engine.history.session(sessionId) ?: return null
        val alias = _state.value.roster.batteryAt(session.address)?.alias ?: session.address
        val buckets = engine.history.timeline(sessionId)
        return Triple(alias, session, buckets)
    }

    /** User picked an explicit appearance (Dark/Light/System/Auto). */
    fun setAppearance(a: Appearance) {
        _state.update { it.copy(appearance = a) }
        viewModelScope.launch { store.setAppearance(a.name) }
        recomputeEffectiveMode()
        updateSensor()
    }

    /** Main-stage quick control: advance Dark → Light → System → Auto (skipping Auto if no sensor). */
    fun cycleAppearance() {
        val s = _state.value
        var next = when (s.appearance) {
            Appearance.Dark -> Appearance.Light
            Appearance.Light -> Appearance.System
            Appearance.System -> Appearance.Auto
            Appearance.Auto -> Appearance.Dark
        }
        if (next == Appearance.Auto && !s.hasLightSensor) next = Appearance.Dark
        setAppearance(next)
    }

    /** OS theme signal (from Compose). Only takes effect while appearance == System. */
    fun applySystemMode(dark: Boolean) {
        lastSystemDark = dark
        _state.update {
            if (it.appearance == Appearance.System) it.copy(mode = if (dark) Mode.Dark else Mode.Light) else it
        }
    }

    fun setAutoLuxThreshold(lux: Float) {
        _state.update { it.copy(autoLuxThreshold = lux) }
        viewModelScope.launch { store.setAutoLuxThreshold(lux) }
        if (_state.value.appearance == Appearance.Auto) recomputeEffectiveMode()
    }

    /** Recompute the effective [Mode] from the current appearance (no debounce — immediate). */
    private fun recomputeEffectiveMode() = _state.update { s ->
        val m = when (s.appearance) {
            Appearance.Dark -> Mode.Dark
            Appearance.Light -> Mode.Light
            Appearance.System -> if (lastSystemDark) Mode.Dark else Mode.Light
            Appearance.Auto -> s.currentLux?.let { resolveAutoMode(it, s.autoLuxThreshold, s.mode) } ?: s.mode
        }
        s.copy(mode = m)
    }

    /** Start the light sensor only while Auto is selected and the app is foregrounded. */
    private fun updateSensor() {
        val s = _state.value
        if (s.appearance == Appearance.Auto && foreground && s.hasLightSensor) {
            lightSensor.start(::onLux)
        } else {
            lightSensor.stop()
            autoCandidate = null
        }
    }

    /** Each lux sample: update the readout, then flip the theme through hysteresis + debounce. */
    private fun onLux(lux: Float) {
        val now = clockMs()
        _state.update { it.copy(currentLux = lux) }
        val s = _state.value
        if (s.appearance != Appearance.Auto) return
        val candidate = resolveAutoMode(lux, s.autoLuxThreshold, s.mode)
        if (candidate == s.mode) { autoCandidate = null; return }
        if (autoCandidate != candidate) { autoCandidate = candidate; autoCandidateSince = now }
        if (debouncedMode(s.mode, candidate, autoCandidateSince, now) != s.mode) {
            autoCandidate = null
            _state.update { it.copy(mode = candidate) }
        }
    }
    fun setAccent(c: Color) {
        _state.update { it.copy(accent = c) }
        viewModelScope.launch { store.setAccent(c.toArgb()) }
    }
    fun setPower(c: Color) {
        _state.update { it.copy(power = c) }
        viewModelScope.launch { store.setPower(c.toArgb()) }
    }
    /** Restore both the theme accent and the power-ring color to their app defaults. */
    fun resetColors() {
        setAccent(DefaultAccent)
        setPower(DefaultPower)
    }

    fun setDailyDriver(id: String) {
        val g = _state.value.roster.groupById(id) ?: return
        val monitoring = _state.value.monitoring
        _state.update {
            if (monitoring) it.copy(dailyDriverId = g.id) else it.copy(dailyDriverId = g.id, filterBaseId = g.id)
        }
        viewModelScope.launch { store.setDailyDriver(g.id) }
        pushStageConfig()
        enqueueCapacityConfig()   // the roster upload names the daily driver, so the WebUI follows it
        // Not monitoring: choosing a daily driver also puts it on the stage (unchanged behaviour) —
        // the engine owns the stage now, so ask it.
        if (!monitoring) engine.forceStage(StageTarget.Base(g.id))
    }

    // --- roster editing ---
    private fun updateRoster(transform: (Roster) -> Roster) {
        _state.update { it.copy(roster = transform(it.roster)) }
        val r = _state.value.roster
        viewModelScope.launch { store.setRoster(r) }
        // Always, not only while monitoring (UI-29): the engine prunes removed packs from its fleet
        // and re-resolves the stage, falling back to the daily driver if the target lost every member.
        engine.setRoster(r)
        // The server mirrors the roster: its bases (one with no pack is a base with no batteries)
        // and which packs the phone still has.
        enqueueTempConfig(_state.value.stageProfile().id)
    }

    fun addBattery(address: String, advertisedName: String) =
        updateRoster { it.addBattery(address, advertisedName) }

    fun removeBattery(address: String) {
        val a = address.uppercase()
        _state.update { st ->
            val ms = st.manualStage
            val newManualStage = if (ms is StageTarget.Single && ms.address.uppercase() == a) null else ms
            // No stageTarget write here any more: the engine re-resolves after setRoster and falls
            // back to the daily driver when the target has no members left (UI-29).
            st.copy(disabled = st.disabled - a, fleet = st.fleet - a, manualStage = newManualStage)
        }
        pushStageConfig()   // a pin on this pack is gone before the roster loses it
        // Roster before the disabled set: un-disabling a pack still in the roster made it wanted for
        // a moment — after "Disconnect all" that took the wakelock, started GPS and flipped the FGS
        // type, only for the roster edit to undo it all (and pointed BLE at the pack being removed).
        updateRoster { it.removeBattery(a) }
        engine.setDisabled(_state.value.disabled)
        persistDisabled()
    }

    fun renameBattery(address: String, alias: String) =
        updateRoster { it.renameBattery(address, alias) }

    fun setBatteryGroup(address: String, groupId: String?) =
        updateRoster { it.assignGroup(address, groupId) }

    fun createGroupForBattery(address: String, name: String) =
        updateRoster {
            val (r, id) = it.addGroup(name)
            r.assignGroup(address, id)
        }

    fun renameGroup(groupId: String, name: String) =
        updateRoster { it.renameGroup(groupId, name) }

    fun setHomePage(page: Int) = _state.update { if (it.homePage == page) it else it.copy(homePage = page) }
    fun openDetail(address: String) = _state.update { it.copy(screen = Screen.Detail, detailAddress = address) }
    fun closeDetail() = _state.update { it.copy(screen = Screen.Home, detailAddress = null) }

    // --- all-batteries page controls (persisted) ---
    fun setSort(s: SortKey) {
        _state.update { it.copy(sortKey = s) }
        viewModelScope.launch { store.setSort(s.name) }
    }
    fun toggleFilter(f: FilterKey) {
        _state.update { it.copy(filters = if (f in it.filters) it.filters - f else it.filters + f) }
        viewModelScope.launch { store.setFilters(_state.value.filters.map { it.name }.toSet()) }
    }
    fun setFilterBase(id: String) {
        _state.update { it.copy(filterBaseId = id) }
        viewModelScope.launch { store.setFilterBase(id) }
    }

    // --- stage control (inputs only — the engine resolves, T1.2) ---
    fun pinStage(target: StageTarget) {
        _state.update { it.copy(manualStage = target, manualPinnedAt = clockMs()) }
        pushStageConfig()
    }
    fun setDynamicStage(enabled: Boolean) {
        _state.update { it.copy(dynamicStage = enabled) }
        viewModelScope.launch { store.setDynamicStage(enabled) }
        pushStageConfig()
    }
    fun setStageHold(minutes: Int) {
        _state.update { it.copy(stageHoldMinutes = minutes) }
        viewModelScope.launch { store.setStageHold(minutes) }
        pushStageConfig()
    }

    // --- per-battery / all disconnect ---
    /** Persist the current disconnect set so it survives an app restart. */
    private fun persistDisabled() = viewModelScope.launch { store.setDisabled(_state.value.disabled) }

    fun disconnectBattery(address: String) {
        val a = address.uppercase()
        _state.update { it.copy(disabled = it.disabled + a) }
        // The engine synchronously marks the pack unreachable in its state (the single fleet
        // writer) before tearing the worker down; we only mirror the result.
        engine.setDisabled(_state.value.disabled)
        persistDisabled()
    }
    fun reconnectBattery(address: String) {
        val a = address.uppercase()
        _state.update { it.copy(disabled = it.disabled - a) }
        engine.setDisabled(_state.value.disabled)
        persistDisabled()
        engine.kickAll()
    }
    /** Drop the BLE link to every pack (closing each GATT) but keep the engine running, so each
     *  row shows DISCONNECTED with a reconnect icon — distinct from stopping monitoring entirely. */
    fun disconnectAll() {
        val all = _state.value.roster.allTargets().map { it.address.uppercase() }.toSet()
        _state.update { it.copy(disabled = it.disabled + all) }
        // As in disconnectBattery: the engine marks them unreachable, the VM only mirrors.
        engine.setDisabled(_state.value.disabled)
        persistDisabled()
    }

    /** Re-enable every pack the user had disconnected and kick an immediate retry. */
    fun reconnectAll() {
        _state.update { it.copy(disabled = emptySet()) }
        engine.setDisabled(emptySet())
        persistDisabled()
        engine.kickAll()
    }

    // --- fleet monitoring (delegated to the process-lifetime engine + foreground service) ---
    fun startMonitoring() {
        // Stage inputs first: start() resolves the launch stage from them (seeded with the restored
        // lastStage in init) and pushes it to BLE (T1.2).
        pushStageConfig()
        // Seed the engine with the current roster + last-known readings (shown dimmed until live)
        // and the user's disconnects — part of the starting state, so BLE has them before the
        // first stage push releases its launch barrier (never connect a pack the user freed).
        engine.start(
            roster = _state.value.roster,
            seed = _state.value.fleet,
            loggingEnabled = _state.value.logging,
            disabled = _state.value.disabled,
        )
        // Redundant right after a real start (same set); it matters when start() was a no-op
        // because a headless restore already runs the engine.
        engine.setDisabled(_state.value.disabled)
        pushAlertConfig()
        pushTempConfig()
        // Pause-while-parked before the intent, so the gate's first evaluation is already correct.
        engine.setGpsPauseParked(_state.value.gpsPauseParked)
        engine.setGpsActive(_state.value.gpsEnabled && _state.value.enrolled && _state.value.cloudEnabled)
        engine.importLegacyCsvIfNeeded(
            alreadyImported = _state.value.csvImported,
            markImported = { store.setCsvImported(true) },
            filesDir = getApplication<Application>().getExternalFilesDir(null),
        )
        MonitoringService.start(getApplication())
        viewModelScope.launch { store.setMonitoring(true) }
    }

    fun stopMonitoring() {
        persistLastTelemetry()  // keep the latest readings for next launch
        // Cancels BLE jobs (each session closes its GATT cleanly) and marks the engine's fleet
        // unreachable — the state mirror renders every pack DISCONNECTED; no VM-side fleet write.
        engine.stop()
        MonitoringService.stop(getApplication())
        viewModelScope.launch { store.setMonitoring(false) }
    }

    fun toggleMonitoring() = if (_state.value.monitoring) stopMonitoring() else startMonitoring()

    fun onAppForeground() {
        foreground = true
        startFreshnessTicker()
        updateSensor()
        // BLE-16: the stage at once, spares at most once per 5 min (a user Reconnect: kickAll).
        if (_state.value.monitoring) engine.kickOnResume()
    }

    private var lastTeleSaveAt = 0L

    /** Snapshot the current per-battery readings to disk for restore on the next launch. */
    private fun persistLastTelemetry() {
        val snapshot = _state.value.fleet
            .filterValues { it.telemetry != null }
            .mapValues { it.value.telemetry!! }
        if (snapshot.isEmpty()) return
        viewModelScope.launch { store.setLastTelemetry(snapshot) }
    }

    /** App backgrounded: flush the latest readings so they survive a process kill. */
    fun onAppBackground() {
        foreground = false
        freshnessJob?.cancel()
        freshnessJob = null
        updateSensor()
        persistLastTelemetry()
    }

    // --- cloud sync settings ---
    fun setCloudEnabled(on: Boolean) {
        viewModelScope.launch { store.setCloudEnabled(on) }
        _state.update { it.copy(cloudEnabled = on) }
        engine.setGpsActive(_state.value.gpsEnabled && _state.value.enrolled && _state.value.monitoring && on)
        if (on) getApplication<BmsApp>().reporter.start()
    }
    fun setGpsEnabled(on: Boolean) {
        viewModelScope.launch { store.setGpsEnabled(on) }
        _state.update { it.copy(gpsEnabled = on) }
        engine.setGpsActive(on && _state.value.enrolled && _state.value.monitoring && _state.value.cloudEnabled)
    }
    fun setApiBaseUrl(url: String) {
        val base = dev.joely.bmsmon.data.normalizeApiBaseUrl(url)   // https-only (DATA-11)
        viewModelScope.launch { store.setApiBaseUrl(base) }
        _state.update { it.copy(apiBaseUrl = base) }
    }

    fun enroll(baseUrl: String, code: String) {
        if (_state.value.enrolling) return
        // HTTPS-only at the entry point (DATA-11): a manually typed http:// or bare host is
        // normalized before ever being used or persisted.
        val base = dev.joely.bmsmon.data.normalizeApiBaseUrl(baseUrl)
        // Whether this is a re-enroll (fixing a missing key or a rejected sign-in), which keeps the GPS choice.
        val wasEnrolled = _state.value.enrolled
        _state.update { it.copy(enrolling = true, enrollError = null) }
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            // DATA-25: Keystore, network and parse failures all land here, never in viewModelScope's
            // (absent) handler, which would kill the process and monitoring with it. Nothing is
            // persisted until the server has said yes, so a failure leaves the previous state as it was.
            // This is also the re-enroll path for a phone whose key is missing (DATA-17):
            // ensureKeyPair makes a new key and the server re-keys the same install.
            try {
                val keys = dev.joely.bmsmon.cloud.DeviceKeys
                val id = dev.joely.bmsmon.cloud.rollingBackNewKey(keys.hasKey(), keys::deleteKey) {
                    keys.ensureKeyPair()
                    dev.joely.bmsmon.cloud.EnrollClient(
                        dev.joely.bmsmon.cloud.uploadHttpClient(dev.joely.bmsmon.cloud.appUserAgent()),
                    ).enroll(base, code, store.installUuid(), keys.publicKeySpkiB64()).getOrThrow()
                }
                val app = getApplication<BmsApp>()
                // Re-sends queued under the old key are dropped and the history import is queued afresh
                // (idempotent on the server); reset first and wait, so the import isn't wiped behind it.
                app.reporter.resetResync().join()
                store.setApiBaseUrl(base)
                store.setDeviceId(id)
                store.setEnrolled(true)
                store.setCloudEnabled(true)
                // GPS on for a first enrollment only. Persisted either way: a never-set value reads as
                // the cloud-sync setting, which was just turned on.
                val gps = dev.joely.bmsmon.cloud.gpsAfterEnroll(wasEnrolled, _state.value.gpsEnabled)
                store.setGpsEnabled(gps)
                _state.update {
                    it.copy(apiBaseUrl = base, enrolled = true, cloudEnabled = true, gpsEnabled = gps, enrolling = false)
                }
                app.reporter.start()
                app.reporter.queueImport()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // The exception text can hold the server's detail; log only its class and HTTP status.
                val status = (e as? dev.joely.bmsmon.cloud.EnrollException)?.code
                android.util.Log.w("BatteryViewModel", "enroll failed: ${e.javaClass.simpleName} status=$status")
                _state.update { it.copy(enrolling = false, enrollError = dev.joely.bmsmon.cloud.enrollErrorMessage(e)) }
            }
        }
    }

    fun forgetDevice() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            // A Keystore failure must not crash the process (DATA-25); the enrollment is forgotten regardless.
            runCatching { dev.joely.bmsmon.cloud.DeviceKeys.deleteKey() }
                .onFailure { android.util.Log.w("BatteryViewModel", "deleteKey failed: ${it.javaClass.simpleName}") }
            store.setEnrolled(false)
            store.setCloudEnabled(false)
            store.setDeviceId("")
            store.setGpsEnabled(false)
            getApplication<BmsApp>().reporter.resetResync()
            _state.update { it.copy(enrolled = false, cloudEnabled = false, gpsEnabled = false, enrollError = null) }
            engine.setGpsActive(false)
        }
    }

    // --- usage logging (to calibrate the power ring) ---
    fun setLogging(enabled: Boolean) {
        engine.setLogging(enabled)
        _state.update {
            if (enabled) it.copy(logging = true, peakPowerW = 0f, peakCurrentA = 0f) else it.copy(logging = false)
        }
        viewModelScope.launch { store.setLogging(enabled) }
    }

    fun clearLog() {
        engine.clearLog()
        _state.update { it.copy(peakPowerW = 0f, peakCurrentA = 0f) }
    }

    // --- low-battery alerts ---
    /** Mirror the current alert settings down to the headless engine so it can notify off-screen. */
    private fun pushAlertConfig() = engine.setAlertConfig(_state.value.alertConfig)
    fun setAlertsOn(enabled: Boolean) {
        _state.update { it.copy(alertsOn = enabled) }
        viewModelScope.launch { store.setAlertsOn(enabled) }
        pushAlertConfig()
        enqueueCapacityConfig()
        pushStageConfig()
    }
    fun toggleThreshold(t: Int) {
        _state.update {
            val next = if (t in it.enabledThresholds) it.enabledThresholds - t else it.enabledThresholds + t
            it.copy(enabledThresholds = next)
        }
        viewModelScope.launch { store.setThresholds(_state.value.enabledThresholds) }
        pushAlertConfig()
        enqueueCapacityConfig()
        pushStageConfig()
    }
    fun setCriticalThreshold(t: Int) {
        // Auto-arm: choosing a critical level also enables that threshold, so it can't silently
        // fail to trigger (the trap where "Critical level" looked like — but wasn't — a trigger).
        _state.update { it.copy(criticalThreshold = t, enabledThresholds = it.enabledThresholds + t) }
        viewModelScope.launch {
            store.setCriticalThreshold(t)
            store.setThresholds(_state.value.enabledThresholds)
        }
        pushAlertConfig()
        enqueueCapacityConfig()
        pushStageConfig()
    }
    /** Toggle the low-pack stage seize (phone-side visual override); the engine re-resolves at once.
     *  Fleet-wide notifications fire regardless. */
    fun setSeizeLowToStage(enabled: Boolean) {
        _state.update { it.copy(seizeLowToStage = enabled) }
        viewModelScope.launch { store.setSeizeLowToStage(enabled) }
        pushStageConfig()
    }
    /** The seize level (UI-19), separate from the alert ladder; the engine re-resolves at once and
     *  the web mirror follows via the config push. */
    fun setSeizeSoc(level: Int) {
        val v = normalizeSeizeSoc(level)
        _state.update { it.copy(seizeSoc = v) }
        viewModelScope.launch { store.setSeizeSoc(v) }
        enqueueCapacityConfig()
        pushStageConfig()
    }
    /** Set the phone-battery alarm level (null = Off): stamped now, dirty until the server acknowledges it.
     *  The pick rides the cloud config push; the most recent change, here or in the WebUI, wins. */
    fun setPhoneAlert(level: Int?) {
        if (level != null && !isPhoneAlertLevel(level)) return
        if (!phoneAlertEditable(_state.value.cloudSyncAlerts, _state.value.enrolled)) return
        val now = clockMs()
        _state.update { it.copy(phoneAlert = PhoneAlertLocal(level, known = true, changedMs = now, dirty = true)) }
        viewModelScope.launch { store.setPhoneAlert(level, now) }
        enqueueCapacityConfig()
    }
    /** Restore every alert setting (toggle, thresholds, critical level, seize) to its default. */
    fun resetAlertsToDefaults() {
        _state.update {
            it.copy(
                alertsOn = true,
                enabledThresholds = DEFAULT_THRESHOLDS.toSet(),
                criticalThreshold = DEFAULT_CRITICAL_THRESHOLD,
                acknowledgedThresholds = emptySet(),
                seizeLowToStage = true,
                seizeSoc = DEFAULT_SEIZE_SOC,
            )
        }
        viewModelScope.launch {
            store.setAlertsOn(true)
            store.setThresholds(DEFAULT_THRESHOLDS.toSet())
            store.setCriticalThreshold(DEFAULT_CRITICAL_THRESHOLD)
            store.setSeizeLowToStage(true)
            store.setSeizeSoc(DEFAULT_SEIZE_SOC)
        }
        pushAlertConfig()
        enqueueCapacityConfig()
        pushStageConfig()
    }
    fun setKeepScreenOn(enabled: Boolean) {
        _state.update { it.copy(keepScreenOn = enabled) }
        viewModelScope.launch { store.setKeepScreenOn(enabled) }
    }
    fun setTempFahrenheit(enabled: Boolean) {
        _state.update { it.copy(tempFahrenheit = enabled) }
        viewModelScope.launch { store.setTempFahrenheit(enabled) }
        pushTempConfig()   // headless temp notifications format margins in the user's unit
    }
    fun toggleTempUnit() = setTempFahrenheit(!_state.value.tempFahrenheit)

    // --- temperature alerts ---
    /** Mirror temp settings to the headless engine so it can flash/notify off-screen. */
    private fun pushTempConfig() = engine.setTempAlertConfig(
        _state.value.tempAlertsEnabled, _state.value.tempThresholdsByProfile, _state.value.tempUnit,
    )

    fun setTempAlertsEnabled(on: Boolean) {
        _state.update { it.copy(tempAlertsEnabled = on) }
        viewModelScope.launch { store.setTempAlertsEnabled(on) }
        pushTempConfig()
    }
    fun setShowTempGauge(on: Boolean) {
        _state.update { it.copy(showTempGauge = on) }
        viewModelScope.launch { store.setShowTempGauge(on) }
    }
    fun setTempGaugeSide(side: GaugeSide) {
        _state.update { it.copy(tempGaugeSide = side) }
        viewModelScope.launch { store.setTempGaugeSide(side.name) }
    }
    fun setTempThresholds(profileId: String, t: TempThresholds) {
        _state.update { it.copy(tempThresholdsByProfile = it.tempThresholdsByProfile + (profileId to t)) }
        viewModelScope.launch { store.setTempThresholds(_state.value.tempThresholdsByProfile) }
        pushTempConfig()
        enqueueTempConfig(profileId)
    }
    fun resetTempThresholds(profileId: String) {
        val defaults = (ProfileRegistry.all.firstOrNull { it.id == profileId } ?: RedodoBekenProfile)
            .tempEnvelope.defaults
        setTempThresholds(profileId, defaults)
    }
    fun setCloudSyncAlerts(on: Boolean) {
        _state.update { it.copy(cloudSyncAlerts = on) }
        viewModelScope.launch { store.setCloudSyncAlerts(on) }
        if (on) enqueueTempConfig(_state.value.stageProfile().id)
    }

    /** Queue this profile's threshold config for the one-way cloud push (drained by the uploader).
     *  The device-level seize level (UI-19: its own setting, no longer the ladder top) + alerts-on
     *  flag ride along so the WebUI can drive its own low-pack stage seize (latest-wins server-side). */
    private fun enqueueTempConfig(profileId: String) {
        if (!_state.value.cloudSyncAlerts || !_state.value.enrolled) return
        val t = _state.value.tempThresholdsFor(profileId)
        val env = (ProfileRegistry.all.firstOrNull { it.id == profileId } ?: RedodoBekenProfile).tempEnvelope
        val unit = if (_state.value.tempFahrenheit) "F" else "C"
        val seizeSoc = _state.value.seizeSoc
        val alertsOn = _state.value.alertsOn
        val ranges = engine.state.value.rangeParamsByAddress
        val phoneAlert = _state.value.phoneAlert
        // `enrolled` and the roster are restored in the same state update, so this is never the
        // default roster of a view model that has not loaded its settings yet.
        val roster = _state.value.roster
        viewModelScope.launch {
            store.setPendingTempConfig(
                CloudJson.encodeTempConfig(
                    profileId, t, env, unit, clockMs(), seizeSoc, alertsOn, ranges, phoneAlert, roster, _state.value.dailyDriverId),
            )
        }
    }

    /** Push the seize level / alerts-on to the cloud after a low-battery-alert change,
     *  reusing the per-profile temp-config channel (temp values unchanged, latest-wins). */
    private fun enqueueCapacityConfig() = enqueueTempConfig(_state.value.stageProfile().id)

    fun setLocked(enabled: Boolean) {
        _state.update { it.copy(locked = enabled) }
        viewModelScope.launch { store.setLocked(enabled) }
    }

    fun setLockRequireAuth(on: Boolean) {
        _state.update { it.copy(lockRequireAuth = on) }
        viewModelScope.launch { store.setLockRequireAuth(on) }
    }

    fun setLockShowTime(on: Boolean) {
        _state.update { it.copy(lockShowTime = on) }
        viewModelScope.launch { store.setLockShowTime(on) }
    }
    fun setLockShowWifi(on: Boolean) {
        _state.update { it.copy(lockShowWifi = on) }
        viewModelScope.launch { store.setLockShowWifi(on) }
    }
    fun setLockShowBattery(on: Boolean) {
        _state.update { it.copy(lockShowBattery = on) }
        viewModelScope.launch { store.setLockShowBattery(on) }
    }

    fun setLockLowRefresh(on: Boolean) {
        _state.update { it.copy(lockLowRefresh = on) }
        viewModelScope.launch { store.setLockLowRefresh(on) }
    }

    fun setLockDimScreen(on: Boolean) {
        _state.update { it.copy(lockDimScreen = on) }
        viewModelScope.launch { store.setLockDimScreen(on) }
    }

    fun setLockDimLevel(level: Float) {
        _state.update { it.copy(lockDimLevel = level) }
        viewModelScope.launch { store.setLockDimLevel(level) }
    }

    fun setGpsPauseParked(on: Boolean) {
        _state.update { it.copy(gpsPauseParked = on) }
        viewModelScope.launch { store.setGpsPauseParked(on) }
        engine.setGpsPauseParked(on)
    }

    /** Acknowledge the alert the overlay showed — [shown] is passed up from DangerOverlay (UI-25). */
    fun acknowledgeAlert(shown: StageAlert) = _state.update { it.withAcknowledged(shown) }

    /** Stage inputs → engine (T1.2). Call after ANY change to pin / dynamic / hold / daily driver /
     *  alerts on / seize toggle / seize level: the engine re-resolves at once and the mirror carries it back. */
    private fun pushStageConfig() {
        val s = _state.value
        engine.setStageConfig(
            StageConfig(
                dailyDriverId = s.dailyDriverId,
                dynamicEnabled = s.dynamicStage,
                manualStage = s.manualStage,
                manualPinnedAt = s.manualPinnedAt,
                holdMs = s.stageHoldMinutes * 60_000L,
                seizeThreshold = s.seizeThreshold,
            ),
        )
    }

    /** [UiState.withStageDerivations] on every engine emission; [prevTarget] = the stage before this
     *  emission was mirrored, so a stage change clears the capacity acks (UI-15). */
    private fun applyStageDerivations(prevTarget: StageTarget) {
        val now = clockMs()
        _state.update { it.withStageDerivations(now, prevTarget) }
    }

    override fun onCleared() {
        persistLastTelemetry()
        // Do NOT stop the engine: monitoring must keep running in the background (the foreground
        // service keeps the process alive). Clean shutdown happens on explicit stop or task removal.
        lightSensor.stop()
        super.onCleared()
    }
}
