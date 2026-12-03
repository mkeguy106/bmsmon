package dev.joely.bmsmon.model

import dev.joely.bmsmon.wifi.WifiRole

/**
 * The Wi-Fi keeper's decisions (spec: docs/superpowers/specs/2026-12-02-wifi-keeper-design.md):
 * keep the chair Pixel on the condo Wi-Fi or the iPhone hotspot. Pure: no Android imports, no
 * clock; `nowMs` is `elapsedRealtime`. The Android side (`wifi/WifiKeeper.kt`) only gathers a
 * [WifiObs] every [TICK_MS] and carries out the [WifiStep].
 *
 * Thresholds are the Termux watcher's (2026-11-27, field-used until this replaced it). The retry
 * cadence is shaped by the iPhone: its hotspot stops advertising ~90 s after its last client
 * leaves, and the user's Shortcut re-bounces it when the iPhone leaves the condo Wi-Fi, so the
 * first two minutes after a drop are the ones that count.
 */
const val WEAK_DBM = -78
const val WEAK_HOLD_MS = 5_000L
const val GOOD_DBM = -65
const val GOOD_HOLD_MS = 30_000L
const val FAIR_DBM = -75

/** Google Wifi refused a phone that kept hopping (2026-11-27): at most one condo↔hotspot switch per this. */
const val SWITCH_GAP_MS = 60_000L
const val FAST_RETRY_MS = 10_000L
const val FAST_WINDOW_MS = 120_000L
const val SLOW_RETRY_MS = 60_000L
const val SCAN_WEAK_MS = 6_000L
const val SCAN_HOTSPOT_MS = 15_000L
const val SCAN_FRESH_MS = 30_000L
const val TICK_MS = 3_000L

/** One access point from a Wi-Fi scan: its SSID, signal (dBm) and how old the sighting is. */
data class SeenAp(val ssid: String, val rssi: Int, val ageMs: Long)

/** Which network the phone is on: none, one of the two the keeper manages, or some other one (left alone). */
sealed interface OnNet {
    data object None : OnNet
    data object Other : OnNet
    data class Known(val role: WifiRole) : OnNet
}

/**
 * One look at the Wi-Fi: [rssi] of the joined network, [connecting] while Android is mid-join (the
 * keeper never cuts that off), and the best fresh scan RSSI of each managed network, null if unseen.
 */
data class WifiObs(val on: OnNet, val rssi: Int?, val connecting: Boolean, val condoSeen: Int?, val hotspotSeen: Int?)

/** [on] null = nothing observed yet. Times are `elapsedRealtime` ms. */
data class WifiKeeperState(
    val on: OnNet? = null,
    /** Last change of network, by anyone, or the keeper's last join request: starts [SWITCH_GAP_MS]. */
    val changedAtMs: Long? = null,
    val downSinceMs: Long? = null,
    val lastAttemptAtMs: Long? = null,
    val lastScanAtMs: Long? = null,
    val weakSinceMs: Long? = null,
    val goodSinceMs: Long? = null,
)

data class WifiStep(val state: WifiKeeperState, val scan: Boolean, val join: WifiRole?)

/** The strongest sighting of [ssid] younger than [SCAN_FRESH_MS], or null. */
fun bestRssi(seen: List<SeenAp>, ssid: String?): Int? =
    if (ssid == null) null else seen.filter { it.ssid == ssid && it.ageMs < SCAN_FRESH_MS }.maxOfOrNull { it.rssi }

fun wifiStep(prev: WifiKeeperState, obs: WifiObs, nowMs: Long): WifiStep {
    var s = prev.copy(on = obs.on)
    if (prev.on == null) {
        if (obs.on == OnNet.None) s = s.copy(downSinceMs = nowMs)
    } else if (prev.on != obs.on) {
        s = s.copy(changedAtMs = nowMs, weakSinceMs = null, goodSinceMs = null)
        s = if (obs.on == OnNet.None) s.copy(downSinceMs = nowMs, lastAttemptAtMs = null) else s.copy(downSinceMs = null)
    }
    val gapOk = s.changedAtMs.let { it == null || nowMs - it >= SWITCH_GAP_MS }
    fun due(last: Long?, every: Long) = last == null || nowMs - last >= every

    var scan = false
    var join: WifiRole? = null
    when (val on = obs.on) {
        OnNet.Other -> Unit
        OnNet.None -> {
            val down = s.downSinceMs ?: nowMs
            val attemptDue = if (s.lastAttemptAtMs == null) {
                nowMs - down >= TICK_MS
            } else {
                due(s.lastAttemptAtMs, if (nowMs - down < FAST_WINDOW_MS) FAST_RETRY_MS else SLOW_RETRY_MS)
            }
            if (attemptDue && !obs.connecting) {
                scan = true
                s = s.copy(lastAttemptAtMs = nowMs)
                join = when {
                    obs.condoSeen != null && obs.condoSeen >= FAIR_DBM -> WifiRole.CONDO
                    obs.hotspotSeen != null -> WifiRole.HOTSPOT
                    // Nothing seen: try the hotspot blind, a scan can miss one that was just bounced.
                    obs.condoSeen == null -> WifiRole.HOTSPOT
                    // A weak condo and no hotspot: leave Android's own condo attempt alone.
                    else -> null
                }
            }
        }
        is OnNet.Known -> when (on.role) {
            WifiRole.CONDO -> {
                if (obs.rssi != null && obs.rssi < WEAK_DBM) {
                    val since = s.weakSinceMs ?: nowMs
                    s = s.copy(weakSinceMs = since)
                    scan = due(s.lastScanAtMs, SCAN_WEAK_MS)
                    if (nowMs - since >= WEAK_HOLD_MS && obs.hotspotSeen != null && gapOk) join = WifiRole.HOTSPOT
                } else {
                    s = s.copy(weakSinceMs = null)
                }
            }
            WifiRole.HOTSPOT -> {
                scan = due(s.lastScanAtMs, SCAN_HOTSPOT_MS)
                if (obs.condoSeen != null && obs.condoSeen >= GOOD_DBM) {
                    val since = s.goodSinceMs ?: nowMs
                    s = s.copy(goodSinceMs = since)
                    if (nowMs - since >= GOOD_HOLD_MS && gapOk) join = WifiRole.CONDO
                } else {
                    s = s.copy(goodSinceMs = null)
                }
            }
        }
    }
    if (scan) s = s.copy(lastScanAtMs = nowMs)
    if (join != null) s = s.copy(changedAtMs = nowMs, weakSinceMs = null, goodSinceMs = null)
    return WifiStep(s, scan, join)
}
