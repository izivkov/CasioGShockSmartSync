package org.avmedia.gshockapi.driver

import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.avmedia.gshockapi.io.SettingWriteResult
import org.avmedia.gshockapi.link.LinkState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The world city write of the StandardProtocol families: the frames byte for byte, the order, the read-back, the families. */
class WorldCityWriteTest {
    private val winter = Instant.parse("2026-01-15T12:00:00Z")
    private val summer = Instant.parse("2026-07-15T12:00:00Z")

    private fun hex(b: ByteArray?) = b?.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
    private fun bytes(h: String) = h.split(" ").filter { it.isNotBlank() }.map { it.toInt(16).toByte() }.toByteArray()
    private fun placed(zone: String, name: String, at: Instant = winter) = WorldCityFrames.place(WorldCity(1, name, zone), at)!!

    @Test fun aTableCityGoesWithItsNumberOffsetDifferenceAndRule() {
        val tokyo = placed("Asia/Tokyo", "Tokyo")
        assertEquals("1E 02 19 01 24 04 00", hex(WorldCityFrames.dstSetting(2, tokyo)))
        assertEquals("1F 02 54 4F 4B 59 4F 00 00 00 00 00 00 00 00 00 00 00 00 00", hex(WorldCityFrames.cityName(2, tokyo)))
        assertEquals(0, tokyo.flags)
        val la = placed("America/Los_Angeles", "Los Angeles")
        assertEquals("1E 01 A1 00 E0 04 01", hex(WorldCityFrames.dstSetting(1, la)))
        assertEquals("1E 05 37 01 2A 02 12", hex(WorldCityFrames.dstSetting(5, placed("Australia/Lord_Howe", "Lord Howe Island"))))
        assertEquals("1E 01 39 01 D0 04 00", hex(WorldCityFrames.dstSetting(1, placed("Etc/GMT+12", "Baker Island"))))
    }

    @Test fun aCityWithARuleIsAutomaticAndOnInItsSummer() {
        assertEquals(WorldCityFrames.DST_AUTO, placed("Europe/London", "London", winter).flags)
        assertEquals(WorldCityFrames.DST_AUTO or WorldCityFrames.DST_ON, placed("Europe/London", "London", summer).flags)
        assertEquals(WorldCityFrames.DST_AUTO or WorldCityFrames.DST_ON, placed("Australia/Sydney", "Sydney", winter).flags)
    }

    @Test fun aZoneWithTheRulesOfATableCityTakesItsNumberAndKeepsItsOwnName() {
        val amsterdam = placed("Europe/Amsterdam", "Amsterdam")
        assertEquals("1E 03 DC 00 04 04 02", hex(WorldCityFrames.dstSetting(3, amsterdam)))
        assertEquals("AMSTERDAM", amsterdam.name)
        assertEquals("PARIS", amsterdam.table?.name)
    }

    @Test fun anotherZoneIsACustomCityWithItsOffsetAndItsDstAsItIsNow() {
        val mexico = placed("America/Mexico_City", "Ciudad de México")
        assertEquals("1E 01 FD FF E8 04 00", hex(WorldCityFrames.dstSetting(1, mexico)))
        assertEquals("CIUDAD DE MEXICO", mexico.name)
        assertEquals(0, mexico.flags)
        assertNull(mexico.table)
        // A zone with DST that the watch's table does not have: rule 0, its own difference, on in its summer.
        val troll = placed("Antarctica/Troll", "Troll", summer)
        assertEquals("1E 01 FD FF 00 08 00", hex(WorldCityFrames.dstSetting(1, troll)))
        assertEquals(WorldCityFrames.DST_ON, troll.flags)
        assertEquals(0, placed("Antarctica/Troll", "Troll", winter).flags)
    }

    @Test fun theNameIsAsciiUpperCaseAtMost18() {
        assertEquals("SAO PAULO", WorldCityFrames.watchName("São Paulo"))
        assertEquals("FERNANDO DE NORONH", WorldCityFrames.watchName("Fernando de Noronha"))
        assertEquals("", WorldCityFrames.watchName("東京"))
        assertNull(WorldCityFrames.place(WorldCity(1, "東京", "Asia/Tokyo"), winter))
        assertNull(WorldCityFrames.place(WorldCity(1, "Nowhere", "Mars/Olympus"), winter))
    }

    @Test fun theDstStateChangesOnlyItsClocksBytes() {
        val read = bytes("1D 02 03 04 03 34 12 00 00 FF FF FF FF FF 00")
        val tokyo = placed("Asia/Tokyo", "Tokyo")
        // Clock 3 is the second of the pair: its flags (bit 2 kept, bits 0 and 1 cleared) and number; the tail is FF.
        assertEquals("1D 02 03 04 00 34 12 19 01 FF FF FF FF FF FF", hex(WorldCityFrames.dstState(read, 3, tokyo)))
        assertEquals("1D 02 03 06 03 A0 00 00 00 FF FF FF FF FF FF", hex(WorldCityFrames.dstState(read, 2, placed("Europe/London", "London"))))
        assertNull("another pair's frame", WorldCityFrames.dstState(read, 1, tokyo))
        assertNull("too short", WorldCityFrames.dstState(bytes("1D 02 03"), 3, tokyo))
        assertEquals("1D 02", hex(WorldCityFrames.dstRequest(3)))
    }

    @Test fun theNameOfAnAnswer() {
        assertEquals("TOKYO", WorldCityFrames.nameOf(bytes("1F 01 54 4F 4B 59 4F 00 00"), 1))
        assertEquals("", WorldCityFrames.nameOf(bytes("1F 02 00 00 00"), 2))
        assertNull(WorldCityFrames.nameOf(bytes("1F 02 00 00 00"), 1))
    }

    @Test fun theFamiliesAndTheirSlots() {
        assertEquals(5, WorldCityWrite.slots("CASIO GW-B5600"))
        assertEquals(5, WorldCityWrite.slots("CASIO GMW-B5000"))
        assertEquals(1, WorldCityWrite.slots("CASIO GA-B2100"))
        assertEquals("a single world clock, whatever the model table says", 1, WorldCityWrite.slots("CASIO DW-B5600"))
        assertEquals(1, WorldCityWrite.slots("CASIO GBX-H5600"))
        assertEquals(1, WorldCityWrite.slots("CASIO DW-H5600"))
        for (name in listOf("CASIO GMW-BZ5000", "CASIO GW-BX5600", "CASIO MTG-B1000", "CASIO OCW-S400", "CASIO GBD-200", "CASIO GBD-H2000", "CASIO DW-GH5600")) {
            assertEquals(name, 0, WorldCityWrite.slots(name))
        }
        assertTrue(WorldCityWrite.checked("CASIO GW-B5600"))
        assertTrue("not checked on a watch yet", !WorldCityWrite.checked("CASIO GBX-H5600"))
    }

    @Test fun theH5600WritesItsOneWorldCityThroughItsDriver() = runTest {
        // A GBX-H5600's 1D 00 answer: home and world clock automatic, the home city
        // the phone's (76D6), the world city UTC (0000). Its 1E and 1F answers here: as UTC.
        val gbx = gbxH5600()
        val bound = BoundWatch(gbx, Drivers.driverFor(gbx.name))
        assertTrue(bound.has(Keys.WORLD_CITY_SET))
        val r = bound.set(Keys.WORLD_CITY_SET, listOf(WorldCity(1, "New York", "America/New_York")))
        assertTrue(r.toString(), r is DriverResult.Ok)
        assertEquals(1, gbx.locked)
        assertEquals(listOf(
            // The DST transaction around the writes, as the watch expects.
            "21 00 01",
            // Only the world clock's flags and number change; the home clock's stay as the watch has them.
            "1D 00 01 02 02 D6 76 CA 00 FF FF FF FF FF FF",
            // The home clock's 1E back as read, before the world clock's.
            "1E 00 D6 76 04 04 02",
            "1E 01 CA 00 EC 04 01",
            "1F 01 4E 45 57 20 59 4F 52 4B 00 00 00 00 00 00 00 00 00 00",
            "21 01 01",
        ), gbx.writes)
        assertTrue(bound.set(Keys.WORLD_CITY_SET, listOf(WorldCity(2, "Tokyo", "Asia/Tokyo"))) is DriverResult.Unsupported)
    }

    @Test fun theH5600PlacesWithTheCasioAppsCities() = runTest {
        val gbx = gbxH5600()
        val r = BoundWatch(gbx, Drivers.driverFor(gbx.name)).set(Keys.WORLD_CITY_SET, listOf(WorldCity(1, "Osaka", "Asia/Tokyo", 211)))
        assertTrue(r.toString(), r is DriverResult.Ok)
        // Osaka (211, D3 00): not one of the 51 cities, the watch is given its own number and no DST flags.
        assertEquals(listOf("1D 00 01 02 00 D6 76 D3 00 FF FF FF FF FF FF", "1E 00 D6 76 04 04 02", "1E 01 D3 00 24 04 00"), gbx.writes.subList(1, 4))
    }

    @Test fun theH5600sOneEReadsComeInTurnWhicheverClockIsAsked() = runTest {
        // As the GBX-H5600 answered on 0.1.402: "1E 01" asked three times gave 1E 01, FF 81 1E, 1E 00. The write
        // started at the end of a round (the refusal) and failed with "no answer to 1E 01".
        for (phase in 0..2) {
            val gbx = gbxH5600(turnPhase = phase)
            val log = mutableListOf<String>()
            val r = WorldCityWrite.write(gbx, driverOf(gbx.name).file, listOf(WorldCity(1, "Osaka", "Asia/Tokyo", 211)), winter) { log += it }
            assertTrue("phase $phase: $r ${log.joinToString("\n")}", r is DriverResult.Ok)
            assertEquals("phase $phase", "1E 00 D6 76 04 04 02", gbx.writes[2])
            assertEquals("phase $phase", "1E 01 D3 00 24 04 00", gbx.writes[3])
            assertEquals("phase $phase", "21 01 01", gbx.writes.last())
        }
    }

    @Test fun aRoundWithoutTheAskedClockFailsAndStillEndsTheTransaction() = runTest {
        val gbx = gbxH5600(turnPhase = 0)
        gbx.frames.remove("1E 01")
        val r = WorldCityWrite.write(gbx, driverOf(gbx.name).file, listOf(WorldCity(1, "Osaka", "Asia/Tokyo", 211)), winter) {}
        assertTrue(r.toString(), r is DriverResult.Failed)
        assertEquals("21 01 01", gbx.writes.last())
    }

    /**
     * A GBX-H5600: its 1D 00 answer (home and world clock automatic, the home city 76D6, the world city 0000), the
     * home clock's 1E, the world clock as UTC. Its 1E reads come in turn: clock 0, clock 1, a refusal, from [turnPhase].
     */
    private fun gbxH5600(turnPhase: Int = 0) = TimeWatch("CASIO GBX-H5600", mutableMapOf(
        "1D 00" to bytes("1D 00 01 02 02 D6 76 00 00 FF FF FF FF FF FF"),
        "1E 00" to bytes("1E 00 D6 76 04 04 02"),
        "1E 01" to bytes("1E 01 00 00 00 00 00"),
        "1F 01" to bytes("1F 01 55 54 43 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00"),
    ), turn = listOf("1E 00", "1E 01", null), turnPhase = turnPhase)

    /** A watch in memory: its time registers by request (`1F 02`), the writes in order. */
    private class TimeWatch(
        override val name: String, val frames: MutableMap<String, ByteArray>, val keeps: Boolean = true,
        /** The 1E answers in turn (null: a refusal), whichever clock is asked; empty: answered by request. */
        val turn: List<String?> = emptyList(), turnPhase: Int = 0,
    ) : WatchConnection {
        private var next = turnPhase
        override suspend fun readFrameInTurn(request: ByteArray): ByteArray? {
            if (turn.isEmpty()) return readFrame(request)
            val k = turn[next++ % turn.size]
            reads += key(request)
            return k?.let { frames[it]?.copyOf() }
        }
        override val state: StateFlow<LinkState> = MutableStateFlow(LinkState.READY)
        val writes = mutableListOf<String>()
        val reads = mutableListOf<String>()
        var locked = 0
        override suspend fun readFrame(code: Int): ByteArray? = null
        override suspend fun modify(
            code: Int, touched: Set<Int>, expectedBack: (ByteArray, ByteArray) -> ByteArray, matches: (ByteArray, ByteArray) -> Boolean, change: (ByteArray) -> ByteArray?,
        ): SettingWriteResult = SettingWriteResult.Failed("no")

        private fun key(b: ByteArray) = "%02X %02X".format(b[0].toInt() and 0xFF, b[1].toInt() and 0xFF)
        override suspend fun readFrame(request: ByteArray): ByteArray? = frames[key(request)]?.copyOf().also { reads += key(request) }
        override suspend fun writeFrame(frame: ByteArray): Boolean {
            writes += frame.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
            if (keeps) frames[key(frame)] = frame.copyOf()
            return true
        }
        override suspend fun <T> withTimeFrames(block: suspend () -> T): T { locked++; return block() }
    }

    private fun gw5600(keeps: Boolean = true) = TimeWatch("CASIO GW-B5600", mutableMapOf(
        "1D 00" to bytes("1D 00 01 02 00 A0 00 00 00 FF FF FF FF FF FF"),
        "1D 02" to bytes("1D 02 03 00 00 00 00 00 00 FF FF FF FF FF FF"),
        "1D 04" to bytes("1D 04 05 00 00 00 00 00 00 FF FF FF FF FF FF"),
        "1E 01" to bytes("1E 01 00 00 00 00 00"),
        "1E 02" to bytes("1E 02 00 00 00 00 00"),
        "1E 03" to bytes("1E 03 19 01 24 04 00"),
        "1F 01" to bytes("1F 01 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00"),
        "1F 02" to bytes("1F 02 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00"),
        "1F 03" to bytes("1F 03 54 4F 4B 59 4F 00 00 00 00 00 00 00 00 00 00 00 00 00"),
    ), keeps)

    private fun driverOf(name: String) = Drivers.driverFor(name) as DataDriver

    @Test fun theWriteSendsTheFramesInOrderSkipsWhatTheWatchHasAndReadsBack() = runTest {
        val watch = gw5600()
        val cities = listOf(WorldCity(1, "Tokyo", "Asia/Tokyo"), WorldCity(2, "Amsterdam", "Europe/Amsterdam"), WorldCity(3, "Tokyo", "Asia/Tokyo"))
        val r = WorldCityWrite.write(watch, driverOf(watch.name).file, cities, winter) {}
        assertTrue(r.toString(), r is DriverResult.Ok)
        assertEquals(1, watch.locked)
        assertEquals(listOf(
            "1D 00 01 02 00 A0 00 19 01 FF FF FF FF FF FF",
            "1D 02 03 02 00 DC 00 19 01 FF FF FF FF FF FF",
            "1E 01 19 01 24 04 00",
            "1F 01 54 4F 4B 59 4F 00 00 00 00 00 00 00 00 00 00 00 00 00",
            "1E 02 DC 00 04 04 02",
            "1F 02 41 4D 53 54 45 52 44 41 4D 00 00 00 00 00 00 00 00 00",
            // Clock 3 had Tokyo already: nothing written for it but its pair's DST state.
        ), watch.writes)
        // Each written frame read back after the writes.
        assertEquals(listOf("1D 00", "1D 02", "1E 01", "1F 01", "1E 02", "1F 02"), watch.reads.takeLast(6))
    }

    @Test fun aFrameTheWatchDidNotKeepFails() = runTest {
        val watch = gw5600(keeps = false)
        val r = WorldCityWrite.write(watch, driverOf(watch.name).file, listOf(WorldCity(1, "Tokyo", "Asia/Tokyo")), winter) {}
        assertTrue(r.toString(), r is DriverResult.Failed)
    }

    @Test fun throughTheDriverOnlyTheSlotsTheWatchHas() = runTest {
        val watch = gw5600()
        val bound = BoundWatch(watch, Drivers.driverFor(watch.name))
        assertTrue(bound.has(Keys.WORLD_CITY_SET))
        assertTrue(bound.set(Keys.WORLD_CITY_SET, listOf(WorldCity(6, "Tokyo", "Asia/Tokyo"))) is DriverResult.Unsupported)
        assertTrue(bound.set(Keys.WORLD_CITY_SET, listOf(WorldCity(0, "Tokyo", "Asia/Tokyo"))) is DriverResult.Unsupported)
        assertEquals(emptyList<String>(), watch.writes)
        val ga = TimeWatch("CASIO GA-B2100", mutableMapOf(
            "1D 00" to bytes("1D 00 01 02 00 A0 00 00 00 FF FF FF FF FF FF"),
            "1E 01" to bytes("1E 01 00 00 00 00 00"),
            "1F 01" to bytes("1F 01 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00"),
        ))
        val r = BoundWatch(ga, Drivers.driverFor(ga.name)).set(Keys.WORLD_CITY_SET, listOf(WorldCity(1, "New York", "America/New_York")))
        assertTrue(r.toString(), r is DriverResult.Ok)
        assertEquals("1D 00 01 02 02 A0 00 CA 00 FF FF FF FF FF FF", ga.writes.first())
        assertTrue(BoundWatch(ga, Drivers.driverFor(ga.name)).set(Keys.WORLD_CITY_SET, listOf(WorldCity(2, "Tokyo", "Asia/Tokyo"))) is DriverResult.Unsupported)
        // A family whose frames are not these: refused before anything is sent.
        val bz = TimeWatch("CASIO GMW-BZ5000", mutableMapOf())
        assertTrue(BoundWatch(bz, Drivers.driverFor(bz.name)).set(Keys.WORLD_CITY_SET, listOf(WorldCity(1, "Tokyo", "Asia/Tokyo"))) is DriverResult.Unsupported)
        assertEquals(emptyList<String>(), bz.reads)
    }

    @Test fun aZoneOfThePhoneIsKnown() {
        // The table's zones all exist on the phone.
        for (c in WorldCityFrames.TABLE) ZoneId.of(c.zone)
    }
}
