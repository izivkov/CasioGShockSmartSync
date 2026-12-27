package org.avmedia.gshockapi.driver

import org.avmedia.gshockapi.WatchInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The ECB names of the model table in ecb.json, each checked against today's code with its own model info
 * ([StandardGolden]): with the do not disturb bit (the old settings code has it only for a user defined find button)
 * and without power saving, battery level, temperature and reminders.
 */
class EcbDriverTest : StandardGolden(NAMES, "ecb", Drivers.ECB_FILE) {
    companion object {
        val NAMES = listOf(
            // ECB-2000, ECB-2200, ECB-2300 and ECB-S10 are GENERIC in the model table (upstream 8b51aa5): no file of their own.
            "ECB-10", "ECB-20", "ECB-30", "ECB-30D", "ECB-40", "ECB-500", "ECB-800", "ECB-S100",
        ).map { "CASIO $it" }
    }

    @Test fun theFindButtonBranchIsInTheFileAndAlwaysConnectedStaysOnTheTable() {
        for (name in NAMES) {
            val i = WatchInfo.infoFor(name)
            assertTrue(name, i.findButtonUserDefined && i.alwaysConnected && !i.hasPowerSavingMode)
            assertTrue(name, Keys.DO_NOT_DISTURB.id in Drivers.capabilities(name))
            assertFalse(name, Keys.POWER_SAVING.id in Drivers.capabilities(name))
            // keeps_connection is about holding a long connection (the H5600 family), not the table's alwaysConnected.
            assertFalse(name, Drivers.files.fileFor(name)!!.keepsConnection)
        }
        // ECB-900 and ECB-950 are GST in the model table and stay in standard.json.
        for (name in listOf("CASIO ECB-900", "CASIO ECB-950")) assertTrue(name, Drivers.driverFor(name)?.id == "standard")
    }
}
