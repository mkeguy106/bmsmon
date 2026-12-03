package dev.joely.bmsmon.wifi

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.SupplicantState
import android.net.wifi.WifiManager
import android.os.SystemClock
import dev.joely.bmsmon.model.SeenAp

/**
 * What the phone's Wi-Fi is doing: [associated] to a network (whose [ssid] can still be null when
 * Android hides it, e.g. with Location off), its [rssi], and whether Android is mid-join.
 */
data class WifiNow(val ssid: String?, val rssi: Int?, val connecting: Boolean, val associated: Boolean)

enum class JoinResult { REQUESTED, REFUSED, NOT_SAVED }

/**
 * The Wi-Fi calls the keeper needs. `enableNetwork`, `getConfiguredNetworks` and `startScan` are
 * deprecated and refused for ordinary apps targeting Android 10+, but device-owner apps are exempt
 * (bmsmon is the device owner since 2026-11-16), which is what this whole feature rests on.
 *
 * Never toggles the Wi-Fi radio, never disconnects: a switch is `enableNetwork(id, true)` only.
 * Every call swallows its own failure and returns the empty or negative answer, so a refused or
 * throwing Wi-Fi call can never reach the process that runs the chair's battery monitoring.
 */
@Suppress("DEPRECATION")
class WifiControl(context: Context) {
    private val app = context.applicationContext
    private val wifi = app.getSystemService(WifiManager::class.java)
    private val cm = app.getSystemService(ConnectivityManager::class.java)
    private val dpm = app.getSystemService(DevicePolicyManager::class.java)

    fun isDeviceOwner(): Boolean = runCatching { dpm?.isDeviceOwnerApp(app.packageName) == true }.getOrDefault(false)

    fun current(): WifiNow = runCatching {
        val info = wifi?.connectionInfo ?: return@runCatching WifiNow(null, null, false, false)
        val state = info.supplicantState
        if (state == SupplicantState.COMPLETED) {
            val ssid = unquoteSsid(info.ssid)
            WifiNow(ssid, if (ssid != null) info.rssi else null, connecting = false, associated = true)
        } else {
            WifiNow(null, null, connecting = state in CONNECTING, associated = false)
        }
    }.getOrDefault(WifiNow(null, null, connecting = false, associated = false))

    fun scanResults(): List<SeenAp> = runCatching {
        val now = SystemClock.elapsedRealtime()
        wifi?.scanResults.orEmpty().mapNotNull { r ->
            unquoteSsid(r.SSID)?.let { SeenAp(it, r.level, now - r.timestamp / 1000) }
        }
    }.getOrDefault(emptyList())

    /** False when Android throttled or refused the scan; the keeper then uses the cached results. */
    fun startScan(): Boolean = runCatching { wifi?.startScan() == true }.getOrDefault(false)

    fun join(ssid: String): JoinResult = runCatching {
        val id = wifi?.configuredNetworks.orEmpty().firstOrNull { unquoteSsid(it.SSID) == ssid }?.networkId
            ?: return@runCatching JoinResult.NOT_SAVED
        if (wifi?.enableNetwork(id, true) == true) JoinResult.REQUESTED else JoinResult.REFUSED
    }.getOrDefault(JoinResult.REFUSED)

    /** Whether the active Wi-Fi network passed Android's internet check; null when not on Wi-Fi. */
    fun validated(): Boolean? = runCatching {
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork) ?: return@runCatching null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) null
        else caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.getOrNull()

    private companion object {
        val CONNECTING = setOf(
            SupplicantState.AUTHENTICATING,
            SupplicantState.ASSOCIATING,
            SupplicantState.ASSOCIATED,
            SupplicantState.FOUR_WAY_HANDSHAKE,
            SupplicantState.GROUP_HANDSHAKE,
        )
    }
}
