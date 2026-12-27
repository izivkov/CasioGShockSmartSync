package org.avmedia.gshockapi.io

/**
 * The DW-H5600 family `0x28` answer or notice, code byte first (so "b8" is frame position 8), for example
 * `28 06 1E 00 00 FA 00 00 00 00`. Every byte:
 * - b1: battery level, raw 1 to 7 ([h5600BatteryStep]: CHG, LOW, 1 to 4 bars, HIGH); low together with a low
 *   temperature, writes and updates are best held back;
 * - b2: temperature, signed, degrees Celsius;
 * - b3: flash status, one bit per stored download not yet erased: 0x01 DST rules, 0x02 watch software, 0x04 map,
 *   0x08 and 0x10 GPS chip firmware, 0x20 Bluetooth firmware, 0x40 swim firmware;
 * - b4: 1 when the watch needs GPS ephemeris data;
 * - b5, b6: MTU size, u16 little-endian;
 * - b7: 1 or 2 when workouts (the activity log) wait, no difference made between the two ([WorkoutReadTrigger.FLAG_POSITION]);
 * - b8: bit 0x01 the time was changed on the watch, bit 0x02 the home city or DST was changed on the watch, bit 0x04 the
 *   watch asks not to be changed now (no automatic time or DST update while it is set);
 * - b9: bit 0x01 LifeLog data waits.
 * Other bits of b8 and b9 and other values of b7 are not used. Each value is null when the frame is not a `0x28` or too
 * short. Pure.
 */
object WatchCondition {
    const val CODE = 0x28
    const val BATTERY_POSITION = 1
    const val TEMPERATURE_POSITION = 2
    const val FLASH_POSITION = 3
    const val EPHEMERIS_POSITION = 4
    const val MTU_POSITION = 5
    const val ACTIVITY_POSITION = WorkoutReadTrigger.FLAG_POSITION
    const val CHANGE_POSITION = 8
    const val LIFELOG_POSITION = 9
    const val TIME_CHANGED = 0x01
    const val HOME_CHANGED = 0x02
    const val NO_CHANGE = 0x04
    const val LIFELOG_WAITING = 0x01

    /** Bits of [flashStatus]: a stored download of this kind is not erased yet. */
    const val FLASH_DST_RULES = 0x01
    const val FLASH_WATCH_SOFTWARE = 0x02
    const val FLASH_MAP = 0x04
    const val FLASH_GPS_FIRMWARE = 0x08 or 0x10
    const val FLASH_BLUETOOTH_FIRMWARE = 0x20
    const val FLASH_SWIM_FIRMWARE = 0x40

    private fun at(b: ByteArray?, i: Int): Int? =
        b?.takeIf { (it.firstOrNull()?.toInt()?.and(0xFF)) == CODE }?.getOrNull(i)?.toInt()?.and(0xFF)

    /** The battery level as the watch sends it (b1), before scaling to percent. */
    fun batteryRaw(b: ByteArray?): Int? = at(b, BATTERY_POSITION)

    /** The raw battery levels of the H5600 family: 1 CHG, 2 LOW, 3 to 6 = 1 to 4 bars, 7 HIGH. */
    const val H5600_BATTERY_MIN = 1
    const val H5600_BATTERY_MAX = 7

    /**
     * The H5600 family's battery as a step 0 (CHG) to 6 (HIGH); percent is step * 100 / 6. Null for a raw level the
     * watch's scale does not have: 0 (no level given) and above 7.
     */
    fun h5600BatteryStep(raw: Int?): Int? = raw?.takeIf { it in H5600_BATTERY_MIN..H5600_BATTERY_MAX }?.minus(H5600_BATTERY_MIN)

    /** The temperature in degrees Celsius (b2, signed). */
    fun temperature(b: ByteArray?): Int? = at(b, TEMPERATURE_POSITION)?.toByte()?.toInt()

    /** The flash status bits (b3), see the FLASH_ constants. */
    fun flashStatus(b: ByteArray?): Int? = at(b, FLASH_POSITION)

    /** The watch needs GPS ephemeris data (b4 is 1). */
    fun needsEphemeris(b: ByteArray?): Boolean? = at(b, EPHEMERIS_POSITION)?.let { it == 1 }

    /** The MTU size (b5 and b6, u16 little-endian). */
    fun mtu(b: ByteArray?): Int? {
        val low = at(b, MTU_POSITION) ?: return null
        val high = at(b, MTU_POSITION + 1) ?: return null
        return low or (high shl 8)
    }

    /** Workouts wait (b7 is 1 or 2). */
    fun activityWaiting(b: ByteArray?): Boolean? = at(b, ACTIVITY_POSITION)?.let { WorkoutReadTrigger.waiting(it) }

    /** LifeLog data waits (b9 bit 0x01). */
    fun lifeLogWaiting(b: ByteArray?): Boolean? = at(b, LIFELOG_POSITION)?.let { it and LIFELOG_WAITING != 0 }

    /** The watch asks not to be changed now (b8 bit 0x04). */
    fun noChange(b: ByteArray?): Boolean? = at(b, CHANGE_POSITION)?.let { it and NO_CHANGE != 0 }

    /** The time was changed on the watch (b8 bit 0x01). */
    fun timeChanged(b: ByteArray?): Boolean? = at(b, CHANGE_POSITION)?.let { it and TIME_CHANGED != 0 }

    /** The home city or DST was changed on the watch (b8 bit 0x02). */
    fun homeChanged(b: ByteArray?): Boolean? = at(b, CHANGE_POSITION)?.let { it and HOME_CHANGED != 0 }

    /** "b7=01 b8=04 b9=01" ("--" for a byte that is missing), for the log. */
    fun bytesLine(b: ByteArray?): String =
        listOf(ACTIVITY_POSITION, CHANGE_POSITION, LIFELOG_POSITION).joinToString(" ") { i ->
            "b$i=" + (b?.getOrNull(i)?.let { "%02X".format(it.toInt() and 0xFF) } ?: "--")
        }
}

/**
 * Tells the watch's own `0x28` notices from the answers to our reads, per link: each read of `0x28` the link writes is
 * [asked]; a `0x28` that comes while a read waits (at most [windowMs]) is its answer, any other came unasked.
 */
class ConditionNotices(private val clock: () -> Long = System::currentTimeMillis, private val windowMs: Long = ANSWER_WINDOW_MS) {
    private val asks = ArrayDeque<Long>()

    /** A `0x28` read went to the watch. */
    fun asked() = synchronized(asks) { asks.addLast(clock()) }

    /** A `0x28` came: true when no read waited for it (the watch sent it by itself). */
    fun unasked(): Boolean = synchronized(asks) {
        val now = clock()
        while (asks.isNotEmpty() && now - asks.first() > windowMs) asks.removeFirst()
        if (asks.isEmpty()) true else { asks.removeFirst(); false }
    }

    /** A new link: reads of the last one get no answer. */
    fun reset() = synchronized(asks) { asks.clear() }

    companion object {
        const val ANSWER_WINDOW_MS = 5_000L
    }
}
