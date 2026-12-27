package org.avmedia.gshockapi.driver

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** The watch's 315-city numbering (casio_cities.tsv) and how the H5600 family places a world city with them. */
class CasioCitiesTest {
    private val winter = Instant.parse("2026-01-15T12:00:00Z")
    private val summer = Instant.parse("2026-07-15T12:00:00Z")
    private val all = CasioCities.ALL

    private fun hex(b: ByteArray?) = b?.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
    private fun h5600(zone: String, name: String, number: Int? = null, at: Instant = winter) =
        WorldCityFrames.place(WorldCity(1, name, zone, number), at, all)!!

    /**
     * Cities whose Casio row and the phone's zone rules do not agree now: Morocco (table: UTC+0 with a Ramadan rule; the
     * zone: UTC+1 the whole year), and Vancouver and Edmonton (table: summer time all year from 2026). They go as a
     * custom city until the phone's rules say the same.
     */
    private val DIFFERS = setOf("CASABLANCA", "RABAT", "VANCOUVER", "EDMONTON")

    @Test fun theTableHasEveryCityOnceByNumber() {
        assertEquals(315, all.size)
        assertEquals("numbers 0 to 314, each once", (0..314).toList(), all.map { it.number }.sorted())
        assertEquals("no row twice", all.size, all.map { it.name to it.zone }.toSet().size)
        assertTrue("names fit the watch", all.all { it.name.length <= 19 && it.name == it.name.uppercase() })
    }

    @Test fun everyCityHasAZoneOfThePhoneWithItsStandardOffset() {
        val wrong = all.filter { c ->
            val rules = ZoneId.of(c.zone).rules
            val standard = minOf(rules.getOffset(winter).totalSeconds, rules.getOffset(summer).totalSeconds) / 900
            val dst = rules.getOffset(winter) != rules.getOffset(summer)
            standard != c.offset.toByte().toInt() || dst != (c.rule != 0)
        }.map { it.name }
        assertTrue("$wrong", DIFFERS.containsAll(wrong))
        assertTrue("places", all.filter { it.number != 0 }.all { it.latitude != null && it.longitude != null })
    }

    @Test fun theOld51CitiesHaveTheSameNumbersAndBytes() {
        for (t in WorldCityFrames.TABLE) {
            val c = CasioCities.byNumber(t.number)!!
            // Tehran and Asuncion no longer have summer time (Asuncion is UTC-3 now); the watch's table still has them.
            if (t.name in setOf("TEHRAN", "ASUNCION")) continue
            assertEquals(t.name, t.offset, c.offset)
            assertEquals(t.name, t.rule, c.rule)
        }
    }

    @Test fun theZonesOwnCity() {
        assertEquals("NEW YORK", CasioCities.mainOf("America/New_York")?.name)
        assertEquals("TOKYO", CasioCities.mainOf("Asia/Tokyo")?.name)
        assertEquals("HO CHI MINH CITY", CasioCities.mainOf("Asia/Ho_Chi_Minh")?.name)
        assertEquals("ROME", CasioCities.mainOf("Europe/Rome")?.name)
        assertNull(CasioCities.mainOf("Antarctica/Troll"))
    }

    @Test fun aPickedCasioCityGoesWithItsOwnNumber() {
        val osaka = h5600("Asia/Tokyo", "Osaka", 211)
        assertEquals("1E 01 D3 00 24 04 00", hex(WorldCityFrames.dstSetting(1, osaka)))
        assertEquals("OSAKA", osaka.name)
        // The zone alone: its own city; a zone that only the large table has: its city, not a city with the same rules.
        assertEquals("1E 01 19 01 24 04 00", hex(WorldCityFrames.dstSetting(1, h5600("Asia/Tokyo", "Tokyo"))))
        val brussels = h5600("Europe/Brussels", "Brussels", at = summer)
        assertEquals("1E 01 30 00 04 04 02", hex(WorldCityFrames.dstSetting(1, brussels)))
        assertEquals(WorldCityFrames.DST_AUTO or WorldCityFrames.DST_ON, brussels.flags)
        // A city named as the pick wins over the zone's own: Milan is Europe/Rome.
        assertEquals("MILAN", h5600("Europe/Rome", "Milan").table?.name)
        // A number that does not fit the zone is not taken.
        assertEquals("TOKYO", h5600("Asia/Tokyo", "Tokyo", 220).table?.name)
        // Mexico City is a Casio city; Troll is none.
        assertEquals("MEXICO CITY", h5600("America/Mexico_City", "Ciudad de México").table?.name)
        assertNull(h5600("Antarctica/Troll", "Troll").table)
    }

    @Test fun onlyTheH5600FamilyHasTheLargeTable() {
        assertSame(CasioCities.ALL, WorldCityWrite.table("CASIO GBX-H5600"))
        assertSame(CasioCities.ALL, WorldCityWrite.table("CASIO DW-H5600"))
        assertSame(WorldCityFrames.TABLE, WorldCityWrite.table("CASIO GW-B5600"))
        assertSame(WorldCityFrames.TABLE, WorldCityWrite.table("NOT A WATCH"))
        // The 51 cities: Brussels goes as Paris, as before.
        assertEquals("PARIS", WorldCityFrames.place(WorldCity(1, "Brussels", "Europe/Brussels"), winter)?.table?.name)
    }

    @Test fun aRowWithAZoneThePhoneDoesNotKnowIsLeftOut() {
        val rows = CasioCities.parse("# note\n1\tA\tAfrica/Abidjan\t0\t4\t0\t5.3\t-4.0\n2\tB\tMars/Olympus\t0\t4\t0\t\t\n3\tC\tEtc/GMT+12\t-48\t4\t0\t\t\n")
        assertEquals(listOf("A", "C"), rows.map { it.name })
        assertEquals(0xD0, rows[1].offset)
        assertNull(rows[1].latitude)
    }
}
