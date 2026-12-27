package org.avmedia.gshockapi.driver

import org.avmedia.gshockapi.WatchInfo
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * ABL-100WE, F-B100W and BSA-B100 in abl.json, each checked against today's code with its own model info
 * ([StandardGolden]): the step counter, and no auto light, date order, weekday language, world cities, home time,
 * battery, temperature or reminders. The exercise profile stays on today's code (no key).
 */
class AblDriverTest : StandardGolden(NAMES, "abl", Drivers.ABL_FILE) {
    companion object {
        val NAMES = listOf("ABL-100", "ABL-100WE", "F-B100W", "BSA-B100").map { "CASIO $it" }
    }

    @Test fun theExerciseProfileIsTheTablesAndStaysOnTheCode() {
        assertEquals(listOf(true, true, true, false), NAMES.map { WatchInfo.infoFor(it).hasExerciseProfile })
        for (name in NAMES) assertEquals(name, true, Keys.STEPS_TODAY.id in Drivers.capabilities(name))
    }
}
