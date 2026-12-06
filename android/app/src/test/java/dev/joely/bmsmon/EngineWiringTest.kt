package dev.joely.bmsmon

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source guard for the BLE-14 class of bug: fleet-wide capacity notifications were only
 * re-evaluated when a STAGE pack reported, so a dark stage silenced every low-battery
 * notification. The decision itself is pure and tested (StageControlTest); what can't be
 * unit-tested without a GATT fake is that the engine runs it on EVERY BLE event, so pin the
 * wiring textually until T3.2's engine harness exists. Gradle runs unit tests from the module dir.
 */
class EngineWiringTest {

    private val src: String by lazy {
        listOf("src/main/java", "app/src/main/java")
            .map { File(it, "dev/joely/bmsmon/monitor/MonitorEngine.kt") }
            .first { it.isFile }
            .readText()
    }
    private val flat: String get() = src.replace(Regex("\\s+"), " ")

    // Every BLE event of the CURRENT session runs the decision step; one from an ended session
    // (BLE-21) changes nothing, so it decides nothing either — it can no longer move the stage
    // (and persist it) after a Stop.
    @Test fun everyBleEventRunsTheDecisionStep() {
        assertTrue(flat.contains(
            "onPoll = { addr, raw, t -> onPoll(session, addr, raw, t); if (session == currentSession) reevaluate() }",
        ))
        assertTrue(flat.contains(
            "onReachable = { addr, reachable -> onReachable(session, addr, reachable); if (session == currentSession) reevaluate() }",
        ))
    }

    // BLE-21: a callback already running on the control loop when monitoring stopped (cancellation
    // can't interrupt it) must not mark a pack live under MONITORING OFF, post anything, or leak into
    // the next session.
    @Test fun aCallbackFromAnEndedSessionChangesNothing() {
        val stop = flat.substringAfter("fun stop() {").substringBefore("fun persistMonitoringOff(")
        assertTrue("stop() ends the session before tearing BLE down",
            stop.indexOf("currentSession = 0L") in 0 until stop.indexOf("ble.stop()"))
        val start = flat.substringAfter("fun start(roster: Roster,").substringBefore("suspend fun restoreFromPersisted(")
        assertTrue(start.contains("val session = ++sessionSeq"))
        assertTrue("minted before BLE starts", start.indexOf("currentSession = session") in 0 until start.indexOf("ble.start("))
        val bodies = mapOf(
            "private fun onPoll(" to "private fun onReachable(",
            "private fun onReachable(" to "private suspend fun learnTail(",
        )
        for ((from, to) in bodies) {
            val body = flat.substringAfter(from).substringBefore(to)
            assertTrue("$from returns early for an ended session", body.contains("if (session != currentSession) return"))
            assertTrue("$from re-checks inside its state update",
                body.contains("if (session != currentSession || !st.monitoring) return@update st"))
        }
    }

    @Test fun noAlertOrStagePathIsGatedOnStageMembership() {
        assertFalse(Regex("in stageAddrs\\)\\s*(evaluateAlerts|reevaluate)\\(").containsMatchIn(src))
    }

    @Test fun theDecisionStepIsSynchronized() {
        assertTrue(Regex("@Synchronized\\s+private fun reevaluate\\(").containsMatchIn(src))
    }

    // Fix round 1: the user's disconnects must be in force on BLE before the session's first stage
    // push releases BmsRepository's launch barrier (see SessionStartOrderTest for why and what
    // the barrier then plans). start() takes the set from its caller and hands it to ble.start(),
    // which installs it before its control loop runs — never as a follow-up setDisabled.
    @Test fun theDisabledSetIsInForceBeforeTheFirstStagePush() {
        val start = flat
            .substringAfter("fun start(roster: Roster, seed: Map<String, BatteryStatus>, loggingEnabled: Boolean, disabled: Set<String>) {")
            .substringBefore("suspend fun restoreFromPersisted(")
        val taken = start.indexOf("disabledAddrs = disabled.")
        val bleStart = start.indexOf("ble.start(")
        val handedOver = start.indexOf("disabled = disabledAddrs,")
        val firstPush = start.indexOf("markStageAuthoritative() reevaluate()")
        assertTrue("start() takes the disabled set before BLE starts", taken in 0 until bleStart)
        assertTrue("ble.start() receives it", handedOver > bleStart)
        assertTrue("before the first stage push", firstPush > handedOver)
    }

    // forceStage writes stageTarget BEFORE reevaluate(), so applyStage sees no change and would
    // never persist it — a headless restore would then start on an older stage.
    @Test fun forceStagePersistsItsTarget() {
        val body = flat.substringAfter("fun forceStage(target: StageTarget) {").substringBefore("fun setStageConfig(")
        assertTrue(body.contains("persistStage(target)"))
    }

    // M1: a poll worker's cancellation is cooperative, so a frame (or a connect) already in flight
    // when the user disconnects a pack still reaches the engine after setDisabled. It must not mark
    // that pack reachable — a fresh stamp would read LIVE and could alert or seize for up to 60 s.
    @Test fun anInFlightFrameNeverRevivesADisabledPack() {
        val onPoll = flat.substringAfter("private fun onPoll(").substringBefore("private fun onReachable(")
        val early = onPoll.indexOf("if (isDisabled(addr)) return ")
        val update = onPoll.indexOf("_state.update { st ->")
        assertTrue("onPoll returns early for a disabled pack", early in 0 until update)
        val lambda = onPoll.substring(update).substringBefore("val fleet = st.fleet +")
        assertTrue(
            "…and re-checks inside the CAS loop, so a racing setDisabled can't be overtaken",
            lambda.contains("if (isDisabled(addr)) return@update st"),
        )
    }

    // Final-wave MUST-FIX: CLAUDE.md says a refused frame is not logged or uploaded. An undecodable
    // frame used to be logged before the disabled check, and with no re-check of the session at the
    // write: now a disabled pack's frame returns before either branch, and the decode_fail row is
    // written only if the frame is still accepted right at the write.
    @Test fun aRefusedUndecodableFrameIsNeverLogged() {
        val onPoll = flat.substringAfter("private fun onPoll(").substringBefore("private fun onReachable(")
        val disabled = onPoll.indexOf("if (isDisabled(addr)) return ")
        val undecodable = onPoll.indexOf("if (t == null) {")
        assertTrue("the disabled check comes first", disabled in 0 until undecodable)
        val branch = onPoll.substring(undecodable).substringBefore("return }")
        assertTrue(branch.contains(
            "if (logging && session == currentSession && _state.value.monitoring && !isDisabled(addr)) { " +
                "repository.ingestRawOnly(addr, raw, \"decode_fail\", now)",
        ))
        assertEquals("one raw-only write site", 1, Regex(Regex.escape("repository.ingestRawOnly(")).findAll(src).count())
    }

    // Task 8 carry: the temperature notifications read the freshness DECISION view (a seed or a
    // silent pack never raises or holds an alarm — TempAlertsTest), not the raw fleet.
    @Test fun theTemperatureAlarmReadsTheDecisionView() {
        val decide = flat.substringAfter("private fun reevaluate() {").substringBefore("private fun applyStage(")
        assertTrue(decide.contains("evaluateTempAlerts(d.view, nowE)"))
        assertFalse(decide.contains("evaluateTempAlerts(st.fleet"))
    }

    // BLE-24 holds only packs the user hasn't disconnected or removed — and nothing at all with the
    // alerts off, which is what cancels a pack that had already vanished when they were turned off.
    // The temperature hold is per pack too: never the whole stage.
    @Test fun onlyWantedPacksAreHeldAndNothingWithAlertsOff() {
        val decide = flat.substringAfter("private fun reevaluate() {").substringBefore("private fun applyStage(")
        assertTrue(decide.contains("holdable = if (cfg?.alertsOn == true) wantedAddrs(roster, disabledAddrs) else emptySet()"))
        val temp = flat.substringAfter("private fun evaluateTempAlerts(").substringBefore("fun importLegacyCsvIfNeeded(")
        assertTrue(temp.contains("holdable = if (on) wantedAddrs(roster, disabledAddrs) else emptySet()"))
        assertFalse("no whole-stage hold", temp.contains("stageAddrs.isNotEmpty()"))
    }

    @Test fun aDisabledPackIsNeverMarkedReachable() {
        val onReachable = flat.substringAfter("private fun onReachable(")
            .substringBefore("private suspend fun learnTail(")
        assertTrue(onReachable.contains("up = reachable && !isDisabled(addr)"))
        assertTrue(onReachable.contains(".copy(reachable = up)"))
        assertFalse(onReachable.contains(".copy(reachable = reachable)"))
    }

    // BLE-19 / BLE-23: the request is driven on every gate evaluation (a later permission grant is
    // picked up), gpsActive comes from what is actually registered, and a sample reads the fix with
    // the read-time staleness check.
    @Test fun theGpsGateDrivesTheRequestEveryEvaluation() {
        val gate = flat.substringAfter("private fun applyGpsGate(").substringBefore("private fun shutdownGps(")
        assertTrue(gate.contains("val active = driveLocation(run, locationSource)"))
        assertFalse(gate.contains("if (active) locationSource.start() else locationSource.stop()"))
        val onPoll = flat.substringAfter("private fun onPoll(").substringBefore("private fun onReachable(")
        assertTrue(onPoll.contains("locationSource.current(now)"))
    }

    // Final-wave MUST-FIX: every location-mode switch is guarded. The unguarded one in stopPowerLoop()
    // aborted stop() just after it ended the session: BLE kept running with every frame refused, the
    // throw crashed the main-thread caller, and the sticky restart undid the user's Stop.
    @Test fun everyLocationModeSwitchIsGuardedSoStopAlwaysCompletes() {
        assertEquals("one switch site", 1, Regex(Regex.escape("locationSource.setBalanced(")).findAll(src).count())
        assertTrue(flat.contains(
            "private fun applyLocationMode(balanced: Boolean) { runCatching { locationSource.setBalanced(balanced) }",
        ))
        val stopPower = flat.substringAfter("private fun stopPowerLoop() {").substringBefore("}")
        assertTrue(stopPower.contains("applyLocationMode(false)"))
        val powerLoop = flat.substringAfter("private fun startPowerLoop() {").substringBefore("private fun stopPowerLoop()")
        assertTrue(powerLoop.contains("applyLocationMode(d.gpsBalanced)"))
        // stop() reaches its teardown after the power loop: BLE, GPS, the state reset.
        val stop = flat.substringAfter("fun stop() {").substringBefore("fun persistMonitoringOff(")
        val power = stop.indexOf("stopPowerLoop()")
        assertTrue(power in 0 until stop.indexOf("ble.stop()"))
        assertTrue(stop.indexOf("ble.stop()") < stop.indexOf("shutdownGps()"))
    }

    // Final wave: a request Play Services fails after accepting it re-runs the gate, the single
    // writer of gpsActive, under its lock — LocationSource forgets it (LocationSourceTest).
    @Test fun aLostLocationRequestReRunsTheGpsGate() {
        assertTrue(flat.contains("private val locationSource = LocationSource(appContext) { onLocationRequestLost() }"))
        val lost = flat.substringAfter("private fun onLocationRequestLost() {").substringBefore("}")
        assertTrue(lost.contains("runCatching { applyGpsGate(now())"))
        assertTrue(Regex("@Synchronized\\s+private fun applyGpsGate\\(").containsMatchIn(src))
    }

    // Task 6 review carry: a roster left with no wanted pack must stop GPS at once — no BLE frame
    // will drive the gate, and with the wakelock released the 5-min tick may never run.
    @Test fun aRosterEditReRunsTheGpsGate() {
        val body = flat.substringAfter("fun setRoster(roster: Roster) {").substringBefore("fun seedStage(")
        assertTrue(body.contains("if (_state.value.monitoring) { ble.setTargets(roster.allTargets()) applyGpsGate(now())"))
    }

    // M7: no CoroutineExceptionHandler on the engine scope — an unguarded import throw kills the process.
    @Test fun theLegacyCsvImportCannotCrashTheProcess() {
        val body = flat.substringAfter("fun importLegacyCsvIfNeeded(")
            .substringBefore("@Volatile private var gpsWanted")
        assertTrue(body.contains("runCatching { repository.importCsvOnce("))
    }

    // BLE-25: the range pass streams Room pages; it never loads a pack's whole window as a list.
    @Test fun theRangePassStreamsTheWindow() {
        val pass = flat.substringAfter("private suspend fun rangePass()").substringBefore("private fun recomputeLastDischarge(")
        assertTrue(pass.contains("repository.forEachRangeRow(addr, since)"))
        assertFalse(pass.contains("repository.rangeRows("))
    }

    // A2 review M4: powerDecision's chargerFault defaults to false, so dropping the argument would
    // silently turn the screen release off with every other test still green.
    @Test fun thePowerLoopFeedsTheChargerFaultIntoThePowerDecision() {
        val powerLoop = flat.substringAfter("private fun startPowerLoop() {").substringBefore("private fun stopPowerLoop()")
        assertTrue(powerLoop.contains("chargerFault = faultState.fault"))
    }

    // A3 / A2 review M1-M3: the loop never folds the monitor's safe default (stamped 0, so it can't
    // reset the fold or the low-power latch with a fake 100%), ignores a reading older than the last
    // folded one, and so never uploads a made-up snapshot.
    @Test fun thePowerLoopSkipsUnreadAndOutOfOrderReadings() {
        val powerLoop = flat.substringAfter("private fun startPowerLoop() {").substringBefore("private fun stopPowerLoop()")
        assertTrue(powerLoop.contains("if (ps.atElapsedMs <= 0L) return@collect"))
        assertTrue(powerLoop.contains("if (ps.atElapsedMs < lastFoldedAt) return@collect"))
    }

    // SOC estimate (2026-11-18): display and decisions read the estimate; logging, upload and the
    // learners keep the BMS's own values.
    private val onPollBody get() = flat.substringAfter("private fun onPoll(").substringBefore("private fun onReachable(")

    @Test fun theFleetCarriesTheEstimateWhileLoggingAndUploadStayRaw() {
        val onPoll = onPollBody
        assertTrue("the estimate is applied to the raw frame once", onPoll.contains("t.withEstimate(est)"))
        assertTrue("BatteryStatus carries the effective telemetry", onPoll.contains("telemetry = eff, reachable = true"))
        assertTrue("Room logs the raw frame", onPoll.contains("repository.ingest(addr, t, raw,"))
        assertTrue("the upload's soc/remaining_ah stay raw, the estimate rides beside them",
            onPoll.contains("group?.id, t, now, regen,") && onPoll.contains("est = est"))
        assertFalse("nothing logs or uploads the effective telemetry",
            onPoll.contains("repository.ingest(addr, eff") || onPoll.contains("group?.id, eff,"))
    }

    @Test fun chargeEtaAndRangeUseTheEstimate() {
        val onPoll = onPollBody
        assertTrue(onPoll.contains("estimateChargeMinutes( eff.state, eff.soc, eff.current, eff.fullChargeAh, eff.capacityAh,"))
        assertTrue("an estimated pack's ETA is counted in Ah to full, taper included",
            onPoll.contains("estimated = eff.estSource != null, voltageV = eff.voltage,"))
        assertTrue(onPoll.contains("estimatePackRange( eff.state, eff.capacityAh,"))
    }

    @Test fun theTailLearnerTriggerReadsTheRawSoc() {
        val onPoll = onPollBody
        assertTrue(onPoll.contains("prevTel.rawSoc >= TAIL_START_SOC"))
        assertFalse(onPoll.contains("prevTel.soc >= TAIL_START_SOC"))
    }

    @Test fun theEstimatorStepsFromTheRawFrameWithTheEngineRegen() {
        val onPoll = onPollBody
        val regenAt = onPoll.indexOf("val regen = isRegen(t,")
        val step = onPoll.indexOf("stepEstimate(")
        assertTrue("regen is known before the estimator steps", regenAt in 0 until step)
        assertTrue(onPoll.contains("EstReading( tsMs = now, state = t.state, regen = regen, currentA = t.current, " +
            "voltageV = t.voltage, remainingAh = t.capacityAh, fullChargeAh = t.fullChargeAh, soc = t.soc, " +
            "pendingAh = t.pendingAh, parked = group?.id != stageConfig.dailyDriverId, )"))
    }

    // Task 4's replay runs with `seeding` set: live frames then show the raw BMS reading (never
    // higher than the BMS) and never step a state the replay is building. Final review, Important 1:
    // the whole gate — session, seeding, loaded — is judged inside estState's lock, so a stop()+start()
    // between the check and the step can't let an old-session frame step the new session's cleared map.
    @Test fun seedingSkipsTheStepAndShowsTheRawReading() {
        assertTrue(Regex("@Volatile\\s+private var seeding = false").containsMatchIn(src))
        val onPoll = onPollBody
        assertTrue(onPoll.contains(
            "val (est: SocEstimate?, rechargeBy: Long?) = synchronized(estState) { " +
                "if (session != currentSession || seeding || !estLoaded) null to null else {"))
        assertFalse("no gate read outside the lock", onPoll.contains("if (seeding || !estLoaded) null else synchronized"))
        assertTrue(onPoll.contains("val eff = if (est == null) t else t.withEstimate(est)"))
    }

    // The snapshot is taken at the change, under estState's lock, and only while this session's
    // corrections are loaded: between start()'s clear and the load, estState holds nothing worth
    // writing, and writing it would wipe the store (Important 1, path 2).
    @Test fun correctionsArePersistedOnlyWhenWorthIt() {
        val onPoll = onPollBody
        assertTrue(onPoll.contains("if (estPersistWorthy(prev, next)) persistSocCorrections(estSnapshotLocked())"))
        val snap = flat.substringAfter("private fun estSnapshotLocked(): EstSnapshot? =").substringBefore("private fun ")
        assertTrue(snap.contains("if (!estLoaded) null else EstSnapshot(++estSnapSeq, estState.mapValues { it.value.toPersisted() })"))
        val persist = flat.substringAfter("private fun persistSocCorrections(snap: EstSnapshot?): Job? {").substringBefore("private fun ")
        assertTrue("an older snapshot never lands after a newer one", persist.contains("if (snap.seq <= estWrittenSeq) return@withLock"))
        assertTrue(persist.contains("runCatching { settings.setSocCorrections(snap.packs) }"))
    }

    // stop() writes the session's final state (the newest last raw per pack too, Important 2) after
    // ending the session, and the next start()'s load waits for that write before reading.
    @Test fun stopWritesTheFinalStateAndStartWaitsForIt() {
        val stop = flat.substringAfter("fun stop() {").substringBefore("fun ")
        val ended = stop.indexOf("currentSession = 0L")
        val write = stop.indexOf("estFinalWrite = persistSocCorrections(synchronized(estState) { estSnapshotLocked() })")
        assertTrue("final write after the session ends", ended in 0 until write)
        val start = flat.substringAfter("fun start(roster: Roster,").substringBefore("suspend fun restoreFromPersisted(")
        val join = start.indexOf("estFinalWrite?.join()")
        assertTrue("the load waits for the final write", join in 0 until start.indexOf("val saved = settings.load()"))
    }

    @Test fun startLoadsThePersistedCorrections() {
        val start = flat.substringAfter("fun start(roster: Roster,").substringBefore("suspend fun restoreFromPersisted(")
        assertTrue(start.contains("saved.socCorrections.forEach { (a, p) -> estState[a.uppercase()] = p.toPackState() }"))
        assertTrue("estimates wait for the load", start.contains("estLoaded = true"))
    }

    // The daily driver follows the base being driven (model/DailyDriver.kt), headless or not, and
    // a pack's role (daily driver or parked) reaches the estimator with every frame.
    @Test fun everyAcceptedDischargingFrameFeedsTheDailyDriverWatch() {
        val poll = flat.substringAfter("private fun onPoll(session: Long,").substringBefore("private fun onReachable(")
        val at = poll.indexOf("if (group != null && t.current < -0.05f) noteDriving(session, group.id, now)")
        assertTrue("onPoll feeds the watch", at >= 0)
        assertTrue("only a frame the state update accepted", poll.indexOf("if (!accepted) return") in 0 until at)
    }

    @Test fun aDetectedDailyDriverIsAppliedSavedAndAnnounced() {
        val note = flat.substringAfter("private fun noteDriving(session: Long,").substringBefore("private fun onReachable(")
        assertTrue(note.contains("if (session != currentSession) return"))
        assertTrue(note.contains("dailyDriverFrom(driverWatch, current, now)"))
        assertTrue(note.contains("stageConfig = stageConfig.copy(dailyDriverId = next)"))
        assertTrue(note.contains("settings.setDailyDriver(next)"))
        assertTrue(note.contains("_dailyDriverDetected.tryEmit(next)"))
    }

    @Test fun aSessionStartsWithAnEmptyDailyDriverWatch() {
        val start = flat.substringAfter("fun start(roster: Roster,").substringBefore("suspend fun restoreFromPersisted(")
        assertTrue(start.contains("driverWatch = DriverWatch()"))
    }

    @Test fun theEstimatorIsToldWhetherThePackIsParked() {
        assertTrue(flat.contains("parked = group?.id != stageConfig.dailyDriverId"))
    }

    @Test fun theViewModelMirrorsADetectedDailyDriver() {
        val vm = listOf("src/main/java", "app/src/main/java")
            .map { File(it, "dev/joely/bmsmon/BatteryViewModel.kt") }.first { it.isFile }
            .readText().replace(Regex("\\s+"), " ")
        assertTrue(vm.contains("engine.dailyDriverDetected.collect { id -> if (id != _state.value.dailyDriverId) setDailyDriver(id) }"))
    }

    // The recharge-by date of a parked pack: worked out once per frame beside the estimate, shown
    // from BatteryStatus and uploaded as the same value.
    @Test fun theRechargeByDateIsComputedOnceAndCarriedToTheScreenAndTheUpload() {
        val poll = flat.substringAfter("private fun onPoll(session: Long,").substringBefore("private fun noteDriving(")
        assertTrue(poll.contains("estimateOf(next, estReading) to rechargeByMs(next, estReading)"))
        assertTrue(poll.contains("etaFullMin = etaFullMin, range = range, rechargeByMs = rechargeBy,"))
        assertTrue(poll.contains("est = est, rechargeByMs = rechargeBy, )"))
    }

    // The daily driver reaches the server with the roster, and a change of daily driver queues a push.
    @Test fun aDailyDriverChangeIsUploaded() {
        val vm = listOf("src/main/java", "app/src/main/java")
            .map { File(it, "dev/joely/bmsmon/BatteryViewModel.kt") }.first { it.isFile }
            .readText().replace(Regex("\\s+"), " ")
        val set = vm.substringAfter("fun setDailyDriver(id: String) {").substringBefore("fun ")
        assertTrue(set.contains("enqueueCapacityConfig()"))
        assertTrue(vm.contains("phoneAlert, roster, _state.value.dailyDriverId)"))
    }
}
