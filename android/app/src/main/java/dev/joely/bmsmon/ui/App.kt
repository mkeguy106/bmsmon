package dev.joely.bmsmon.ui

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.produceState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import android.widget.Toast
import dev.joely.bmsmon.model.LockToggle
import dev.joely.bmsmon.model.lockToggleStep
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import dev.joely.bmsmon.agent.AgentSession
import dev.joely.bmsmon.agent.agentActive
import dev.joely.bmsmon.BatteryViewModel
import dev.joely.bmsmon.BmsDeviceAdminReceiver
import dev.joely.bmsmon.MainActivity
import dev.joely.bmsmon.Screen
import dev.joely.bmsmon.ble.blePermissions
import dev.joely.bmsmon.ble.hasBlePermissions
import dev.joely.bmsmon.model.BRIGHTNESS_RELEASE
import dev.joely.bmsmon.model.SYSTEM_REFRESH_RATE
import dev.joely.bmsmon.model.lockBrightness
import dev.joely.bmsmon.model.lockRefreshRate
import dev.joely.bmsmon.ui.detail.BatteryDetailScreen
import dev.joely.bmsmon.ui.history.GroupHealthScreen
import dev.joely.bmsmon.ui.history.HealthReviewScreen
import dev.joely.bmsmon.ui.history.HistoryLoad
import dev.joely.bmsmon.ui.history.SessionTimelineScreen
import dev.joely.bmsmon.ui.history.loadHistory
import dev.joely.bmsmon.ui.home.AlertPill
import dev.joely.bmsmon.ui.home.DangerOverlay
import dev.joely.bmsmon.ui.home.HomeScreen
import dev.joely.bmsmon.ui.scan.ScanSheet
import dev.joely.bmsmon.ui.settings.SettingsScreen
import dev.joely.bmsmon.ui.theme.Bm
import dev.joely.bmsmon.ui.theme.BmTheme
import dev.joely.bmsmon.ui.theme.ThemeTransitionMillis
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow

@Composable
fun App(vm: BatteryViewModel) {
    val state by vm.state.collectAsState()
    val context = LocalContext.current
    val systemDark = isSystemInDarkTheme()
    LaunchedEffect(systemDark) { vm.applySystemMode(systemDark) }

    // System / gesture back navigates within the app (detail → list, settings → home) instead of
    // exiting the activity. Disabled on Home so back there still backgrounds the app as usual.
    BackHandler(enabled = state.screen != Screen.Home) {
        when (state.screen) {
            Screen.Detail -> vm.closeDetail()
            Screen.Settings -> vm.goHome()
            Screen.History -> vm.goHome()
            Screen.Review -> vm.closeReview()
            Screen.Timeline -> vm.closeTimeline()
            else -> {}
        }
    }

    // Hold the screen on (at the user's brightness) while the app is open, when enabled.
    val activity = context.findActivity()
    val window = activity?.window
    // Locking forces the screen on regardless of the setting; unlocking reverts to the setting.
    // Both are gated on phone power (2026-07-25): the screen is ~136 mAh/h, far and away the app's
    // largest drain, so it is held only on external power and above the low-battery latch. The
    // gate wraps the WHOLE expression — unplugging always lets the display sleep, lock included.
    // Monitoring is unaffected: MonitoringService's wakelock keeps poll cadence with the screen off.
    val keepOn = state.screenHoldAllowed && (state.keepScreenOn || state.locked)
    DisposableEffect(window, keepOn) {
        if (keepOn) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    // Settings › Battery saver: cap the refresh rate and optionally dim, while locked.
    // Both are window-scoped LayoutParams, so they revert automatically when this window loses
    // focus or the process dies — unlike the global peak_refresh_rate / system brightness
    // settings, which would leak our preference into the whole phone.
    //
    // Deliberately NOT gated on state.screenHoldAllowed: that latch stops the screen being *held
    // on*, whereas a lower refresh rate is a saving in every power state.
    val lockRate = lockRefreshRate(state.locked, state.lockLowRefresh)
    val lockDim = lockBrightness(state.locked, state.lockDimScreen, state.lockDimLevel)
    DisposableEffect(window, lockRate, lockDim) {
        window?.let { w ->
            w.attributes = w.attributes.apply {
                preferredRefreshRate = lockRate
                screenBrightness = lockDim
            }
        }
        onDispose {
            window?.let { w ->
                w.attributes = w.attributes.apply {
                    preferredRefreshRate = SYSTEM_REFRESH_RATE
                    screenBrightness = BRIGHTNESS_RELEASE
                }
            }
        }
    }

    // Match the system-bar icon contrast to the resolved theme. With edge-to-edge the bars are
    // transparent and the app background shows through, so in Light mode the icons (clock, signal,
    // *battery*) must switch to dark — otherwise they're white-on-white and unreadable.
    LaunchedEffect(window, state.isDark) {
        // Land the status-bar icon contrast flip mid-crossfade (~halfway through the theme fade), so
        // the icons stay readable against the blending background instead of flipping up front.
        delay(ThemeTransitionMillis / 2L)
        if (window != null) {
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            controller.isAppearanceLightStatusBars = !state.isDark
            controller.isAppearanceLightNavigationBars = !state.isDark
        }
    }

    // Enter/exit Android Lock Task Mode to pin the app while locked. Device-owner-aware:
    // an ordinary install gets screen pinning (escapable via the system gesture); a
    // provisioned device owner gets a true kiosk with no escape gesture. Locking also
    // freezes the orientation (SCREEN_ORIENTATION_LOCKED pins whatever is current at
    // lock time); unlocking reverts to the app/sensor default. After an agent session the
    // re-pin below swaps LOCKED for the fixed orientation the screen had before the session.
    LaunchedEffect(activity, state.locked) {
        val act = activity ?: return@LaunchedEffect
        if (state.locked) {
            act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
            startLockTaskCompat(act)
        } else {
            runCatching { act.stopLockTask() }
            act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    // The effect above runs only when the activity or `locked` changes, so a pin that ended
    // some other way (the lock screen after an unpin for an install, the system's unpin gesture)
    // stayed ended on a mere resume. Re-pin on every resume while locked and unpinned.
    val lockedNow by rememberUpdatedState(state.locked)
    // Agent session (agent/AgentSession.kt): adb lifts the pin for a bounded task. While it runs,
    // no re-pin; when it ends (op end, timeout, Re-pin now) re-pin at once if we're resumed,
    // else on the next resume via the observer below.
    val agentDeadline by AgentSession.deadline.collectAsState()
    val agentNow by rememberUpdatedState(agentActive(agentDeadline, SystemClock.elapsedRealtime()))
    val topResumed by ((activity as? MainActivity)?.isTopResumed ?: remember { MutableStateFlow(true) })
        .collectAsState()
    LaunchedEffect(activity, agentDeadline, topResumed) {
        val act = activity ?: return@LaunchedEffect
        val mode = runCatching {
            (act.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).lockTaskModeState
        }.getOrNull() ?: return@LaunchedEffect
        val deadline = agentDeadline
        if (deadline != null) {
            if (shouldUnpinForAgent(lockedNow, mode, agentActive(deadline, SystemClock.elapsedRealtime()))) {
                runCatching { act.stopLockTask() }
            }
            delay((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0))
            AgentSession.expire(deadline)
        } else {
            // The session is over: first turn the screen back to the rotation it had when the
            // session started (an app the agent opened can rotate it, and SCREEN_ORIENTATION_LOCKED
            // would freeze whatever it is now). A fixed orientation holds it from here on.
            AgentSession.takeRotation()?.let { r ->
                if (lockedNow) act.requestedOrientation = orientationForRotation(r)
            }
            // Re-pin once the session has ended and we hold top focus. While the agent's app on the
            // hidden display holds it, Android refuses the pin; touching our screen or the hidden
            // display closing hands focus back and this runs again.
            if (topResumed && shouldRepin(lockedNow, mode)) startLockTaskCompat(act)
        }
    }
    // Review #1: after a session (a timeout with the PC gone, say) the pin can stay lifted until we
    // regain top focus. Poll the lock-task mode while locked so the stage can say so until it's back.
    val pinMode by produceState(LOCK_TASK_MODE_NONE, activity, state.locked) {
        val act = activity ?: return@produceState
        if (!state.locked) return@produceState
        val am = act.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        while (true) {
            runCatching { am.lockTaskModeState }.getOrNull()?.let { value = it }
            delay(1_000)
        }
    }
    val pinLifted = shouldRepin(state.locked, pinMode, agentDeadline != null)
    // The banner's countdown: ticks once a second only while a session runs.
    val agentRemainingMs by produceState<Long?>(null, agentDeadline) {
        val d = agentDeadline
        if (d == null) { value = null; return@produceState }
        while (true) {
            val left = d - SystemClock.elapsedRealtime()
            value = left.coerceAtLeast(0)
            if (left <= 0) break
            delay(1_000)
        }
    }
    DisposableEffect(activity) {
        val act = activity
        val owner = act as? LifecycleOwner
        val observer = LifecycleEventObserver { _, event ->
            if (event != Lifecycle.Event.ON_RESUME || act == null) return@LifecycleEventObserver
            val mode = runCatching {
                (act.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).lockTaskModeState
            }.getOrNull() ?: return@LifecycleEventObserver
            if (shouldRepin(lockedNow, mode, agentNow)) startLockTaskCompat(act)
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose { owner?.lifecycle?.removeObserver(observer) }
    }

    // The two permissions monitoring would LIKE but never needs: POST_NOTIFICATIONS (13+) for the
    // foreground-service notification, and ACTIVITY_RECOGNITION (10+) for the parked-GPS motion
    // gate. Neither gates monitoring — BLE only needs the BLE permissions — so both results are
    // ignored; a notification denial just loses the ongoing notification, a motion denial just
    // means GNSS is never paused (Settings › Battery saver says so on its own line).
    //
    // ONE launcher, not two, and that is the whole point: ActivityCompat.requestPermissions does
    // not queue. A second request issued while one is still in flight is refused by the platform
    // and immediately dispatched back as an empty cancelled result — so asking for these in
    // sequence in the same frame showed the notification dialog and silently dropped the motion
    // one, with no way for the user to reach it again short of the system settings app (monitoring
    // restores across restarts, so a user who starts it once may never toggle again).
    val extraPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { /* results ignored: monitoring runs regardless of either denial */ }
    fun askExtraPermissions() {
        val wanted = buildList {
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            if (Build.VERSION.SDK_INT >= 29) add(Manifest.permission.ACTIVITY_RECOGNITION)
        }.filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (wanted.isNotEmpty()) extraPermLauncher.launch(wanted.toTypedArray())
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        // Ask the platform, not the result: a request issued while another is in flight comes back
        // as an EMPTY cancelled result, and `all { it }` over an empty map is true — that read as
        // "granted" and started monitoring without the BLE grant.
        if (hasBlePermissions(context)) {
            askExtraPermissions()
            vm.startMonitoring()
        }
    }

    val onMonitorToggle: () -> Unit = {
        if (state.monitoring) {
            vm.stopMonitoring()
        } else if (hasBlePermissions(context)) {
            // Both call sites ask: on any install where BLE is already granted — the real device
            // and every existing user — the toggle takes this branch and permLauncher never fires.
            askExtraPermissions()
            vm.startMonitoring()
        } else {
            permLauncher.launch(blePermissions())
        }
    }

    val bgLocationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* result ignored; foreground GPS still works without background */ }
    val locationPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        if (result.values.any { it } && Build.VERSION.SDK_INT >= 29 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            bgLocationLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        }
    }
    fun askLocationPermission() {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (!fine) {
            locationPermLauncher.launch(arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        } else if (Build.VERSION.SDK_INT >= 29 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            bgLocationLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        }
    }
    val onSetGps: (Boolean) -> Unit = { on ->
        vm.setGpsEnabled(on)
        if (on) askLocationPermission()
    }

    var showScan by remember { mutableStateOf(false) }
    val scanPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result -> if (result.values.all { it }) showScan = true }
    val onAddScan: () -> Unit = {
        if (hasBlePermissions(context)) showScan = true else scanPermLauncher.launch(blePermissions())
    }

    // Grouped action holders (UI-13e): one immutable holder per screen area instead of the old
    // 20–30-lambda call sites. Same lambdas, same wiring — purely mechanical.
    val topBarActions = TopBarActions(
        onCycleAppearance = vm::cycleAppearance,
        onSettings = vm::goSettings,
        onHistory = vm::goHistory,
        onToggleMonitoring = onMonitorToggle,
        onToggleLock = {
            when (lockToggleStep(state.locked, state.lockRequireAuth, unlockAuthAvailable(context))) {
                LockToggle.LOCK -> vm.setLocked(true)
                LockToggle.UNLOCK -> vm.setLocked(false)
                LockToggle.AUTHENTICATE -> {
                    val a = activity
                    if (a == null) {
                        Toast.makeText(context, "Couldn't ask for the phone unlock. Still locked.", Toast.LENGTH_LONG).show()
                    } else {
                        requestUnlockAuth(a, onUnlock = { vm.setLocked(false) }, onStay = { why ->
                            if (why != null) Toast.makeText(context, "Still locked: $why", Toast.LENGTH_LONG).show()
                        })
                    }
                }
            }
        },
    )
    val fleetActions = FleetActions(
        onSetSort = vm::setSort,
        onToggleFilter = vm::toggleFilter,
        onSetFilterBase = vm::setFilterBase,
        onPinBase = { groupId -> vm.pinStage(dev.joely.bmsmon.model.StageTarget.Base(groupId)) },
        onPinSingle = { addr -> vm.pinStage(dev.joely.bmsmon.model.StageTarget.Single(addr)) },
        onDisconnect = vm::disconnectBattery,
        onReconnect = vm::reconnectBattery,
        onDisconnectAll = vm::disconnectAll,
        onReconnectAll = vm::reconnectAll,
        onOpenDetail = vm::openDetail,
        onAddScan = onAddScan,
    )
    val rosterActions = RosterActions(
        onRemove = vm::removeBattery,
        onRename = vm::renameBattery,
        onSetGroup = vm::setBatteryGroup,
        onCreateGroup = vm::createGroupForBattery,
        onRenameGroup = vm::renameGroup,
    )
    val monitoringActions = MonitoringActions(
        onToggleMonitoring = onMonitorToggle,
        onAddScan = onAddScan,
        onSetDailyDriver = vm::setDailyDriver,
        onSetDynamicStage = vm::setDynamicStage,
        onSetStageHold = vm::setStageHold,
    )
    val alertActions = AlertActions(
        onSetAlertsOn = vm::setAlertsOn,
        onToggleThreshold = vm::toggleThreshold,
        onSetCriticalThreshold = vm::setCriticalThreshold,
        onSetSeizeLowToStage = vm::setSeizeLowToStage,
        onResetAlerts = vm::resetAlertsToDefaults,
        onSetSeizeSoc = vm::setSeizeSoc,
        onSetPhoneAlert = vm::setPhoneAlert,
    )
    val tempActions = TempActions(
        onSetTempAlertsEnabled = vm::setTempAlertsEnabled,
        onSetShowTempGauge = vm::setShowTempGauge,
        onSetTempGaugeSide = vm::setTempGaugeSide,
        onSetTempThresholds = vm::setTempThresholds,
        onResetTempThresholds = vm::resetTempThresholds,
        onSetCloudSyncAlerts = vm::setCloudSyncAlerts,
        onToggleTempUnit = vm::toggleTempUnit,
    )
    val appearanceActions = AppearanceActions(
        onSetAppearance = vm::setAppearance,
        onSetAutoLux = vm::setAutoLuxThreshold,
        onSetAccent = vm::setAccent,
        onSetPower = vm::setPower,
        onResetColors = vm::resetColors,
    )
    val displayActions = DisplayActions(
        onSetTempFahrenheit = vm::setTempFahrenheit,
        onSetKeepScreenOn = vm::setKeepScreenOn,
    )
    val lockActions = LockActions(
        onSetLockShowTime = vm::setLockShowTime,
        onSetLockShowWifi = vm::setLockShowWifi,
        onSetLockShowBattery = vm::setLockShowBattery,
        onSetLockRequireAuth = vm::setLockRequireAuth,
    )
    val batterySaverActions = BatterySaverActions(
        onSetLockLowRefresh = vm::setLockLowRefresh,
        onSetLockDimScreen = vm::setLockDimScreen,
        onSetLockDimLevel = vm::setLockDimLevel,
        onSetGpsPauseParked = vm::setGpsPauseParked,
    )
    val dataActions = DataActions(
        onSetLogging = vm::setLogging,
        onClearLog = vm::clearLog,
    )
    val cloudActions = CloudActions(
        onEnroll = vm::enroll,
        onSetCloudEnabled = vm::setCloudEnabled,
        onForget = vm::forgetDevice,
        onSetGpsEnabled = onSetGps,
    )

    // UI-18: the stage alert is decided once, here, and presented on EVERY screen - the full-screen
    // overlay while it flashes; once acknowledged, the status-line pill on Home and a banner elsewhere.
    val alert = state.stageAlert()
    val presentation = alertPresentation(alert, state.screen)
    // A flashing alert closes the transients that would sit above it in their own windows: an open
    // confirmation (via LocalDismissTransients) and the scan sheet. Both can be opened again.
    val dismissTransients = dismissTransientsFor(presentation)
    LaunchedEffect(dismissTransients) { if (dismissTransients) showScan = false }

    BmTheme(dark = state.isDark, accent = state.accent, power = state.power) {
      CompositionLocalProvider(LocalDismissTransients provides dismissTransients) {
        Box(Modifier.fillMaxSize().background(Bm.colors.bg)) {
          val lockStrip = state.locked && (state.lockShowTime || state.lockShowWifi || state.lockShowBattery)
          Column(Modifier.fillMaxSize()) {
            // While locked, screen pinning hides Android's status bar — replicate the chosen
            // system-info items at the very top so battery/time/Wi‑Fi stay visible.
            if (lockStrip) {
                LockStatusBar(state.lockShowTime, state.lockShowWifi, state.lockShowBattery)
            }
            // When the strip is showing it already occupies the status-bar area, so pad only the
            // bottom (nav bar) here — otherwise the top inset is applied twice and content sinks.
            Box(
                Modifier.fillMaxWidth().weight(1f).then(
                    // Strip handles the top; pad only the bottom (nav bar) so content doesn't sink.
                    if (lockStrip) Modifier.windowInsetsPadding(WindowInsets.systemBars.only(WindowInsetsSides.Bottom))
                    else Modifier.systemBarsPadding(),
                ),
            ) {
                Column(Modifier.fillMaxSize()) {
                    if (presentation == AlertPresentation.BANNER) {
                        AlertPill(alert, Modifier.padding(start = 18.dp, end = 18.dp, top = 8.dp, bottom = 4.dp))
                    }
                    Box(Modifier.fillMaxWidth().weight(1f)) {
                        when (state.screen) {
                            Screen.Home -> HomeScreen(
                                state = state,
                                alert = alert,
                                topBar = topBarActions,
                                fleet = fleetActions,
                                rosterEdit = rosterActions,
                                onHomePageChanged = vm::setHomePage,
                                locked = state.locked,
                                agentRemainingMs = agentRemainingMs,
                                onAgentEnd = AgentSession::end,
                                pinLifted = pinLifted,
                                onPinNow = { activity?.let(::startLockTaskCompat) },
                            )
                            // The loaders are main-safe (IO/Default inside — DATA-15); produceState itself
                            // runs on Main, so loadHistory turns any failure into a rendered state rather
                            // than an exception that would kill the process (and monitoring with it).
                            Screen.History -> {
                                val packs by androidx.compose.runtime.produceState<HistoryLoad<List<dev.joely.bmsmon.data.PackHealth>>>(HistoryLoad.Loading, vm) {
                                    value = loadHistory { vm.loadFleetHealth() }
                                }
                                when (val p = packs) {
                                    HistoryLoad.Loading -> HistoryLoading()
                                    is HistoryLoad.Failed -> HistoryFailed(p.error)
                                    is HistoryLoad.Ready -> GroupHealthScreen(packs = p.value, onBack = vm::goHome)
                                }
                            }
                            Screen.Review -> {
                                val addr = state.reviewAddress
                                val pack by androidx.compose.runtime.produceState<HistoryLoad<dev.joely.bmsmon.data.PackHealth?>>(HistoryLoad.Loading, addr) {
                                    value = loadHistory { addr?.let { vm.loadPackHealth(it) } }
                                }
                                when (val p = pack) {
                                    HistoryLoad.Loading -> HistoryLoading()
                                    is HistoryLoad.Failed -> HistoryFailed(p.error)
                                    is HistoryLoad.Ready -> {
                                        val health = p.value
                                        if (health == null) HistoryLoading()
                                        else HealthReviewScreen(pack = health, onBack = vm::closeReview, onOpenTimeline = vm::openTimeline)
                                    }
                                }
                            }
                            Screen.Timeline -> {
                                val sid = state.timelineSession
                                val data by androidx.compose.runtime.produceState<HistoryLoad<Triple<String, dev.joely.bmsmon.data.db.SessionEntity, List<dev.joely.bmsmon.data.TimelineBucket>>?>>(HistoryLoad.Loading, sid) {
                                    value = loadHistory { sid?.let { vm.loadTimeline(it) } }
                                }
                                when (val d = data) {
                                    HistoryLoad.Loading -> HistoryLoading()
                                    is HistoryLoad.Failed -> HistoryFailed(d.error)
                                    is HistoryLoad.Ready -> {
                                        val t = d.value
                                        if (t == null) HistoryLoading()
                                        else SessionTimelineScreen(alias = t.first, session = t.second, buckets = t.third, onBack = vm::closeTimeline)
                                    }
                                }
                            }
                            Screen.Settings -> SettingsScreen(
                                state = state,
                                onBack = vm::goHome,
                                monitoring = monitoringActions,
                                alerts = alertActions,
                                temp = tempActions,
                                appearance = appearanceActions,
                                display = displayActions,
                                lock = lockActions,
                                batterySaver = batterySaverActions,
                                data = dataActions,
                                cloud = cloudActions,
                            )
                            Screen.Detail -> {
                                val addr = state.detailAddress
                                val sessionsFlow = remember(addr) {
                                    if (addr != null) vm.sessionsFor(addr) else kotlinx.coroutines.flow.flowOf(emptyList())
                                }
                                val sessions by sessionsFlow.collectAsState(initial = emptyList())
                                BatteryDetailScreen(state = state, sessions = sessions, onBack = vm::closeDetail,
                                    onOpenReview = { addr?.let(vm::openReview) })
                            }
                        }
                    }
                }
                if (presentation == AlertPresentation.OVERLAY) DangerOverlay(alert, vm::acknowledgeAlert)
            }
          }
            if (showScan && !dismissTransients) {
                ScanSheet(
                    roster = state.roster,
                    onAdd = { address, name -> vm.addBattery(address, name) },
                    onDismiss = { showScan = false },
                )
            }
        }
      }
    }
}

/** Full-screen placeholder while a history surface computes its derived data off Room. */
@Composable
private fun HistoryLoading() {
    Box(Modifier.fillMaxSize().background(Bm.colors.bg), contentAlignment = androidx.compose.ui.Alignment.Center) {
        androidx.compose.material3.Text("Loading…", color = Bm.colors.text3, fontSize = 13.sp)
    }
}

/** Full-screen notice when a history loader threw; back navigation still works via the BackHandler. */
@Composable
private fun HistoryFailed(error: Throwable) {
    LaunchedEffect(error) { android.util.Log.e("App", "history load failed", error) }
    Box(Modifier.fillMaxSize().background(Bm.colors.bg), contentAlignment = androidx.compose.ui.Alignment.Center) {
        androidx.compose.material3.Text(
            "Couldn't load history — press back and try again.",
            color = Bm.colors.text3,
            fontSize = 13.sp,
        )
    }
}

/** Walk the context chain to the hosting Activity (for window-level flags). */
private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * Enter lock-task mode. As device owner, allowlist ourselves first: the pin then takes effect with
 * no "App is pinned" prompt and no escape gesture. The features keep what screen pinning showed:
 * status-bar info, the power menu, and the lock screen (lock-task mode disables it by default).
 */
private fun startLockTaskCompat(activity: Activity) {
    val dpm = activity.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
    if (dpm.isDeviceOwnerApp(activity.packageName)) {
        val admin = ComponentName(activity, BmsDeviceAdminReceiver::class.java)
        runCatching {
            dpm.setLockTaskPackages(admin, arrayOf(activity.packageName))
            dpm.setLockTaskFeatures(
                admin,
                DevicePolicyManager.LOCK_TASK_FEATURE_SYSTEM_INFO or
                    DevicePolicyManager.LOCK_TASK_FEATURE_GLOBAL_ACTIONS or
                    DevicePolicyManager.LOCK_TASK_FEATURE_KEYGUARD,
            )
        }
    }
    // startLockTask throws if another task already holds lock-task mode — never crash the app.
    runCatching { activity.startLockTask() }
}
