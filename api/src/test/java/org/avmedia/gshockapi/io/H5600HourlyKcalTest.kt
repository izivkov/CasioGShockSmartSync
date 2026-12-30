package org.avmedia.gshockapi.io

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** Hourly kcal from the 5-minute energy slots (kcal x 128): the fractions are carried, so the hours add up to the total. */
class H5600HourlyKcalTest {
    @Test
    fun fractionsAreCarriedAcrossHours() {
        // Twelve slots of 0.75 kcal (96) in each of two hours: 9 kcal each, 18 in all.
        val raw = arrayOf<Long?>(12L * 96, 12L * 96, null)
        assertArrayEquals(arrayOf<Int?>(9, 9, null), H5600HealthDecoder.kcalOfHours(raw))
    }

    @Test
    fun theHoursAddUpToTheTotalRoundedOnce() {
        // 1.4 kcal per hour for ten hours (179.2 each as slot sums): cutting each hour would give 10, the total is 14.
        val raw = Array<Long?>(10) { 179L }
        val hours = H5600HealthDecoder.kcalOfHours(raw)
        assertEquals((10 * 179 + 64) / 128, hours.sumOf { it ?: 0 })
    }

    @Test
    fun anHourWithoutSlotsStaysNull() {
        assertArrayEquals(arrayOf<Int?>(null, 1, null), H5600HealthDecoder.kcalOfHours(arrayOf(null, 128L, null)))
    }
}
