package org.avmedia.gshockapi.driver

import java.time.ZoneId
import org.avmedia.gshockapi.driver.WorldCityFrames.TableCity

/**
 * The world time cities of the Casio watch app (casio_cities.tsv): 315 cities, each with the city number the watch is
 * given, its name as the watch shows it, an IANA zone of ours, the standard offset and DST difference in quarter hours,
 * the DST rule id and the place. Several cities can share one zone ("OSAKA" and "TOKYO" are both Asia/Tokyo); the
 * zone's own city is [mainOf]. Rows whose zone the phone does not know are left out.
 */
object CasioCities {
    const val PATH = "org/avmedia/gshockapi/driver/casio_cities.tsv"

    val ALL: List<TableCity> by lazy {
        parse(requireNotNull(CasioCities::class.java.classLoader?.getResourceAsStream(PATH)) { "$PATH is not in the library" }.bufferedReader().use { it.readText() })
    }

    private val byNumber: Map<Int, TableCity> by lazy { ALL.associateBy { it.number } }
    private val byZone: Map<String, List<TableCity>> by lazy { ALL.groupBy { it.zone } }

    /** The rows of [text]: number, name, zone, offset, DST difference, rule, latitude, longitude, tab separated; "#" lines are notes. */
    fun parse(text: String): List<TableCity> = text.lineSequence().filter { it.isNotBlank() && !it.startsWith("#") }.mapNotNull { line ->
        val f = line.split('\t')
        if (f.size < 6) return@mapNotNull null
        val zone = f[2].trim()
        if (runCatching { ZoneId.of(zone) }.isFailure) return@mapNotNull null
        TableCity(
            f[1].trim(), zone, f[0].trim().toInt(), f[3].trim().toInt() and 0xFF, f[4].trim().toInt(), f[5].trim().toInt(),
            f.getOrNull(6)?.trim()?.toDoubleOrNull(), f.getOrNull(7)?.trim()?.toDoubleOrNull(),
        )
    }.toList()

    fun byNumber(number: Int): TableCity? = byNumber[number]

    /** The cities of [zone], in table order. */
    fun ofZone(zone: String): List<TableCity> = byZone[zone].orEmpty()

    /**
     * The zone's own city: the one named as the zone ("America/New_York" is "NEW YORK"), else one whose name starts with
     * it ("HO CHI MINH CITY"), else the first of the zone; null when no city has the zone.
     */
    fun mainOf(zone: String): TableCity? = mainOf(zone, ofZone(zone))

    /** As [mainOf], among [rows] (the cities of [zone] in another table). */
    fun mainOf(zone: String, rows: List<TableCity>): TableCity? {
        if (rows.isEmpty()) return null
        val own = WorldCityFrames.watchName(zone.substringAfterLast('/').replace('_', ' '))
        return rows.firstOrNull { it.name == own } ?: rows.firstOrNull { it.name.startsWith(own) } ?: rows.first()
    }
}
