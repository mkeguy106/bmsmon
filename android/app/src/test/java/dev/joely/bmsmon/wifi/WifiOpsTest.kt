package dev.joely.bmsmon.wifi

import dev.joely.bmsmon.model.OnNet
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class WifiOpsTest {

    @Test fun rolesParse() =
        assertEquals(WifiOp.SetRoles("Net A", "Net B"), parseWifiOp("wifi-roles", "Net A", "Net B", null, null))

    @Test fun rolesNeedTwoDistinctNonBlankNamesOfAtMost32Chars() {
        assertNull(parseWifiOp("wifi-roles", "", "Net B", null, null))
        assertNull(parseWifiOp("wifi-roles", "Net A", "  ", null, null))
        assertNull(parseWifiOp("wifi-roles", null, "Net B", null, null))
        assertNull(parseWifiOp("wifi-roles", "Net A", null, null, null))
        assertNull(parseWifiOp("wifi-roles", "Net A", "Net A", null, null))
        assertNull(parseWifiOp("wifi-roles", "x".repeat(33), "Net B", null, null))
        assertEquals(
            WifiOp.SetRoles("x".repeat(32), "Net B"),
            parseWifiOp("wifi-roles", "x".repeat(32), "Net B", null, null),
        )
    }

    @Test fun joinByRoleOrSsid() {
        assertEquals(WifiOp.Join(WifiRole.CONDO, null), parseWifiOp("wifi-join", null, null, "condo", null))
        assertEquals(WifiOp.Join(WifiRole.HOTSPOT, null), parseWifiOp("wifi-join", null, null, "hotspot", null))
        assertEquals(WifiOp.Join(null, "Net C"), parseWifiOp("wifi-join", null, null, null, "Net C"))
    }

    @Test fun joinNeedsAKnownRoleOrAnSsid() {
        assertNull(parseWifiOp("wifi-join", null, null, null, null))
        assertNull(parseWifiOp("wifi-join", null, null, "cafe", null))
        assertNull(parseWifiOp("wifi-join", null, null, null, " "))
    }

    @Test fun statusParses() = assertEquals(WifiOp.Status, parseWifiOp("wifi-status", null, null, null, null))

    @Test fun otherOpsAreNotWifiOps() {
        assertNull(parseWifiOp("start", null, null, null, null))
        assertNull(parseWifiOp(null, null, null, null, null))
    }

    @Test fun unquoteSsidStripsOnlyQuotes() {
        assertEquals("Net A", unquoteSsid("\"Net A\""))
        assertEquals("Net A", unquoteSsid("Net A"))
        assertEquals("Roll'n B", unquoteSsid("\"Roll'n B\""))
    }

    @Test fun unknownOrEmptySsidIsNull() {
        assertNull(unquoteSsid("<unknown ssid>"))
        assertNull(unquoteSsid(""))
        assertNull(unquoteSsid("\"\""))
        assertNull(unquoteSsid(null))
    }

    @Test fun rolesMapSsidsBothWays() {
        val roles = WifiRoles(condo = "Net A", hotspot = "Net B")
        assertEquals(WifiRole.CONDO, roles.roleOf("Net A"))
        assertEquals(WifiRole.HOTSPOT, roles.roleOf("Net B"))
        assertNull(roles.roleOf("Net C"))
        assertNull(roles.roleOf(null))
        for (r in WifiRole.entries) assertEquals(r, roles.roleOf(roles.ssidFor(r)))
    }

    private val roles = WifiRoles(condo = "Net A", hotspot = "Net B")

    @Test fun joinedNetworksMapToTheirRole() {
        assertEquals(OnNet.Known(WifiRole.CONDO), onNetOf(WifiNow("Net A", -50, false, associated = true), roles))
        assertEquals(OnNet.Known(WifiRole.HOTSPOT), onNetOf(WifiNow("Net B", -50, false, associated = true), roles))
        assertEquals(OnNet.Other, onNetOf(WifiNow("Cafe", -50, false, associated = true), roles))
    }

    /** Android hides the SSID without location access: still joined, so the keeper must leave it alone. */
    @Test fun joinedButNameHiddenIsLeftAlone() =
        assertEquals(OnNet.Other, onNetOf(WifiNow(null, null, false, associated = true), roles))

    @Test fun notJoinedIsNone() {
        assertEquals(OnNet.None, onNetOf(WifiNow(null, null, false, associated = false), roles))
        assertEquals(OnNet.None, onNetOf(WifiNow(null, null, true, associated = false), roles))
    }

    /** A settings read that throws must end the roles flow, never escape into the keeper's scope. */
    @Test fun rolesFlowErrorsAreContained() = runBlocking {
        var caught: Throwable? = null
        val got = flow { emit(roles); throw IllegalStateException("boom") }.logErrors { caught = it }.toList()
        assertEquals(listOf(roles), got)
        assertTrue(caught is IllegalStateException)
    }
}
