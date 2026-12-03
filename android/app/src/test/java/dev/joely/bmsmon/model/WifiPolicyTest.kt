package dev.joely.bmsmon.model

import dev.joely.bmsmon.wifi.WifiRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiPolicyTest {

    private val condo = OnNet.Known(WifiRole.CONDO)
    private val hotspot = OnNet.Known(WifiRole.HOTSPOT)

    private fun obs(on: OnNet, rssi: Int? = null, condoSeen: Int? = null, hotspotSeen: Int? = null, connecting: Boolean = false) =
        WifiObs(on, rssi, connecting, condoSeen, hotspotSeen)

    /** Runs the policy over [steps] (time to observation), returning every step's output. */
    private fun run(vararg steps: Pair<Long, WifiObs>): List<WifiStep> {
        var s = WifiKeeperState()
        return steps.map { (t, o) -> wifiStep(s, o, t).also { s = it.state } }
    }

    /** Ticks every second from [from] to [to] with the same observation, after [start]; returns the times of joins. */
    private fun joinTimes(start: WifiKeeperState, o: WifiObs, from: Long, to: Long): Pair<List<Long>, WifiKeeperState> {
        var s = start
        val joins = mutableListOf<Long>()
        var t = from
        while (t <= to) {
            val step = wifiStep(s, o, t)
            if (step.join != null) joins += t
            s = step.state
            t += 1_000
        }
        return joins to s
    }

    @Test fun constantsMatchTheSpec() {
        assertEquals(-78, WEAK_DBM); assertEquals(5_000L, WEAK_HOLD_MS)
        assertEquals(-65, GOOD_DBM); assertEquals(30_000L, GOOD_HOLD_MS)
        assertEquals(-75, FAIR_DBM); assertEquals(60_000L, SWITCH_GAP_MS)
        assertEquals(10_000L, FAST_RETRY_MS); assertEquals(120_000L, FAST_WINDOW_MS); assertEquals(60_000L, SLOW_RETRY_MS)
        assertEquals(6_000L, SCAN_WEAK_MS); assertEquals(15_000L, SCAN_HOTSPOT_MS); assertEquals(30_000L, SCAN_FRESH_MS)
        assertEquals(3_000L, TICK_MS)
    }

    @Test fun firstStepOnCondoDoesNothing() {
        val step = run(0L to obs(condo, rssi = -50)).single()
        assertFalse(step.scan); assertNull(step.join)
    }

    @Test fun dropToNothingAttemptsAfterOneTick() {
        val steps = run(
            0L to obs(condo, rssi = -50),
            1_000L to obs(OnNet.None),
            3_999L to obs(OnNet.None),
            4_000L to obs(OnNet.None),
        )
        assertNull(steps[1].join); assertFalse(steps[1].scan)
        assertNull(steps[2].join); assertFalse(steps[2].scan)
        assertTrue(steps[3].scan)
        assertEquals(WifiRole.HOTSPOT, steps[3].join)
    }

    @Test fun nothingPrefersCondoAtFair() {
        assertEquals(WifiRole.CONDO, run(0L to obs(OnNet.None), 3_000L to obs(OnNet.None, condoSeen = -75)).last().join)
        assertEquals(
            WifiRole.HOTSPOT,
            run(0L to obs(OnNet.None), 3_000L to obs(OnNet.None, condoSeen = -76, hotspotSeen = -50)).last().join,
        )
    }

    @Test fun weakCondoAndNoHotspotOnlyScans() {
        val step = run(0L to obs(OnNet.None), 3_000L to obs(OnNet.None, condoSeen = -77)).last()
        assertTrue(step.scan)
        assertNull(step.join)
    }

    @Test fun retryCadenceFastThenSlow() {
        val start = run(0L to obs(OnNet.None)).last().state
        val (joins, _) = joinTimes(start, obs(OnNet.None), 1_000, 240_000)
        val fast = (0..11).map { 3_000L + it * 10_000L } // 3 s … 113 s
        assertEquals(fast + listOf(173_000L, 233_000L), joins)
    }

    @Test fun noJoinWhileAndroidIsConnecting() {
        val steps = run(
            0L to obs(OnNet.None),
            3_000L to obs(OnNet.None, connecting = true),
            6_000L to obs(OnNet.None),
        )
        assertNull(steps[1].join); assertFalse(steps[1].scan)
        assertEquals(WifiRole.HOTSPOT, steps[2].join)
    }

    @Test fun rejoinResetsRetries() {
        val start = run(0L to obs(OnNet.None)).last().state
        val (_, slow) = joinTimes(start, obs(OnNet.None), 1_000, 129_000)
        val back = wifiStep(slow, obs(hotspot, rssi = -40), 130_000).state
        val down = wifiStep(back, obs(OnNet.None), 140_000).state
        val (joins, _) = joinTimes(down, obs(OnNet.None), 141_000, 160_000)
        assertEquals(listOf(143_000L, 153_000L), joins)
    }

    @Test fun weakCondoSwitchesAfterHoldWhenHotspotSeen() {
        val steps = run(
            0L to obs(condo, rssi = -50),
            1_000L to obs(condo, rssi = -79),
            4_000L to obs(condo, rssi = -79, hotspotSeen = -40),
            6_000L to obs(condo, rssi = -79, hotspotSeen = -40),
        )
        assertNull(steps[1].join); assertNull(steps[2].join)
        assertEquals(WifiRole.HOTSPOT, steps[3].join)

        val noHotspot = run(0L to obs(condo, rssi = -50), 1_000L to obs(condo, rssi = -79), 6_000L to obs(condo, rssi = -79))
        assertNull(noHotspot.last().join)
    }

    @Test fun weakCondoRecoveringClearsHold() {
        val steps = run(
            0L to obs(condo, rssi = -50),
            1_000L to obs(condo, rssi = -79, hotspotSeen = -40),
            4_000L to obs(condo, rssi = -78, hotspotSeen = -40),
            6_000L to obs(condo, rssi = -79, hotspotSeen = -40),
            10_000L to obs(condo, rssi = -79, hotspotSeen = -40),
            11_000L to obs(condo, rssi = -79, hotspotSeen = -40),
        )
        assertTrue(steps.take(5).all { it.join == null })
        assertEquals(WifiRole.HOTSPOT, steps[5].join)
    }

    @Test fun hotspotToCondoAfterGoodHold() {
        val good = run(0L to obs(hotspot, rssi = -40), 1_000L to obs(hotspot, rssi = -40, condoSeen = -65),
            30_999L to obs(hotspot, rssi = -40, condoSeen = -65), 31_000L to obs(hotspot, rssi = -40, condoSeen = -65))
        assertNull(good[2].join)
        assertEquals(WifiRole.CONDO, good[3].join)

        val start = run(0L to obs(hotspot, rssi = -40)).last().state
        val (joins, _) = joinTimes(start, obs(hotspot, rssi = -40, condoSeen = -66), 1_000, 200_000)
        assertTrue(joins.isEmpty())
    }

    @Test fun gapBlocksSecondSwitch() {
        val steps = run(
            0L to obs(condo, rssi = -50),
            1_000L to obs(condo, rssi = -79, hotspotSeen = -40),
            6_000L to obs(condo, rssi = -79, hotspotSeen = -40),
        )
        assertEquals(WifiRole.HOTSPOT, steps[2].join)
        val switched = wifiStep(steps[2].state, obs(hotspot, rssi = -40, condoSeen = -60), 9_000).state
        val (joins, _) = joinTimes(switched, obs(hotspot, rssi = -40, condoSeen = -60), 10_000, 80_000)
        assertEquals(69_000L, joins.first())
    }

    @Test fun externalChangeStartsGap() {
        val start = run(0L to obs(condo, rssi = -50), 1_000L to obs(hotspot, rssi = -40, condoSeen = -50)).last().state
        val (joins, _) = joinTimes(start, obs(hotspot, rssi = -40, condoSeen = -50), 2_000, 70_000)
        assertEquals(61_000L, joins.first())
    }

    @Test fun scanCadenceOnHotspotAndWeakCondo() {
        fun scanTimes(o: WifiObs): List<Long> {
            var s = WifiKeeperState()
            val out = mutableListOf<Long>()
            var t = 0L
            while (t <= 31_000) {
                val step = wifiStep(s, o, t)
                if (step.scan) out += t
                s = step.state
                t += 1_000
            }
            return out
        }
        assertEquals(listOf(0L, 15_000L, 30_000L), scanTimes(obs(hotspot, rssi = -40)))
        assertEquals(listOf(0L, 6_000L, 12_000L, 18_000L, 24_000L, 30_000L), scanTimes(obs(condo, rssi = -80)))
        assertTrue(scanTimes(obs(condo, rssi = -50)).isEmpty())
    }

    @Test fun otherNetworkIsLeftAlone() {
        var s = WifiKeeperState()
        var t = 0L
        while (t <= 200_000) {
            val step = wifiStep(s, obs(OnNet.Other, rssi = -85, condoSeen = -40, hotspotSeen = -40), t)
            assertFalse(step.scan); assertNull(step.join)
            s = step.state
            t += 1_000
        }
    }

    @Test fun bestRssiIgnoresStaleAndOtherSsids() {
        val seen = listOf(
            SeenAp("Net A", -70, 1_000),
            SeenAp("Net A", -60, 29_999),
            SeenAp("Net A", -40, 30_000),
            SeenAp("Net B", -30, 0),
        )
        assertEquals(-60, bestRssi(seen, "Net A"))
        assertNull(bestRssi(seen, "Net C"))
        assertNull(bestRssi(seen, null))
    }
}
