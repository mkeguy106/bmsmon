package dev.joely.bmsmon.agent

import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.SystemClock
import android.util.Log
import android.view.Display
import dev.joely.bmsmon.BmsApp
import dev.joely.bmsmon.model.DEFAULT_ROSTER
import dev.joely.bmsmon.model.batteryAt
import dev.joely.bmsmon.model.removeBattery
import dev.joely.bmsmon.wifi.WifiControl
import dev.joely.bmsmon.wifi.WifiRoles
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import dev.joely.bmsmon.wifi.WifiOp
import dev.joely.bmsmon.wifi.parseWifiOp

/**
 * `adb shell am broadcast -n dev.joely.bmsmon/.agent.AgentSessionReceiver --es op start --ei minutes 15`
 * (`--es op end` ends it). The manifest guards it with android.permission.DUMP, which adb's shell
 * holds. An installed app could hold it only via a privileged system image or an explicit
 * `adb shell pm grant`, so a session can only be started from inside the adb trust boundary.
 *
 * `--es op release-owner` is the undo for `dpm set-device-owner`: Android offers no adb command to
 * remove a device owner from a non-testOnly app, and Settings cannot either, so without this only
 * a factory reset could. Behind the same DUMP guard, so only adb can do it.
 *
 * `--es op lock-off` turns locked mode off (the way out if the phone-unlock prompt cannot run).
 *
 * `--es op wifi-roles|wifi-join|wifi-status` drive the Wi-Fi keeper ([handleWifi]).
 *
 * `--es op remove-battery --es address <MAC>` removes a pack from the roster, as the list's own
 * "Remove battery" does (its base stays, with no batteries if that was its last pack).
 */
class AgentSessionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val wifiOp = parseWifiOp(
            intent.getStringExtra("op"), intent.getStringExtra("condo"), intent.getStringExtra("hotspot"),
            intent.getStringExtra("role"), intent.getStringExtra("ssid"),
        )
        if (wifiOp != null) return handleWifi(context, wifiOp)
        val rosterOp = parseRosterOp(intent.getStringExtra("op"), intent.getStringExtra("address"))
        if (rosterOp != null) return handleRoster(context, rosterOp)
        val minutes = if (intent.hasExtra("minutes")) intent.getIntExtra("minutes", 0) else null
        when (val op = parseAgentOp(intent.getStringExtra("op"), minutes)) {
            is AgentOp.Start -> {
                // Note the screen's rotation before the pin lifts; the re-pin restores it.
                val rotation = runCatching {
                    context.getSystemService(DisplayManager::class.java)
                        ?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation
                }.getOrNull()
                AgentSession.start(op.minutes, SystemClock.elapsedRealtime(), rotation)
                Log.i(TAG, "session start: ${op.minutes} min, rotation $rotation")
            }
            AgentOp.End -> {
                AgentSession.end()
                Log.i(TAG, "session end")
            }
            AgentOp.ReleaseOwner -> {
                val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
                if (dpm.isDeviceOwnerApp(context.packageName)) {
                    dpm.clearDeviceOwnerApp(context.packageName)
                    Log.i(TAG, "device owner released")
                } else {
                    Log.w(TAG, "release-owner ignored: not the device owner")
                }
            }
            AgentOp.LockOff -> {
                val settings = (context.applicationContext as BmsApp).settings
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        settings.setLocked(false)
                        LockRequests.requestOff()
                        Log.i(TAG, "locked mode off")
                    } catch (t: Throwable) {
                        Log.w(TAG, "lock-off failed", t)
                    } finally {
                        pending.finish()
                    }
                }
            }
            null -> Log.w(TAG, "ignored: unknown op")
        }
    }

    /** Roster ops: DataStore work, so off the main thread under [goAsync]. */
    private fun handleRoster(context: Context, op: RosterOp) {
        val app = context.applicationContext as BmsApp
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                when (op) {
                    is RosterOp.Remove -> {
                        val p = app.settings.load()
                        val roster = p.roster ?: DEFAULT_ROSTER
                        if (roster.batteryAt(op.address) == null) {
                            Log.w(TAG, "remove-battery ignored: ${op.address} is not in the roster")
                        } else {
                            val next = roster.removeBattery(op.address)
                            app.settings.setRoster(next)
                            app.settings.setDisabled(
                                (p.disabledAddrs ?: emptySet()).filterNot { it.equals(op.address, ignoreCase = true) }.toSet(),
                            )
                            // On the main thread, where the app itself edits the roster.
                            withContext(Dispatchers.Main) { app.engine.setRoster(next) }
                            // A running app repeats the removal on its own state (and queues the
                            // roster upload); with no app up, the next start loads what was saved.
                            RosterRequests.requestRemove(op.address)
                            Log.i(TAG, "removed ${op.address} from the roster (${next.batteries.size} packs left)")
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "roster op failed", t)
            } finally {
                pending.finish()
            }
        }
    }

    /**
     * Wi-Fi keeper ops. Role reads and writes go through DataStore, so they run off the main thread
     * under [goAsync]; the receiver is finished in `finally` whatever happens.
     */
    private fun handleWifi(context: Context, op: WifiOp) {
        val settings = (context.applicationContext as BmsApp).settings
        val wifi = WifiControl(context)
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                when (op) {
                    is WifiOp.SetRoles -> {
                        settings.setWifiRoles(WifiRoles(op.condo, op.hotspot))
                        Log.i(WIFI_TAG, "roles set: condo=${op.condo} hotspot=${op.hotspot}")
                    }
                    is WifiOp.Join -> {
                        val ssid = op.ssid ?: settings.wifiRoles.first()?.ssidFor(op.role ?: return@launch)
                        if (ssid == null) Log.w(WIFI_TAG, "join ${op.role}: roles not set")
                        else Log.i(WIFI_TAG, "join $ssid: ${wifi.join(ssid)}")
                    }
                    WifiOp.Status -> {
                        val seen = wifi.scanResults().sortedByDescending { it.rssi }.take(5)
                            .joinToString { "${it.ssid} ${it.rssi} (${it.ageMs / 1000} s)" }
                        Log.i(
                            WIFI_TAG,
                            "status: deviceOwner=${wifi.isDeviceOwner()} roles=${settings.wifiRoles.first()} " +
                                "now=${wifi.current()} validated=${wifi.validated()} seen=[$seen]",
                        )
                    }
                }
            } catch (t: Throwable) {
                Log.w(WIFI_TAG, "wifi op $op failed", t)
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        const val TAG = "AgentSession"
        const val WIFI_TAG = "WifiKeeper"
    }
}
