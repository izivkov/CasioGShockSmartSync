package org.avmedia.gshockapi.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The monthly running distance goal of 0x43 (frame bytes 6 to 8, tenths of a kilometre): the step goal stays. */
class MonthlyRunGoalTest {
    private fun frame(vararg bytes: Int) = ByteArray(bytes.size) { bytes[it].toByte() }

    // 8000 steps, no running goal.
    private val goals = frame(0x43, 0x40, 0x1F, 0x00, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)

    @Test
    fun fiftyKilometresIsF401() {
        assertEquals(0, StepGoalCodec.monthlyRunDistance(goals))
        val out = StepGoalCodec.withMonthlyRunDistance(goals, 500)!!
        assertEquals(listOf(0xF4, 0x01, 0x00), (6..8).map { out[it].toInt() and 0xFF })
        for (i in goals.indices) if (i !in 6..8) assertEquals("byte $i", goals[i], out[i])
        assertEquals(500, StepGoalCodec.monthlyRunDistance(out))
        assertEquals(8000, StepGoalCodec.parse(out))
    }

    @Test
    fun outOfRangeOrShortIsRefused() {
        assertNull(StepGoalCodec.withMonthlyRunDistance(goals, -1))
        assertNull(StepGoalCodec.withMonthlyRunDistance(goals, StepGoalCodec.MAX_RUN_DISTANCE + 1))
        assertNull(StepGoalCodec.withMonthlyRunDistance(frame(0x43, 0x40, 0x1F, 0x00), 500))
    }
}
