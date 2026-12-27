package org.avmedia.gshockapi.driver

import java.text.Normalizer
import java.time.Instant
import java.time.ZoneId
import java.time.zone.ZoneRules
import org.avmedia.gshockapi.WatchInfo
import org.avmedia.gshockapi.io.GmwB5000
import org.avmedia.gshockapi.io.GmwFrames
import timber.log.Timber

/**
 * One world time city to set: world slot [slot] (1 first; slot 0 is the home city, which the time sync sets from the
 * phone's zone), shown on the watch as [name] (upper-cased to ASCII, at most 18 characters), its time from the IANA
 * zone [zone] ("Asia/Tokyo"). [number] is a city number of the watch's table when one was picked ("OSAKA" of
 * Asia/Tokyo); null lets the zone choose.
 */
data class WorldCity(val slot: Int, val name: String, val zone: String, val number: Int? = null)

/**
 * The frames of a world city on the StandardProtocol families (gmw.json, standard.json, ecb.json): pure, no watch
 * needed. A clock is one of the watch's clocks (0 home, 1 up to 5 the world cities); each has three registers:
 *
 * - `1D` DST state, one frame per pair of clocks (0-1, 2-3, 4-5): `1D a b Fa Fb La Ha Lb Hb FF FF FF FF FF FF`. F is
 *   the clock's DST flags (bit 0 DST on now, bit 1 automatic DST, higher bits kept as the watch has them), L H its city
 *   number, little-endian.
 * - `1E` DST setting: `1E clock L H offset dstDiff rule`, the standard offset and the DST difference in quarter hours
 *   (signed), and the watch's DST rule id (0: no rule).
 * - `1F` city name: `1F clock` and 18 bytes of ASCII, zero padded.
 *
 * A city of the watch's own city table ([TABLE]) goes with its number and rule, so the watch switches its DST itself. A
 * zone that is none of them goes as a custom city: number `FD FF`, DST difference one hour, rule 0, its DST flag as the
 * zone is now (the watch does not switch it by itself).
 */
object WorldCityFrames {
    const val DST_STATE = 0x1D
    const val DST_SETTING = 0x1E
    const val CITY_NAME = 0x1F
    const val NAME_BYTES = 18

    /** The city number of a city that is not in the watch's table. */
    const val CUSTOM = 0xFFFD

    const val DST_ON = 0x01
    const val DST_AUTO = 0x02

    /** One city of the watch's own table: its number, the `1E` offset, DST difference and rule bytes, and its place when known. */
    data class TableCity(
        val name: String, val zone: String, val number: Int, val offset: Int, val dstDiff: Int, val rule: Int,
        val latitude: Double? = null, val longitude: Double? = null,
    )

    /**
     * The cities the watch offers itself, as the library's time zone notes list them (CasioTimeZoneHelper): number from
     * the A B columns, then the offset, DST difference and rule bytes.
     */
    val TABLE: List<TableCity> = listOf(
        TableCity("BAKER ISLAND", "Etc/GMT+12", 0x0139, 0xD0, 0x04, 0x00),
        TableCity("PAGO PAGO", "Pacific/Pago_Pago", 0x00D7, 0xD4, 0x04, 0x00),
        TableCity("HONOLULU", "Pacific/Honolulu", 0x007B, 0xD8, 0x04, 0x00),
        TableCity("MARQUESAS ISLANDS", "Pacific/Marquesas", 0x013A, 0xDA, 0x04, 0x00),
        TableCity("ANCHORAGE", "America/Anchorage", 0x000C, 0xDC, 0x04, 0x01),
        TableCity("LOS ANGELES", "America/Los_Angeles", 0x00A1, 0xE0, 0x04, 0x01),
        TableCity("DENVER", "America/Denver", 0x0054, 0xE4, 0x04, 0x01),
        TableCity("CHICAGO", "America/Chicago", 0x0042, 0xE8, 0x04, 0x01),
        TableCity("NEW YORK", "America/New_York", 0x00CA, 0xEC, 0x04, 0x01),
        TableCity("HALIFAX", "America/Halifax", 0x0071, 0xF0, 0x04, 0x01),
        TableCity("ST.JOHN'S", "America/St_Johns", 0x010C, 0xF2, 0x04, 0x01),
        TableCity("RIO DE JANEIRO", "America/Sao_Paulo", 0x00F1, 0xF4, 0x04, 0x00),
        TableCity("F.DE NORONHA", "America/Noronha", 0x0062, 0xF8, 0x04, 0x00),
        TableCity("PRAIA", "Atlantic/Cape_Verde", 0x00E9, 0xFC, 0x04, 0x00),
        TableCity("UTC", "UTC", 0x0000, 0x00, 0x00, 0x00),
        TableCity("LONDON", "Europe/London", 0x00A0, 0x00, 0x04, 0x02),
        TableCity("PARIS", "Europe/Paris", 0x00DC, 0x04, 0x04, 0x02),
        TableCity("ATHENS", "Europe/Athens", 0x0013, 0x08, 0x04, 0x02),
        TableCity("JEDDAH", "Asia/Riyadh", 0x0085, 0x0C, 0x04, 0x00),
        TableCity("TEHRAN", "Asia/Tehran", 0x0116, 0x0E, 0x04, 0x2B),
        TableCity("DUBAI", "Asia/Dubai", 0x005B, 0x10, 0x04, 0x00),
        TableCity("KABUL", "Asia/Kabul", 0x0088, 0x12, 0x04, 0x00),
        TableCity("KARACHI", "Asia/Karachi", 0x008B, 0x14, 0x04, 0x00),
        TableCity("DELHI", "Asia/Kolkata", 0x0052, 0x16, 0x04, 0x00),
        TableCity("KATHMANDU", "Asia/Kathmandu", 0x008C, 0x17, 0x04, 0x00),
        TableCity("DHAKA", "Asia/Dhaka", 0x0056, 0x18, 0x04, 0x00),
        TableCity("YANGON", "Asia/Yangon", 0x012F, 0x1A, 0x04, 0x00),
        TableCity("BANGKOK", "Asia/Bangkok", 0x001C, 0x1C, 0x04, 0x00),
        TableCity("HONG KONG", "Asia/Hong_Kong", 0x007A, 0x20, 0x04, 0x00),
        TableCity("PYONGYANG", "Asia/Pyongyang", 0x00EA, 0x24, 0x04, 0x00),
        TableCity("EUCLA", "Australia/Eucla", 0x0136, 0x23, 0x04, 0x00),
        TableCity("TOKYO", "Asia/Tokyo", 0x0119, 0x24, 0x04, 0x00),
        TableCity("ADELAIDE", "Australia/Adelaide", 0x0005, 0x26, 0x04, 0x04),
        TableCity("SYDNEY", "Australia/Sydney", 0x010F, 0x28, 0x04, 0x04),
        TableCity("LORD HOWE ISLAND", "Australia/Lord_Howe", 0x0137, 0x2A, 0x02, 0x12),
        TableCity("NOUMEA", "Pacific/Noumea", 0x00CD, 0x2C, 0x04, 0x00),
        TableCity("WELLINGTON", "Pacific/Auckland", 0x012B, 0x30, 0x04, 0x05),
        TableCity("CHATHAM ISLANDS", "Pacific/Chatham", 0x003F, 0x33, 0x04, 0x17),
        TableCity("NUKUALOFA", "Pacific/Tongatapu", 0x00D0, 0x34, 0x04, 0x00),
        TableCity("KIRITIMATI", "Pacific/Kiritimati", 0x0093, 0x38, 0x04, 0x00),
        TableCity("JERUSALEM", "Asia/Jerusalem", 0x0086, 0x08, 0x04, 0x2A),
        TableCity("CASABLANCA", "Africa/Casablanca", 0x003A, 0x00, 0x04, 0x0F),
        TableCity("BEIRUT", "Asia/Beirut", 0x0022, 0x08, 0x04, 0x0C),
        TableCity("NORFOLK ISLAND", "Pacific/Norfolk", 0x0138, 0x2C, 0x04, 0x04),
        TableCity("EASTER ISLAND", "Pacific/Easter", 0x005E, 0xE8, 0x04, 0x1C),
        TableCity("HAVANA", "America/Havana", 0x0075, 0xEC, 0x04, 0x15),
        TableCity("SANTIAGO", "America/Santiago", 0x0102, 0xF0, 0x04, 0x1B),
        TableCity("ASUNCION", "America/Asuncion", 0x0012, 0xF0, 0x04, 0x09),
        TableCity("PONTA DELGADA", "Atlantic/Azores", 0x00E4, 0xFC, 0x04, 0x02),
    )

    /** What one clock gets: the city number, the `1E` bytes, the DST flags (bits 0 and 1) and the name as written. */
    data class Placed(val number: Int, val offset: Int, val dstDiff: Int, val rule: Int, val flags: Int, val name: String, val table: TableCity?)

    /** [name] as the watch shows it: accents dropped, upper case ASCII, at most [NAME_BYTES] characters. */
    fun watchName(name: String): String =
        Normalizer.normalize(name, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
            .uppercase().filter { it.code in 0x20..0x7E }.trim().take(NAME_BYTES).trimEnd()

    private fun quarters(seconds: Int): Int = Math.floorDiv(seconds, 15 * 60)

    /**
     * The city of [table] for [zone] at [now]: the city [number] when given, else one of the same zone (the one named
     * [name] first, then the zone's own city, [CasioCities.mainOf]), else one with the same rules; null when none of
     * their bytes fit the zone now.
     */
    fun tableCityOf(zone: ZoneId, now: Instant, table: List<TableCity> = TABLE, number: Int? = null, name: String? = null): TableCity? {
        val rules = zone.rules
        val picked = number?.let { n -> table.firstOrNull { it.number == n } }
        val sameZone = table.filter { it.zone == zone.id }
        val own = CasioCities.mainOf(zone.id, sameZone)
        val named = name?.let(::watchName)?.takeIf { it.isNotEmpty() }?.let { n -> sameZone.firstOrNull { it.name == n } }
        val first = (listOfNotNull(picked, named, own) + sameZone).distinct()
        val candidates = first + table.filter { it !in first && runCatching { sameRules(rules, ZoneId.of(it.zone).rules, now) }.getOrDefault(false) }
        return candidates.firstOrNull { fits(it, rules, now) }
    }

    private fun sameRules(a: ZoneRules, b: ZoneRules, now: Instant): Boolean =
        a.getStandardOffset(now) == b.getStandardOffset(now) && a.getDaylightSavings(now) == b.getDaylightSavings(now) &&
            a.transitionRules == b.transitionRules && (a.nextTransition(now)?.instant == b.nextTransition(now)?.instant)

    /** The table's bytes still say what the phone's zone rules say: the standard offset, and a rule only for a zone with DST. */
    private fun fits(city: TableCity, rules: ZoneRules, now: Instant): Boolean =
        city.offset.toByte().toInt() == quarters(rules.getStandardOffset(now).totalSeconds) && (city.rule != 0) == hasDst(rules, now)

    private fun hasDst(rules: ZoneRules, now: Instant): Boolean = dstSeconds(rules, now) > 0

    /** The DST difference of the zone now, or after its next change; 0 when it has none. */
    private fun dstSeconds(rules: ZoneRules, now: Instant): Int {
        if (rules.isDaylightSavings(now)) return rules.getDaylightSavings(now).seconds.toInt()
        val next = rules.nextTransition(now) ?: return 0
        return rules.getDaylightSavings(next.instant.plusSeconds(1)).seconds.toInt()
    }

    /** What [city] writes at [now] with the cities of [table]; null for a zone the phone does not know or a name with nothing to show. */
    fun place(city: WorldCity, now: Instant, table: List<TableCity> = TABLE): Placed? {
        val zone = runCatching { ZoneId.of(city.zone) }.getOrNull() ?: return null
        val name = watchName(city.name).ifEmpty { return null }
        val rules = zone.rules
        val inDst = rules.isDaylightSavings(now)
        tableCityOf(zone, now, table, city.number, city.name)?.let { t ->
            val flags = if (t.rule != 0) DST_AUTO or (if (inDst) DST_ON else 0) else 0
            return Placed(t.number, t.offset, t.dstDiff, t.rule, flags, name, t)
        }
        val diff = dstSeconds(rules, now).takeIf { it > 0 }?.let(::quarters) ?: 4
        return Placed(CUSTOM, quarters(rules.getStandardOffset(now).totalSeconds) and 0xFF, diff, 0, if (inDst) DST_ON else 0, name, null)
    }

    /** The `1D` request of the pair that holds [clock]: `1D 00`, `1D 02` or `1D 04`. */
    fun dstRequest(clock: Int): ByteArray = byteArrayOf(DST_STATE.toByte(), (clock / 2 * 2).toByte())

    fun settingRequest(clock: Int): ByteArray = byteArrayOf(DST_SETTING.toByte(), clock.toByte())

    fun nameRequest(clock: Int): ByteArray = byteArrayOf(CITY_NAME.toByte(), clock.toByte())

    /**
     * The `1D` frame [read] with [clock]'s flags and number set; null when [read] is not that pair's 15-byte frame. The
     * flags above bit 1 stay as the watch has them, the tail is `FF`.
     */
    fun dstState(read: ByteArray, clock: Int, p: Placed): ByteArray? {
        if (read.size < 15 || (read[0].toInt() and 0xFF) != DST_STATE || (read[1].toInt() and 0xFF) != clock / 2 * 2) return null
        val out = read.copyOf(15)
        val pos = clock % 2
        out[3 + pos] = ((read[3 + pos].toInt() and (DST_ON or DST_AUTO).inv()) or p.flags).toByte()
        out[5 + 2 * pos] = (p.number and 0xFF).toByte()
        out[6 + 2 * pos] = (p.number shr 8 and 0xFF).toByte()
        for (i in 9 until 15) out[i] = 0xFF.toByte()
        return out
    }

    fun dstSetting(clock: Int, p: Placed): ByteArray = byteArrayOf(
        DST_SETTING.toByte(), clock.toByte(), (p.number and 0xFF).toByte(), (p.number shr 8 and 0xFF).toByte(),
        p.offset.toByte(), p.dstDiff.toByte(), p.rule.toByte(),
    )

    fun cityName(clock: Int, p: Placed): ByteArray =
        ByteArray(2 + NAME_BYTES).also { out ->
            out[0] = CITY_NAME.toByte(); out[1] = clock.toByte()
            p.name.toByteArray(Charsets.US_ASCII).take(NAME_BYTES).forEachIndexed { i, b -> out[2 + i] = b }
        }

    /** The name in a `1F` answer of [clock]; null for another frame, "" for an empty slot. */
    fun nameOf(frame: ByteArray, clock: Int): String? {
        if (frame.size < 3 || (frame[0].toInt() and 0xFF) != CITY_NAME || (frame[1].toInt() and 0xFF) != clock) return null
        return frame.drop(2).takeWhile { it.toInt() != 0 }.map { (it.toInt() and 0xFF).toChar() }.joinToString("").trim()
    }

    /** Whether the watch's `1D` answer [back] holds what [written] set (bytes 1 to 8; the tail is the watch's). */
    fun sameDstState(back: ByteArray, written: ByteArray): Boolean =
        back.size >= 9 && written.size >= 9 && (0 until 9).all { back[it] == written[it] }
}

/**
 * The world city write of the StandardProtocol families and the H5600 family: which models have it ([slots]) and the
 * write itself ([write]). Only on the link; all at once while no time sync runs on that watch.
 */
object WorldCityWrite {
    /**
     * Data files whose frames are the ones of [WorldCityFrames]. The GMW-BZ5000 and GW-BX5600 send them bundled, MTG and
     * OCW not checked. The H5600 family (h5600.json): the same three registers for its one world clock, from the GBX-H5600's
     * own `1D 00` answer (`1D 00 01 02 02 D6 76 00 00 FF FF FF FF FF FF`: the pair 0-1, flags with bit 1 automatic, the city
     * numbers, the FF tail) and the `1E 0n` / `1F 0n` reads the app makes of it today.
     */
    private val FAMILIES = setOf("gmw", "standard", "h5600")
    private val NOT_THESE = setOf("GMW-BZ5000", "GBD-H2000", "DW-GH5600")

    /** Families whose write is not checked on a watch yet: [checked] says so until the owner confirms it. */
    private val NOT_CHECKED = setOf("h5600")

    /**
     * The city table a world city of [file]'s family is placed with: the watch's own 315-city numbering ([CasioCities]) on
     * the H5600 family, the 51 of [WorldCityFrames.TABLE] on the others.
     */
    fun table(file: DataFile): List<WorldCityFrames.TableCity> = if (file.family == "h5600") CasioCities.ALL else WorldCityFrames.TABLE

    /** The city table of the watch [advertisedName] ([table]); the 51 cities for a watch without a data driver. */
    fun table(advertisedName: String): List<WorldCityFrames.TableCity> =
        runCatching { (Drivers.driverFor(advertisedName) as? DataDriver)?.let { table(it.file) } }.getOrNull() ?: WorldCityFrames.TABLE

    /** Whether the world city write of [advertisedName] was checked on a watch; false: not checked on a watch yet. */
    fun checked(advertisedName: String): Boolean =
        (Drivers.driverFor(advertisedName) as? DataDriver)?.file?.family !in NOT_CHECKED

    /** Models whose watch has fewer world clocks than the model table says. */
    private val WORLD_SLOTS = mapOf("DW-B5600" to 1)

    /** How many world cities [file]'s driver can set on [advertisedName]: 0 when it cannot. */
    fun slots(file: DataFile, advertisedName: String): Int {
        if (file.family !in FAMILIES || DataFile.modelName(advertisedName) in NOT_THESE) return 0
        val model = file.model(advertisedName) ?: return 0
        if (Keys.WORLD_CITIES !in model.capabilities(file.capabilities)) return 0
        val clocks = runCatching { WatchInfo.infoFor(advertisedName).worldCitiesCount }.getOrDefault(0).coerceAtMost(6)
        return minOf((clocks - 1).coerceAtLeast(0), WORLD_SLOTS[DataFile.modelName(advertisedName)] ?: Int.MAX_VALUE)
    }

    /** How many world cities the watch [advertisedName] can be given here: 0 when its driver cannot. */
    fun slots(advertisedName: String): Int =
        (Drivers.driverFor(advertisedName) as? DataDriver)?.let { slots(it.file, advertisedName) } ?: 0

    /**
     * Families whose watch answers `1E` reads in turn and takes the world city in one transaction (
     * one world clock): the H5600 family. Its `1E` read ignores the clock asked for: it answers clock 0, clock 1, then a
     * refusal (`FF 81 1E`), and again from clock 0. A `1E` read with no clock at all is answered in the same turn, after the `1D`
     * write. Its write is wrapped in the DST transaction (`21 00 01` before, `21 01 01` after), and `1E 00` is written
     * back as read before `1E 01`.
     */
    private val IN_TURN = setOf("h5600")

    /** Reads of a register answered in turn before giving up: two clocks and the refusal that ends a round. */
    private const val TURN_TRIES = 3

    /**
     * Writes [cities] on [conn]: per city its `1D` (read, change its clock's bytes, write), `1E` and `1F`, each skipped
     * when the watch has it already, then every written frame read back. Ok when the watch kept them all; Failed when one
     * read, write or read-back did not; Unconfirmed when a read-back did not answer.
     */
    suspend fun write(conn: WatchConnection, file: DataFile, cities: List<WorldCity>, now: Instant = Instant.now(), log: (String) -> Unit = { Timber.i(it) }): DriverResult<Unit> {
        val id = Keys.WORLD_CITY_SET.id
        val n = slots(file, conn.name)
        if (n == 0) return DriverResult.Unsupported(id, "${DataFile.modelName(conn.name)} cannot set its world cities here")
        if (cities.isEmpty()) return DriverResult.Ok(Unit)
        cities.firstOrNull { it.slot !in 1..n }?.let { return DriverResult.Unsupported(id, "${DataFile.modelName(conn.name)} has world cities 1 to $n, not ${it.slot}") }
        if (cities.map { it.slot }.toSet().size != cities.size) return DriverResult.Failed(id, "one city per slot")
        val table = table(file)
        val placed = cities.associate { c -> c.slot to (WorldCityFrames.place(c, now, table) ?: return DriverResult.Failed(id, "no time zone ${c.zone} or no name")) }
        val inTurn = file.family in IN_TURN
        return conn.withTimeFrames {
            val session = inTurn || (file.family == "gmw" && GmwB5000.clockEditSession)
            if (session) {
                if (!conn.writeFrame(GmwFrames.SESSION_BEGIN)) return@withTimeFrames DriverResult.Failed(id, "the DST transaction did not start")
                log("World cities: DST transaction started: ${hex(GmwFrames.SESSION_BEGIN)}")
            }
            val written = try {
                writeAll(conn, placed, inTurn, log)
            } finally {
                if (session) {
                    val ended = conn.writeFrame(GmwFrames.SESSION_END)
                    log("World cities: DST transaction end ${hex(GmwFrames.SESSION_END)} " + if (ended) "written" else "not confirmed")
                }
            }
            when (written) {
                is Written.Failed -> DriverResult.Failed(id, written.reason)
                is Written.Frames -> readBack(conn, written.frames, placed.size, inTurn, log)
            }
        }
    }

    private fun hex(b: ByteArray) = b.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }

    private sealed interface Written {
        data class Frames(val frames: List<Pair<ByteArray, ByteArray>>) : Written
        data class Failed(val reason: String) : Written
    }

    private fun clockOf(frame: ByteArray): Int? = frame.getOrNull(1)?.toInt()?.and(0xFF)

    private fun isDstSetting(frame: ByteArray) = (frame[0].toInt() and 0xFF) == WorldCityFrames.DST_SETTING

    /**
     * The answer to [request] for its clock. In turn ([inTurn], `1E` only): read up to [TURN_TRIES] times until that
     * clock's answer comes; other clocks and the refusal that ends a round are skipped.
     */
    private suspend fun readClock(conn: WatchConnection, request: ByteArray, inTurn: Boolean, log: (String) -> Unit): ByteArray? {
        if (!inTurn || !isDstSetting(request)) return conn.readFrame(request)
        val clock = clockOf(request)
        repeat(TURN_TRIES) {
            val read = conn.readFrameInTurn(request)
            when {
                read == null -> log("World cities: ${hex(request)} refused or not answered (the end of the watch's round), asked again")
                clockOf(read) == clock -> return read
                else -> log("World cities: ${hex(request)} answered with clock ${clockOf(read)} (the watch answers in turn), asked again")
            }
        }
        return null
    }

    private suspend fun writeAll(conn: WatchConnection, placed: Map<Int, WorldCityFrames.Placed>, inTurn: Boolean, log: (String) -> Unit): Written {
        val written = mutableListOf<Pair<ByteArray, ByteArray>>()

        suspend fun put(request: ByteArray, frame: ByteArray, what: String): String? {
            if (!conn.writeFrame(frame)) return "the watch did not confirm $what"
            log("World cities: $what written: ${hex(frame)}")
            written += request to frame
            return null
        }

        // 1D: one frame per pair of clocks, both of a pair changed in one write.
        for ((pair, clocks) in placed.keys.sorted().groupBy { it / 2 }) {
            val request = WorldCityFrames.dstRequest(pair * 2)
            val read = conn.readFrame(request) ?: return Written.Failed("no answer to ${hex(request)}")
            var frame = read
            for (c in clocks) frame = WorldCityFrames.dstState(frame, c, placed.getValue(c)) ?: return Written.Failed("an unknown answer to ${hex(request)}: ${hex(read)}")
            if (WorldCityFrames.sameDstState(read, frame)) log("World cities: DST state of clocks ${pair * 2}-${pair * 2 + 1} already as wanted")
            else put(request, frame, "DST state of clocks ${pair * 2}-${pair * 2 + 1}")?.let { return Written.Failed(it) }
        }
        // In turn: the home clock's 1E written back as read before the world clock's, in the watch's own order.
        if (inTurn) {
            val request = WorldCityFrames.settingRequest(0)
            val home = readClock(conn, request, true, log) ?: return Written.Failed("no answer to ${hex(request)}")
            if (!conn.writeFrame(home)) return Written.Failed("the watch did not confirm DST setting of clock 0")
            log("World cities: DST setting of clock 0 written back as read: ${hex(home)}")
        }
        for ((clock, p) in placed.toSortedMap()) {
            log("World cities: clock $clock ${p.name}: " + (p.table?.let { "the watch's city %s (%04X), rule %02X".format(it.name, p.number, p.rule) } ?: "custom city, DST ${if (p.flags and WorldCityFrames.DST_ON != 0) "on" else "off"}, not switched by the watch"))
            for ((request, frame, what) in listOf(
                Triple(WorldCityFrames.settingRequest(clock), WorldCityFrames.dstSetting(clock, p), "DST setting of clock $clock"),
                Triple(WorldCityFrames.nameRequest(clock), WorldCityFrames.cityName(clock, p), "name of clock $clock"),
            )) {
                val read = readClock(conn, request, inTurn, log) ?: return Written.Failed("no answer to ${hex(request)}")
                if (read.contentEquals(frame)) log("World cities: $what already as wanted")
                else put(request, frame, what)?.let { return Written.Failed(it) }
            }
        }
        return Written.Frames(written)
    }

    /** Every written frame read back: what the watch kept. */
    private suspend fun readBack(conn: WatchConnection, written: List<Pair<ByteArray, ByteArray>>, cities: Int, inTurn: Boolean, log: (String) -> Unit): DriverResult<Unit> {
        val id = Keys.WORLD_CITY_SET.id
        for ((request, frame) in written) {
            val back = readClock(conn, request, inTurn, log)
                ?: return DriverResult.Unconfirmed(id).also { log("World cities: no read-back of ${hex(request)}") }
            val same = if ((frame[0].toInt() and 0xFF) == WorldCityFrames.DST_STATE) WorldCityFrames.sameDstState(back, frame) else back.contentEquals(frame)
            if (!same) {
                log("World cities: the watch did not keep ${hex(frame)}, it answers ${hex(back)}")
                return DriverResult.Failed(id, "The watch did not keep the world city.")
            }
        }
        log("World cities: $cities set, ${written.size} frames written and read back")
        return DriverResult.Ok(Unit)
    }
}
