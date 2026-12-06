package dev.joely.bmsmon

import dev.joely.bmsmon.model.DRIVER_MIN_ACTIVE_MIN
import dev.joely.bmsmon.model.DRIVER_WINDOW_MS
import dev.joely.bmsmon.model.DriverWatch
import dev.joely.bmsmon.model.dailyDriverFrom
import dev.joely.bmsmon.model.observeDischarge
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Which base is the daily driver, from which base is being driven. Basis (prod, 160 days to
 * 2026-12-05): the daily driver discharged in 172-306 separate minutes a day (16 in a median hour
 * of use, 5 in a slow one); a spare that was only moved discharged in 1 or 2 minutes, 13 times.
 */
class DailyDriverTest {
    private val min = 60_000L
    private val t0 = 1_800_000_000_000L

    private fun driven(w: DriverWatch, base: String, minutes: Iterable<Int>): DriverWatch =
        minutes.fold(w) { acc, m -> observeDischarge(acc, base, t0 + m * min) }

    @Test fun theBaseYouDriveBecomesTheDailyDriver() {
        val w = driven(DriverWatch(), "2016", 0 until DRIVER_MIN_ACTIVE_MIN)
        assertEquals("2016", dailyDriverFrom(w, "2012", t0 + DRIVER_MIN_ACTIVE_MIN * min))
    }

    @Test fun oneMinuteShortIsNotEnough() {
        val w = driven(DriverWatch(), "2016", 0 until DRIVER_MIN_ACTIVE_MIN - 1)
        assertEquals("2012", dailyDriverFrom(w, "2012", t0 + DRIVER_MIN_ACTIVE_MIN * min))
    }

    @Test fun movingASpareForTwoMinutesChangesNothing() {
        val w = driven(DriverWatch(), "2016", listOf(0, 1))
        assertEquals("2012", dailyDriverFrom(w, "2012", t0 + 2 * min))
    }

    @Test fun manyFramesInOneMinuteCountOnce() {
        var w = DriverWatch()
        repeat(40) { w = observeDischarge(w, "2016", t0 + it * 1_500L) }
        assertEquals("2012", dailyDriverFrom(w, "2012", t0 + min))
    }

    @Test fun drivingSpreadOverMoreThanTheWindowDoesNotAddUp() {
        // One minute of driving every 10 minutes: never 8 inside any one hour.
        val w = driven(DriverWatch(), "2016", (0 until 20).map { it * 10 })
        assertEquals("2012", dailyDriverFrom(w, "2012", t0 + 190 * min))
    }

    @Test fun slowUseStillSwitchesWithinTheHour() {
        // Eight minutes of driving spread over 50.
        val w = driven(DriverWatch(), "2016", (0 until 8).map { it * 7 })
        assertEquals("2016", dailyDriverFrom(w, "2012", t0 + 50 * min))
    }

    @Test fun oldMinutesExpire() {
        val w = driven(DriverWatch(), "2016", 0 until 10)
        assertEquals("2016", dailyDriverFrom(w, "2012", t0 + 10 * min))
        assertEquals("2012", dailyDriverFrom(w, "2012", t0 + 10 * min + DRIVER_WINDOW_MS))
    }

    @Test fun theCurrentDailyDriverKeepsItsPlaceWhileItIsDrivenMore() {
        var w = driven(DriverWatch(), "2012", 0 until 30)
        w = driven(w, "2016", 30 until 40)
        assertEquals("2012", dailyDriverFrom(w, "2012", t0 + 40 * min))
        // Once the other base has been driven more within the hour, it takes over.
        w = driven(w, "2016", 40 until 75)
        assertEquals("2016", dailyDriverFrom(w, "2012", t0 + 75 * min))
    }

    @Test fun drivingTheDailyDriverChangesNothing() {
        val w = driven(DriverWatch(), "2012", 0 until 30)
        assertEquals("2012", dailyDriverFrom(w, "2012", t0 + 30 * min))
    }

    @Test fun ofTwoCandidatesTheOneDrivenMoreWins() {
        var w = driven(DriverWatch(), "2016", 0 until 9)
        w = driven(w, "2023", 9 until 25)
        assertEquals("2023", dailyDriverFrom(w, "2012", t0 + 25 * min))
    }

    @Test fun theWatchForgetsWhatFellOutOfTheWindow() {
        var w = driven(DriverWatch(), "2016", 0 until 5)
        w = observeDischarge(w, "2012", t0 + 5 * min + DRIVER_WINDOW_MS)
        assertEquals(setOf("2012"), w.activeMinutes.keys)
    }

    @Test fun aClockSetBackDoesNotBreakTheWatch() {
        var w = driven(DriverWatch(), "2016", 0 until 8)
        w = observeDischarge(w, "2016", t0 - 5_000L)
        assertEquals("2016", dailyDriverFrom(w, "2012", t0 + 8 * min))
    }
}
