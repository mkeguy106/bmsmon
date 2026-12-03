package dev.joely.bmsmon.wifi

import android.content.Context
import android.os.SystemClock
import android.util.Log
import dev.joely.bmsmon.data.FailureLogThrottle
import dev.joely.bmsmon.data.SettingsStore
import dev.joely.bmsmon.data.warnThrottled
import dev.joely.bmsmon.model.OnNet
import dev.joely.bmsmon.model.TICK_MS
import dev.joely.bmsmon.model.WifiKeeperState
import dev.joely.bmsmon.model.WifiObs
import dev.joely.bmsmon.model.bestRssi
import dev.joely.bmsmon.model.wifiStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Keeps the chair Pixel on the condo Wi-Fi or the iPhone hotspot (spec:
 * docs/superpowers/specs/2026-12-02-wifi-keeper-design.md). Every [TICK_MS] it looks at the Wi-Fi,
 * asks the pure [wifiStep] what to do, and scans or joins. Owned by `BmsApp` for the process's
 * lifetime; the monitoring service's wakelock is what keeps the tick running with the screen dark.
 *
 * Runs on its own scope with no lock shared with BLE, and every tick is guarded, so nothing here
 * can stop the battery monitoring. Needs bmsmon to be the device owner; otherwise it stays off.
 * Logcat tag `WifiKeeper`.
 */
class WifiKeeper(context: Context, private val settings: SettingsStore) {
    private val wifi = WifiControl(context)
    private val started = AtomicBoolean(false)
    // The handler is a backstop: an exception escaping a keeper coroutine must never take the
    // process, and with it the battery monitoring, down.
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, t -> Log.e(TAG, "keeper coroutine failed; keeper stopped", t) },
    )
    private val tickFailures = FailureLogThrottle()
    private val scanRefusals = FailureLogThrottle(SCAN_REFUSAL_LOG_MS)

    @Volatile private var roles: WifiRoles? = null

    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            if (!wifi.isDeviceOwner()) {
                Log.w(TAG, "not the device owner: Wi-Fi keeper off")
                return@launch
            }
            launch {
                settings.wifiRoles.logErrors { Log.e(TAG, "roles read failed; keeping the last roles", it) }.collect {
                    roles = it
                    Log.i(TAG, if (it == null) "roles not set: keeper idle" else "roles: condo=${it.condo} hotspot=${it.hotspot}")
                }
            }
            var state = WifiKeeperState()
            var downAtMs: Long? = null
            while (isActive) {
                delay(TICK_MS)
                val now = SystemClock.elapsedRealtime()
                try {
                    val r = roles ?: continue
                    val cur = wifi.current()
                    val on = onNetOf(cur, r)
                    val seen = wifi.scanResults()
                    val obs = WifiObs(on, cur.rssi, cur.connecting, bestRssi(seen, r.condo), bestRssi(seen, r.hotspot))
                    val before = state.on
                    val step = wifiStep(state, obs, now)
                    state = step.state

                    if (before != on) {
                        if (on == OnNet.None) {
                            downAtMs = now
                            Log.i(TAG, "down (was ${name(before)})")
                        } else {
                            val down = downAtMs?.let { " after ${(now - it) / 1000} s" } ?: ""
                            downAtMs = null
                            val which = if (on == OnNet.Other) " (${cur.ssid ?: "name hidden by Android: Location off?"})" else ""
                            Log.i(TAG, "on ${name(on)}$which$down, rssi ${cur.rssi}, validated=${wifi.validated()}")
                        }
                    }
                    if (step.scan && !wifi.startScan()) {
                        warnThrottled(scanRefusals, now, { m, t -> Log.w(TAG, m, t) },
                            "scan refused (throttled? adb: settings put global wifi_scan_throttle_enabled 0)", null)
                    }
                    step.join?.let { role ->
                        val result = wifi.join(r.ssidFor(role))
                        Log.i(TAG, "join $role: $result (on ${name(on)}, rssi ${cur.rssi}, condo ${obs.condoSeen}, hotspot ${obs.hotspotSeen})")
                    }
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    warnThrottled(tickFailures, now, { m, e -> Log.w(TAG, m, e) }, "tick failed", t)
                }
            }
        }
    }

    private fun name(on: OnNet?): String = when (on) {
        null -> "unknown"
        OnNet.None -> "nothing"
        OnNet.Other -> "another network"
        is OnNet.Known -> on.role.name.lowercase()
    }

    private companion object {
        const val TAG = "WifiKeeper"
        const val SCAN_REFUSAL_LOG_MS = 10 * 60_000L
    }
}
