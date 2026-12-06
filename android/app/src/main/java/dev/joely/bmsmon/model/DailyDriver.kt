package dev.joely.bmsmon.model

/**
 * Which base is the daily driver, worked out from which base is being driven. Pure: no Android
 * imports, no clock of its own.
 *
 * The owner uses one chair at a time and now and then moves another a few feet. Basis (prod, 160
 * days to 2026-12-05): the daily driver discharged in 172-306 separate minutes a day, 16 in a
 * median hour of use and 5 in a slow one; a spare that was only moved discharged in 1 or 2
 * minutes, on each of the 13 times it happened. So a base driven in [DRIVER_MIN_ACTIVE_MIN]
 * separate minutes within [DRIVER_WINDOW_MS] is the chair in use: four times a spare's longest
 * move, and reached within the first hour of ordinary use.
 */
const val DRIVER_WINDOW_MS = 60 * 60_000L
const val DRIVER_MIN_ACTIVE_MIN = 8

private const val MINUTE_MS = 60_000L
private const val WINDOW_MIN = DRIVER_WINDOW_MS / MINUTE_MS

/** Per base, the wall-clock minutes (epoch minute numbers) in which a pack of it discharged. */
data class DriverWatch(val activeMinutes: Map<String, Set<Long>> = emptyMap())

/** [w] after a discharging frame from a pack of [baseId] at [nowMs]; minutes that have left the
 *  window are dropped, and a base left with none is dropped with them. */
fun observeDischarge(w: DriverWatch, baseId: String, nowMs: Long): DriverWatch {
    val minute = Math.floorDiv(nowMs, MINUTE_MS)
    val already = w.activeMinutes[baseId]
    if (already != null && minute in already) return w
    val cutoff = minute - WINDOW_MIN
    val kept = w.activeMinutes
        .mapValues { (_, ms) -> ms.filterTo(HashSet()) { it > cutoff } as Set<Long> }
        .filterValues { it.isNotEmpty() }
    return DriverWatch(kept + (baseId to ((kept[baseId] ?: emptySet()) + minute)))
}

/**
 * The daily driver at [nowMs]: [current], unless another base was driven in at least
 * [DRIVER_MIN_ACTIVE_MIN] minutes of the last hour and in more of them than [current] was. Of two
 * such bases the one driven more wins (then the lower id, so the answer is stable).
 */
fun dailyDriverFrom(w: DriverWatch, current: String, nowMs: Long): String {
    val cutoff = Math.floorDiv(nowMs, MINUTE_MS) - WINDOW_MIN
    fun count(id: String) = w.activeMinutes[id]?.count { it > cutoff } ?: 0
    val best = w.activeMinutes.keys.filter { it != current }
        .map { it to count(it) }
        .sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })
        .firstOrNull() ?: return current
    return if (best.second >= DRIVER_MIN_ACTIVE_MIN && best.second > count(current)) best.first else current
}
