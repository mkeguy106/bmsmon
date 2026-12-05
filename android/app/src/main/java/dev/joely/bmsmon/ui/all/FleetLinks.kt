package dev.joely.bmsmon.ui.all

import dev.joely.bmsmon.FilterKey
import dev.joely.bmsmon.model.BatteryGroup
import dev.joely.bmsmon.model.Roster
import dev.joely.bmsmon.model.allTargets
import dev.joely.bmsmon.model.groupViews

/** Which link actions the All Batteries header offers — decided on the ROSTER, never the filtered rows. */
internal data class FleetHeaderActions(val disconnectAll: Boolean, val reconnectAll: Boolean)

internal fun fleetHeaderActions(roster: Roster, disabled: Set<String>, monitoring: Boolean = true): FleetHeaderActions {
    val total = roster.allTargets().size
    val off = userDisconnectedCount(roster, disabled)
    // Reconnect only edits the disabled set, so it is offered whether or not monitoring is on;
    // disconnecting is only meaningful while monitoring.
    return FleetHeaderActions(disconnectAll = monitoring && off < total, reconnectAll = off > 0)
}

/** Case-insensitive membership in the user-disconnected set (addresses are stored uppercased in the engine). */
internal fun isUserDisconnected(address: String, disabled: Set<String>): Boolean =
    disabled.any { it.equals(address, ignoreCase = true) }

/** Roster packs the user disconnected (the disabled set; case-insensitive). */
internal fun userDisconnectedCount(roster: Roster, disabled: Set<String>): Int {
    val off = disabled.map { it.uppercase() }.toSet()
    return roster.allTargets().count { it.address.uppercase() in off }
}

/** The persistent stage line for user-disconnected packs (UI-28) — they no longer alert. */
internal fun disconnectedChipText(count: Int): String? = when {
    count <= 0 -> null
    count == 1 -> "1 PACK DISCONNECTED BY YOU · RECONNECT"
    else -> "$count PACKS DISCONNECTED BY YOU · RECONNECT"
}

/**
 * The bases that hold no pack (a chair kept without its batteries), as the All Batteries list shows
 * them under the current filters: never "reachable" or "active", and subject to the base filters.
 */
internal fun emptyBaseRows(
    roster: Roster, filters: Set<FilterKey>, filterBaseId: String, dailyDriverId: String,
): List<BatteryGroup> {
    if (FilterKey.ReachableOnly in filters || FilterKey.ActiveOnly in filters) return emptyList()
    return roster.groupViews().filter { g ->
        g.targets.isEmpty() &&
            (FilterKey.ByBase !in filters || g.id == filterBaseId) &&
            (FilterKey.DailyDriverOnly !in filters || g.id == dailyDriverId)
    }
}
