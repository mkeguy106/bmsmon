package dev.joely.bmsmon

import dev.joely.bmsmon.model.BatteryState
import dev.joely.bmsmon.model.DrainModel
import dev.joely.bmsmon.model.EstPackState
import dev.joely.bmsmon.model.EstReading
import dev.joely.bmsmon.model.EstSource
import dev.joely.bmsmon.model.RECHARGE_AT_PCT
import dev.joely.bmsmon.model.SocCorrection
import dev.joely.bmsmon.model.rechargeByMs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** When a parked pack will reach the recharge level at its parked drain rate. */
class RechargeByTest {
    private val day = 86_400_000L
    private val hour = 3_600_000L
    private val t0 = 1_795_740_000_000L   // a whole hour (2026-11-27)
    private val full = 105f
    private val atAh = full * RECHARGE_AT_PCT / 100f   // 31.5 Ah

    private fun rd(
        tsMs: Long, rawAh: Float = 105f, parked: Boolean = true,
        state: BatteryState = BatteryState.Idle, currentA: Float = 0f, fullAh: Float = full,
    ) = EstReading(
        tsMs = tsMs, state = state, regen = false, currentA = currentA, voltageV = 13.34f,
        remainingAh = rawAh, fullChargeAh = fullAh, soc = 99f, parked = parked,
    )

    /** Fully charged at [t0] and parked ever since. */
    private fun parkedSinceCharge(rate: Float? = null) = EstPackState(
        drain = DrainModel(anchorAtMs = t0, anchorRawAh = 105f, parkedAhPerDay = rate,
            parkedMs = 0L, parkedSinceMs = t0),
    )

    private fun days(ah: Float, rate: Float) = (ah / rate * day).toLong()

    @Test fun aParkedPackReachesTheRechargeLevelAtTheSeedRate() {
        // 105 Ah at the charge, 0.4 Ah a day: 73.5 Ah above 31.5 Ah is 183.75 days.
        val by = rechargeByMs(parkedSinceCharge(), rd(t0 + 10 * day))!!
        assertEquals(t0 + days(105f - atAh, 0.4f).toDouble(), by.toDouble(), hour.toDouble())
    }

    @Test fun theDateDoesNotMoveAsTheDaysPass() {
        val s = parkedSinceCharge()
        val early = rechargeByMs(s, rd(t0 + 2 * day))!!
        val late = rechargeByMs(s, rd(t0 + 90 * day))!!
        assertEquals(early.toDouble(), late.toDouble(), hour.toDouble())
    }

    @Test fun itIsAWholeHour() {
        assertEquals(0L, rechargeByMs(parkedSinceCharge(), rd(t0 + 10 * day + 12_345L))!! % hour)
    }

    @Test fun aLearnedParkedRateIsUsed() {
        val by = rechargeByMs(parkedSinceCharge(rate = 0.25f), rd(t0 + 10 * day))!!
        assertEquals(t0 + days(105f - atAh, 0.25f).toDouble(), by.toDouble(), hour.toDouble())
    }

    @Test fun aLearnedRateNearZeroDoesNotPushTheDateOutForever() {
        // At a learned 0 Ah/day the estimate has not fallen, so the date counts from the reading.
        val now = t0 + 10 * day
        val by = rechargeByMs(parkedSinceCharge(rate = 0f), rd(now))!!
        assertEquals(now + days(105f - atAh, 0.05f).toDouble(), by.toDouble(), hour.toDouble())
    }

    @Test fun theDailyDriverHasNone() {
        val s = EstPackState(drain = DrainModel(anchorAtMs = t0, anchorRawAh = 105f, parkedMs = 0L))
        assertNull(rechargeByMs(s, rd(t0 + 2 * day, parked = false)))
    }

    @Test fun aChargingPackHasNone() {
        assertNull(rechargeByMs(parkedSinceCharge(),
            rd(t0 + 10 * day, rawAh = 90f, state = BatteryState.Charging, currentA = 8f)))
    }

    @Test fun aVoltageCorrectedPackWithNoFullChargeSeenCountsFromItsCorrection() {
        // Base 2023: no full charge seen, the counter at 104.6 Ah held down to 47.5 Ah by voltage.
        // The estimate does not fall by itself, so the date counts from the correction, not from now.
        val set = t0 - 2 * day
        val s = EstPackState(
            correction = SocCorrection(57.1f, EstSource.VOLTAGE, set),
            drain = DrainModel(parkedMs = 0L, parkedSinceMs = t0),
        )
        val want = set + days(104.6f - 57.1f - atAh, 0.4f)
        assertEquals(want.toDouble(), rechargeByMs(s, rd(t0 + 10 * day, rawAh = 104.6f))!!.toDouble(), hour.toDouble())
        assertEquals(want.toDouble(), rechargeByMs(s, rd(t0 + 30 * day, rawAh = 104.6f))!!.toDouble(), hour.toDouble())
    }

    @Test fun aPackWithNothingToGoOnHasNone() {
        // No full charge seen and no correction: the estimate is the BMS's own counter, which a
        // parked pack's counter holds at 99 % for months.
        assertNull(rechargeByMs(EstPackState(drain = DrainModel(parkedMs = 0L, parkedSinceMs = t0)), rd(t0 + day)))
    }

    @Test fun aPackAlreadyBelowTheLevelIsDueNow() {
        val s = EstPackState(
            correction = SocCorrection(80f, EstSource.VOLTAGE, t0),
            drain = DrainModel(parkedMs = 0L, parkedSinceMs = t0),
        )
        val now = t0 + 5 * day
        assertTrue(rechargeByMs(s, rd(now, rawAh = 104.6f))!! <= now)   // 24.6 Ah, under 31.5
    }

    @Test fun anUnusableReadingHasNone() {
        assertNull(rechargeByMs(parkedSinceCharge(), rd(t0 + day, fullAh = 0f)))
    }
}
