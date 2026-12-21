package dev.joely.bmsmon

import dev.joely.bmsmon.model.BatteryState
import dev.joely.bmsmon.model.ETA_FINISHING
import dev.joely.bmsmon.model.chargeEtaText
import dev.joely.bmsmon.model.estimateChargeMinutes
import dev.joely.bmsmon.model.formatEtaMinutes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChargeEstimateTest {
    private val charging = BatteryState.Charging

    @Test fun bulkRegionAddsCoulombPlusTail() {
        // 98% of 105Ah = 102.9Ah; minus 85.8 remaining = 17.1Ah; /8.1A*60 = 126.67min; +45 tail.
        val m = estimateChargeMinutes(charging, soc = 81f, currentA = 8.1f,
            fullChargeAh = 105f, remainingAh = 85.8f, regen = false, tailMin = 45f)!!
        assertEquals(171.67f, m, 0.5f)
    }

    @Test fun tailRegionScalesLearnedConstant() {
        // soc 99 -> half of the 98..100 band remains -> 45 * 0.5.
        val m = estimateChargeMinutes(charging, soc = 99f, currentA = 3f,
            fullChargeAh = 105f, remainingAh = 104f, regen = false, tailMin = 45f)!!
        assertEquals(22.5f, m, 0.01f)
    }

    @Test fun nullWhenNotCharging() {
        assertNull(estimateChargeMinutes(BatteryState.Idle, 80f, 8f, 105f, 84f, false, 45f))
    }

    @Test fun nullWhenRegen() {
        assertNull(estimateChargeMinutes(charging, 80f, 8f, 105f, 84f, regen = true, tailMin = 45f))
    }

    @Test fun aFullCounterStillChargingIsFinishing() {
        // The counter runs on past full (111-113 Ah) while the charger is still delivering.
        assertEquals(ETA_FINISHING, estimateChargeMinutes(charging, 100f, 8f, 105f, 112f, false, 45f))
        assertNull(estimateChargeMinutes(charging, 100f, 0f, 105f, 105f, false, 45f))
        assertNull(estimateChargeMinutes(BatteryState.Idle, 100f, 0f, 105f, 105f, false, 45f))
    }

    @Test fun nullWhenBulkHasNoCurrent() {
        assertNull(estimateChargeMinutes(charging, 80f, 0f, 105f, 84f, false, 45f))
    }

    @Test fun nullWhenCapacityUnknown() {
        assertNull(estimateChargeMinutes(charging, 80f, 8f, 0f, 0f, false, 45f))
    }

    // An estimated pack is counted in real Ah all the way to full: no learned tail. Measured on
    // 30 full charges (both 2012 packs, 2026-09..11): the last 10.5 Ah took 80.2-84.3 min against
    // 78.3-80.8 at the bulk current, the last 2.1 Ah 17.6-20.0 against 15.6-16.2.
    @Test fun anEstimatedPackCountsAhToFullPlusTheTaper() {
        // 100.44 - 74.72 = 25.72 Ah; / 8.28 A * 60 = 186.4 min; + 2.5.
        val m = estimateChargeMinutes(charging, soc = 74f, currentA = 8.28f, fullChargeAh = 100.44f,
            remainingAh = 74.72f, regen = false, tailMin = 70f, estimated = true)!!
        assertEquals(188.9f, m, 0.1f)
    }

    @Test fun anEstimatedPackAboveNinetyEightStillCountsAh() {
        // 1.05 Ah to go at 8 A = 7.9 min + 2.5, not half of the learned tail.
        val m = estimateChargeMinutes(charging, soc = 99f, currentA = 8f, fullChargeAh = 105f,
            remainingAh = 103.95f, regen = false, tailMin = 70f, estimated = true)!!
        assertEquals(10.4f, m, 0.1f)
    }

    @Test fun anEstimatedPackRoundedToAHundredStillHasItsLastMinutes() {
        val m = estimateChargeMinutes(charging, soc = 100f, currentA = 8f, fullChargeAh = 105f,
            remainingAh = 104.6f, regen = false, tailMin = 70f, estimated = true)!!
        assertEquals(5.5f, m, 0.1f)
    }

    // Base 2012, prod, 2026-12-15: 2012-A's estimate started 3.2 Ah high, reached full 20 min
    // before the charger stopped, and the time left went blank while it was still charging.
    @Test fun anEstimatedPackAtFullButStillChargingIsFinishing() {
        assertEquals(ETA_FINISHING,
            estimateChargeMinutes(charging, 100f, 8f, 105f, 105f, false, 70f, estimated = true, voltageV = 13.6f))
        // On the taper too, down to the last measurable current.
        assertEquals(ETA_FINISHING,
            estimateChargeMinutes(charging, 100f, 1.1f, 105f, 105f, false, 70f, estimated = true, voltageV = 14.3f))
    }

    @Test fun anEstimatedPackAtFullIsNotFinishingOnceTheChargerStops() {
        assertNull(estimateChargeMinutes(charging, 100f, 0f, 105f, 105f, false, 70f, estimated = true))
        assertNull(estimateChargeMinutes(BatteryState.Idle, 100f, 0f, 105f, 105f, false, 70f, estimated = true))
        assertNull(estimateChargeMinutes(charging, 100f, 8f, 105f, 105f, regen = true, tailMin = 70f, estimated = true))
        assertNull(estimateChargeMinutes(charging, 100f, 8f, 0f, 0f, false, 70f, estimated = true))
    }

    @Test fun theStageLineReadsFinishingUnderAMinute() {
        assertEquals("finishing", chargeEtaText(ETA_FINISHING))
        assertEquals("finishing", chargeEtaText(0.9f))
        assertEquals("~1m to full", chargeEtaText(1f))
        assertEquals("~2h 14m to full", chargeEtaText(134f))
    }

    @Test fun anEstimatedPackOnTheTaperIsMinutesFromDone() {
        // 13.97 V under 3 A is the charger's taper: 1 Ah / 2 A would read 32 min.
        val m = estimateChargeMinutes(charging, soc = 99f, currentA = 2f, fullChargeAh = 105f,
            remainingAh = 104f, regen = false, tailMin = 70f, estimated = true, voltageV = 13.97f)!!
        assertEquals(5f, m, 0f)
        // The same current at a bulk voltage is a small charger, not a taper.
        val slow = estimateChargeMinutes(charging, soc = 99f, currentA = 2f, fullChargeAh = 105f,
            remainingAh = 104f, regen = false, tailMin = 70f, estimated = true, voltageV = 13.5f)!!
        assertEquals(32.5f, slow, 0.1f)
    }

    // Base 2012, prod, 2026-12-05: the estimate was 8-10 Ah low at the end of the charge, so as the
    // charger's current fell the figure climbed to 148 and 199 min with 3 min left. Under charge
    // the pack voltage passes 13.70 V only at the very end: over 34 taper-ended charges (16 of
    // each 2012 pack since 2026-09, base 2016's one) the charge ended 9.1-17.3 min later.
    @Test fun anEstimatedPackPastTheVoltageKneeIsWithinEighteenMinutes() {
        // 2012-B 12:30:00Z: 10.27 Ah / 3.134 A read 199 min, 3 min before the end.
        val b = estimateChargeMinutes(charging, soc = 90f, currentA = 3.134f, fullChargeAh = 105f,
            remainingAh = 94.73f, regen = false, tailMin = 70f, estimated = true, voltageV = 13.953f)!!
        assertEquals(18f, b, 0f)
        // 2012-A 12:28:00Z: 8.21 Ah / 5.098 A read 99 min, 5 min before the end.
        val a = estimateChargeMinutes(charging, soc = 92f, currentA = 5.098f, fullChargeAh = 105f,
            remainingAh = 96.79f, regen = false, tailMin = 70f, estimated = true, voltageV = 14.134f)!!
        assertEquals(18f, a, 0f)
        // 2012-B 12:24:00Z, still at the bulk current: 13.747 V, 87 min shown, 9 min before the end.
        val bulk = estimateChargeMinutes(charging, soc = 90f, currentA = 7.694f, fullChargeAh = 105f,
            remainingAh = 94.17f, regen = false, tailMin = 70f, estimated = true, voltageV = 13.747f)!!
        assertEquals(18f, bulk, 0f)
    }

    @Test fun belowTheVoltageKneeTheAhDecide() {
        // 2012-B 12:20:00Z: 13.659 V. 11.34 Ah / 7.694 A = 88.4 min + 2.5.
        val m = estimateChargeMinutes(charging, soc = 89f, currentA = 7.694f, fullChargeAh = 105f,
            remainingAh = 93.66f, regen = false, tailMin = 70f, estimated = true, voltageV = 13.659f)!!
        assertEquals(90.9f, m, 0.1f)
    }

    @Test fun pastTheVoltageKneeAShorterFigureStands() {
        // 0.8 Ah / 8 A = 6 min + 2.5: the knee is a ceiling, never a floor.
        val m = estimateChargeMinutes(charging, soc = 99f, currentA = 8f, fullChargeAh = 105f,
            remainingAh = 104.2f, regen = false, tailMin = 70f, estimated = true, voltageV = 13.75f)!!
        assertEquals(8.5f, m, 0.1f)
    }

    @Test fun anEstimatedPackWithNoCurrentHasNoEta() {
        assertNull(estimateChargeMinutes(charging, 80f, 0f, 105f, 84f, false, 70f, estimated = true))
        assertNull(estimateChargeMinutes(charging, 80f, 8f, 105f, 84f, regen = true, tailMin = 70f, estimated = true))
    }

    @Test fun formatsHoursAndMinutes() {
        assertEquals("2h 14m", formatEtaMinutes(134f))
        assertEquals("45m", formatEtaMinutes(45f))
        assertEquals("0m", formatEtaMinutes(-3f))
    }
}
