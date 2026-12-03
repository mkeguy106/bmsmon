package dev.joely.bmsmon.wifi

import dev.joely.bmsmon.model.OnNet
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch

/**
 * The two networks the Wi-Fi keeper moves the phone between (spec:
 * docs/superpowers/specs/2026-12-02-wifi-keeper-design.md). Which saved SSID plays which role is
 * set on the phone over the agent receiver and never written into this (public) repo.
 */
enum class WifiRole { CONDO, HOTSPOT }

/** Which saved SSID plays which [WifiRole]; stored on the phone only (SettingsStore.wifiRoles). */
data class WifiRoles(val condo: String, val hotspot: String) {
    fun ssidFor(role: WifiRole): String = when (role) {
        WifiRole.CONDO -> condo
        WifiRole.HOTSPOT -> hotspot
    }

    fun roleOf(ssid: String?): WifiRole? = when (ssid) {
        null -> null
        condo -> WifiRole.CONDO
        hotspot -> WifiRole.HOTSPOT
        else -> null
    }
}

/** Wi-Fi ops on the DUMP-guarded agent receiver; see [parseWifiOp]. */
sealed interface WifiOp {
    /** `--es op wifi-roles --es condo <ssid> --es hotspot <ssid>` */
    data class SetRoles(val condo: String, val hotspot: String) : WifiOp

    /** `--es op wifi-join --es role condo|hotspot`, or `--es ssid <ssid>`: one join, now. */
    data class Join(val role: WifiRole?, val ssid: String?) : WifiOp

    /** `--es op wifi-status`: log what the keeper sees. */
    data object Status : WifiOp
}

/** An SSID is 1..32 bytes; names here are typed by hand, so 32 chars is the practical cap. */
private const val SSID_MAX = 32

private fun validSsid(s: String?): String? = s?.takeIf { it.isNotBlank() && it.length <= SSID_MAX }

/** Null for anything that is not a well-formed Wi-Fi op (other agent ops included). */
fun parseWifiOp(op: String?, condo: String?, hotspot: String?, role: String?, ssid: String?): WifiOp? = when (op) {
    "wifi-roles" -> {
        val c = validSsid(condo)
        val h = validSsid(hotspot)
        if (c != null && h != null && c != h) WifiOp.SetRoles(c, h) else null
    }
    "wifi-join" -> when {
        role == "condo" -> WifiOp.Join(WifiRole.CONDO, null)
        role == "hotspot" -> WifiOp.Join(WifiRole.HOTSPOT, null)
        role != null -> null
        else -> validSsid(ssid)?.let { WifiOp.Join(null, it) }
    }
    "wifi-status" -> WifiOp.Status
    else -> null
}

/**
 * Android reports a named network's SSID in double quotes (`"name"`) and `<unknown ssid>` when it
 * withholds it; this gives the bare name, or null when there is none.
 */
fun unquoteSsid(raw: String?): String? {
    if (raw == null || raw == "<unknown ssid>") return null
    val s = if (raw.length >= 2 && raw.startsWith('"') && raw.endsWith('"')) raw.substring(1, raw.length - 1) else raw
    return s.ifEmpty { null }
}

/**
 * Which network the phone is on, for the keeper. Joined with the name hidden (Android withholds
 * the SSID without location access) is [OnNet.Other], never [OnNet.None]: the keeper must not
 * "rejoin" a phone that is already connected, which would knock it off a working network.
 */
fun onNetOf(now: WifiNow, roles: WifiRoles): OnNet = when {
    !now.associated -> OnNet.None
    else -> roles.roleOf(now.ssid)?.let { OnNet.Known(it) } ?: OnNet.Other
}

/** Ends the flow on an error, reporting it, instead of letting it escape into the collector's scope. */
fun <T> Flow<T>.logErrors(onError: (Throwable) -> Unit): Flow<T> = catch { onError(it) }
