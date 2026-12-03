package org.avmedia.gshockapi.driver

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.avmedia.gshockapi.WatchInfo
import org.avmedia.gshockapi.io.SettingWriteResult
import org.avmedia.gshockapi.link.LinkState
import org.avmedia.gshockapi.protocols.MipProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The other protocol families as drivers: each takes the exact model names of the table whose protocol it speaks, its
 * capabilities are the table's answers, and every key is today's call on the link (refused without it, nothing sent).
 */
class ProtocolDriversTest {
    private class NoLink(override val name: String) : WatchConnection {
        override val state: StateFlow<LinkState> = MutableStateFlow(LinkState.READY)
        var asked = 0
        override suspend fun readFrame(code: Int): ByteArray? = null.also { asked++ }
        override suspend fun modify(
            code: Int, touched: Set<Int>, expectedBack: (ByteArray, ByteArray) -> ByteArray, matches: (ByteArray, ByteArray) -> Boolean, change: (ByteArray) -> ByteArray?,
        ): SettingWriteResult = SettingWriteResult.Failed("no").also { asked++ }
    }

    private val names = listOf(
        "CASIO GW-B5600", "CASIO GMW-B5000", "CASIO MRG-B5000", "CASIO GA-B2100", "CASIO GSR-H1000", "CASIO ECB-30", "CASIO ABL-100WE",
        "CASIO GW-BX5600", "CASIO MTG-B1000", "CASIO MTG-B3000", "CASIO MTG-B3100", "CASIO OCW-S400", "CASIO OCW-S7000",
        "CASIO GBX-H5600", "CASIO DW-H5600", "CASIO GBD-H2000", "CASIO GMW-BZ5000", "CASIO GW-B5600#",
    )

    /** The GMW-B5000 family has its data file and code driver ([GmwDriver]), the other GW, GCW_B5000 and DW_B5600 names too; the GMW-BZ5000 through its model file. */
    private val GMW = GmwMoreModelsDriverTest.NAMES.toSet() + "CASIO GMW-BZ5000"

    /** The AnalogueProtocol models have their data file and code driver ([MtgDriver]): no ProtocolDriver for them any more. */
    private val MTG = setOf("CASIO MTG-B1000", "CASIO MTG-B3000", "CASIO MTG-B3100")

    /** The OceanusProtocol models have their data file and code driver ([OcwDriver]): no ProtocolDriver for them any more. */
    private val OCW = setOf("CASIO OCW-S400", "CASIO OCW-S7000")

    @Test fun eachKnownModelGoesToTheDriverOfItsProtocol() {
        for (name in names) {
            val protocol = WatchInfo.resolvedFor(name).second
            val expected = if (name in GMW) "gmw" else if (name in MTG) "mtg" else if (name in OCW) "ocw"
                else if (name in EcbDriverTest.NAMES) "ecb" else if (name in AblDriverTest.NAMES) "abl" else when (protocol) {
                MipProtocol -> "mip" // mip.json through GmwDriver, no longer a protocol driver
                org.avmedia.gshockapi.protocols.H5600Protocol -> "h5600"
                else -> "standard"
            }
            assertEquals(name, expected, Drivers.driverFor(name)?.id)
        }
        // Only StandardProtocol's GENERIC names have no data file yet; MIP, AnalogueProtocol and OceanusProtocol have theirs.
        assertEquals(listOf("standard"), ProtocolDriver.BUILT_IN.map { it.id })
        // At least one model of each family is in the list.
        assertEquals(setOf("ocw", "mip", "mtg", "standard", "h5600", "gmw", "ecb", "abl"), names.mapNotNull { Drivers.driverFor(it)?.id }.toSet())
        // MipProtocol's models have their data file: no protocol driver serves them.
        assertTrue(Drivers.driverFor("CASIO GW-BX5600") is GmwDriver)
        assertTrue(ProtocolDriver.BUILT_IN.none { it.matches("CASIO GW-BX5600") || it.id == "mip" })
        // Only exact names of the table: an unknown or partial name has no driver.
        for (name in listOf("CASIO GW-B5600X", "GW-B56", "CASIO ", "", "Pixel Watch")) assertNull(name, Drivers.driverFor(name))
        // A protocol driver is no data file: no frame settings, nothing for the data-file questions.
        assertTrue(Drivers.driverFor("CASIO GSR-H1000") !is DataDriver)
        assertEquals(emptySet<String>(), Drivers.capabilities("CASIO GSR-H1000"))
        assertNull(Drivers.alarmCount("CASIO GSR-H1000"))
    }

    @Test fun theCapabilitiesAreTheModelTablesAnswers() {
        for (name in names.filter { Drivers.driverFor(it) is ProtocolDriver }) {
            val info = WatchInfo.infoFor(name)
            val bound = Drivers.bind(NoLink(name))
            assertEquals(name, info.alarmCount > 0, bound.has(Keys.ALARMS))
            assertEquals(name, info.hasHomeTime, bound.has(Keys.HOME_TIME) && bound.has(Keys.dstWatchState(0)))
            assertEquals(name, info.worldCities, bound.has(Keys.worldCity(1)))
            assertEquals(name, info.hasBatteryLevel, bound.has(Keys.BATTERY))
            assertEquals(name, info.hasStepCounter, bound.has(Keys.STEPS_TODAY))
            assertEquals(name, info.hasAppNotifications, bound.has(Keys.NOTIFICATION))
            assertTrue(name, bound.has(Keys.TIME) && bound.has(Keys.BUTTON))
            assertTrue(name, !bound.has(Keys.AUTO_LIGHT) && !bound.has(Keys.LIFELOG) && !bound.has(Keys.CONDITION))
        }
    }

    @Test fun everyKeyIsRefusedWithoutTheLinkAndNothingIsSent() = runTest {
        val watch = NoLink("CASIO GSR-H1000")
        val bound = Drivers.bind(watch)
        for (r in listOf(bound.get(Keys.ALARMS), bound.set(Keys.ALARMS, listOf(AlarmSlot(7, 0, true))), bound.set(Keys.TIME, TimeSync("Europe/Brussels")),
            bound.get(Keys.BATTERY), bound.get(Keys.HOME_TIME), bound.get(Keys.worldCity(1)), bound.get(Keys.BUTTON))) {
            assertTrue(r.toString(), r is DriverResult.Unsupported && r.reason.contains("link engine"))
        }
        assertTrue(bound.get(Keys.AUTO_LIGHT) is DriverResult.Unsupported)
        assertTrue(bound.set(Keys.BUTTON, "LOWER_RIGHT") is DriverResult.Unsupported)
        assertTrue(bound.get(Keys.TIME) is DriverResult.Unsupported)
        assertEquals(0, watch.asked)
    }

    /**
     * Every model of the table on StandardProtocol has its data file (gmw with the GMW-BZ5000's model file, standard,
     * ecb or abl) and its listed names are exactly those; the Standard protocol driver serves only GENERIC names; the
     * other protocols have their own data file (mip, mtg, ocw, h5600), never the Standard protocol driver.
     */
    @Test fun everyStandardModelHasItsFileAndTheStandardProtocolDriverServesOnlyGeneric() {
        val files = mapOf(
            "gmw" to GmwMoreModelsDriverTest.NAMES + "CASIO GMW-BZ5000", "standard" to StandardDriverTest.NAMES,
            "ecb" to EcbDriverTest.NAMES, "abl" to AblDriverTest.NAMES,
        )
        val outOfScope = setOf(WatchInfo.WatchModel.GENERIC)
        val listed = files.values.flatten()
        assertEquals("a name in two files", listed.size, listed.toSet().size)
        val standardModels = StandardGolden.tableNames.map { "CASIO $it" }.filter {
            WatchInfo.resolvedFor(it).second === org.avmedia.gshockapi.protocols.StandardProtocol && WatchInfo.resolvedFor(it).first !in outOfScope
        }
        assertEquals(standardModels.toSet(), listed.toSet())
        val standardProtocol = ProtocolDriver.BUILT_IN.single { it.id == "standard" }
        var generic = 0
        for (name in StandardGolden.tableNames.map { "CASIO $it" }) {
            val (model, protocol) = WatchInfo.resolvedFor(name)
            val d = Drivers.driverFor(name)
            when {
                protocol !== org.avmedia.gshockapi.protocols.StandardProtocol -> assertTrue(name, d is DataDriver && d.id in setOf("mip", "mtg", "ocw", "h5600"))
                model == WatchInfo.WatchModel.GENERIC -> assertTrue(name, d === standardProtocol).also { generic++ }
                else -> {
                    assertTrue(name, d is GmwDriver)
                    assertTrue(name, name in files.getValue(d!!.id))
                }
            }
            if (d === standardProtocol) assertTrue(name, model in outOfScope)
        }
        assertTrue(generic > 0)
    }
}
