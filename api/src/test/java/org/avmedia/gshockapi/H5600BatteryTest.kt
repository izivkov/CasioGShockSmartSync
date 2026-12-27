package org.avmedia.gshockapi

import org.avmedia.gshockapi.io.WatchCondition
import org.avmedia.gshockapi.io.WatchConditionIOFunctional
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The H5600 family reports its battery in 0x28 byte 1 as 1 (CHG) to 7 (HIGH). The main screen's battery card is shown by
 * hasBatteryLevel and filled from getBatteryLevel: both must give the value of the HA battery sensor ((raw - 1) * 100 / 6).
 */
class H5600BatteryTest {
    private fun percent(name: String, answer: String): Int {
        val info = WatchInfo.infoFor(name)
        return WatchConditionIOFunctional.decode(answer, info.batteryLevelLowerLimit, info.batteryLevelUpperLimit).getOrThrow().batteryLevel
    }

    @Test fun theH5600FamilyHasABatteryLevel() {
        assertTrue(WatchInfo.infoFor("CASIO GBX-H5600").hasBatteryLevel)
        assertTrue(WatchInfo.infoFor("CASIO DW-H5600").hasBatteryLevel)
    }

    @Test fun theBatteryStepBecomesTheHaPercent() {
        assertEquals(listOf(0, 17, 33, 50, 67, 83, 100), (1..7).map { percent("CASIO GBX-H5600", "28 %02X 15".format(it)) })
        assertEquals((0..6).toList(), (1..7).map { WatchCondition.h5600BatteryStep(it) })
    }

    @Test fun aLevelTheScaleDoesNotHaveIsNone() {
        for (raw in listOf(null, 0, 8, 0xFF)) assertNull(WatchCondition.h5600BatteryStep(raw))
    }

    @Test fun theWholeFamilyAndTheDriverFileHaveTheSameScale() {
        for (m in listOf("DW-H5600", "GBX-H5600", "GM-H5600", "DW-GH5600"))
            assertEquals(m, 1 to 7, WatchInfo.infoFor("CASIO $m").let { it.batteryLevelLowerLimit to it.batteryLevelUpperLimit })
        val battery = com.google.gson.JsonParser.parseString(java.io.File("src/main/resources/org/avmedia/gshockapi/driver/h5600.json").readText())
            .asJsonObject["facts"].asJsonObject["battery"].asJsonObject
        assertEquals(1 to 7, battery["min"].asInt to battery["max"].asInt)
    }

    @Test fun otherWatchesKeepTheirScale() {
        assertEquals(50, percent("CASIO GW-B5600", "28 0E 15"))
        assertEquals(100, percent("CASIO GW-B5600", "28 13 15"))
    }

    @Test fun theBz5000UsesItsOwnRange() {
        assertEquals(100, percent("CASIO GMW-BZ5000", "28 18 15"))
        assertEquals(92, percent("CASIO GMW-BZ5000", "28 17 15"))
        assertEquals(0, percent("CASIO GMW-BZ5000", "28 0C 15"))
    }
}
