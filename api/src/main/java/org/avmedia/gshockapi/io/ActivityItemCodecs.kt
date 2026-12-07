package org.avmedia.gshockapi.io

/** Activity codes of the settings (not the codes of the workout log). */
object ActivityNames {
    private val NAMES =
        mapOf(
            1 to "Running", 2 to "Walking", 3 to "Biking", 4 to "Treadmill running", 5 to "Treadmill walking", 6 to "Gym",
            7 to "Pool", 8 to "Open water", 9 to "Trail running", 10 to "Motion sensor running", 11 to "Motion sensor walking",
            12 to "Trekking", 13 to "Other", 14 to "Interval timer", 15 to "Fast walking", 16 to "Interval walking",
            17 to "Motion sensor fast walking", 18 to "Motion sensor interval walking",
        )

    fun name(code: Int): String = NAMES[code] ?: "Activity $code"

    fun known(code: Int): Boolean = code in NAMES
}

/**
 * Which activities a watch family offers, with the names of its manual. One table: add a family here.
 * Codes the watch reports that are not offered stay in the list, untouched and hidden.
 */
object ActivityModels {
    /** DW-H5600 / GBX-H5600, module 3586: its manual lists exactly RUNNING, WALKING, GYM WORKOUT and INTERVAL TIMER. */
    const val H5600 = "H5600"

    private val OFFERED: Map<String, List<Int>> = mapOf(H5600 to listOf(1, 2, 6, 14))
    private val NAMES: Map<String, Map<Int, String>> =
        mapOf(H5600 to mapOf(1 to "Running", 2 to "Walking", 6 to "Gym workout", 14 to "Interval timer"))

    /** The codes offered for [family]; a family not in the table gets the general list. */
    fun offered(family: String?): List<Int> = OFFERED[family] ?: ActivityListCodec.ACTIVITIES

    fun name(
        family: String?,
        code: Int,
    ): String = NAMES[family]?.get(code) ?: ActivityNames.name(code)

    /** The enabled codes a person sees: the offered ones, in the order of the watch. */
    fun visible(
        family: String?,
        enabled: List<Int>,
    ): List<Int> = enabled.filter { it in offered(family) }
}

/**
 * Activity list (0x53): the watch has 14 slots (value index 0 to 13), 0 = unused. The list is written as one `53`
 * frame, code + the value cut to 20 bytes in all (at most 19 value bytes), with response to the all-features characteristic.
 * Value bytes from index 14 on are not activities: they are sent back exactly as read.
 */
object ActivityListCodec {
    const val CODE = 0x53
    const val MAX = 14

    /** Code byte plus value bytes: the longest frame the watch takes. */
    const val MAX_FRAME = 20

    /** The activities the settings screen offers, in this order. */
    val ACTIVITIES: List<Int> = listOf(1, 2, 3, 6, 7, 8, 9, 12, 13, 14)

    fun parse(frame: ByteArray): List<Int>? {
        if (frame.size < 2 || frame[0] != CODE.toByte()) return null
        return frame.drop(1).take(MAX).map { it.toInt() and 0xFF }.filter { it != 0 }
    }

    /** True only for the known layout: code 0x53, 1 to 19 value bytes, slots 0 to 13 each a known activity or 0. The tail is not checked. */
    fun layoutOk(frame: ByteArray): Boolean =
        frame.size in 2..MAX_FRAME && frame[0] == CODE.toByte() &&
            frame.drop(1).take(MAX).all {
                val c = it.toInt() and 0xFF
                c == 0 || ActivityNames.known(c)
            }

    /**
     * The frame for [enabled] (in order, at least one, no repeats, all known): slots 0 to 13 rewritten (padded with 0), every
     * byte from value index 14 on and the length of [frame] unchanged; null if refused.
     */
    fun encode(
        frame: ByteArray,
        enabled: List<Int>,
    ): ByteArray? {
        if (!layoutOk(frame) || enabled.isEmpty() || enabled.size > minOf(MAX, frame.size - 1)) return null
        if (enabled.distinct().size != enabled.size || enabled.any { !ActivityNames.known(it) }) return null
        val out = frame.copyOf()
        for (i in 1..minOf(MAX, frame.size - 1)) out[i] = (enabled.getOrNull(i - 1) ?: 0).toByte()
        return out
    }

    /** True when [a] and [b] agree on the code and slots 0 to 13 (what the read-back is compared on; the tail may differ). */
    fun sameSlots(
        a: ByteArray,
        b: ByteArray,
    ): Boolean =
        a.size >= 2 && b.size >= 2 && a[0] == b[0] && a.copyOfRange(0, minOf(a.size, MAX + 1)).contentEquals(b.copyOfRange(0, minOf(b.size, MAX + 1)))

    fun toggle(
        enabled: List<Int>,
        code: Int,
        on: Boolean,
    ): List<Int> = if (on) (if (code in enabled) enabled else enabled + code) else enabled - code

    /**
     * Moves [code] by [delta] (-1 or 1) places among the enabled activities that are [visible]; hidden ones keep their places
     * and are stepped over. Unchanged at either end.
     */
    fun move(
        enabled: List<Int>,
        code: Int,
        delta: Int,
        visible: (Int) -> Boolean = { true },
    ): List<Int> {
        val from = enabled.indexOf(code)
        if (from < 0 || delta == 0) return enabled
        val step = if (delta > 0) 1 else -1
        var to = from + step
        while (to in enabled.indices && !visible(enabled[to])) to += step
        if (to !in enabled.indices) return enabled
        return enabled.toMutableList().also { it.add(to, it.removeAt(from)) }
    }

    fun hex(frame: ByteArray): String = frame.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
}

/** Activity screens (0x4E + activity): index 0 the activity, then per screen three items (main, sub 1, sub 2). Read only. */
object ActivityFaceCodec {
    const val CODE = 0x4E

    val ITEMS: Map<Int, String> =
        mapOf(
            0 to "Empty", 1 to "Split time", 2 to "Distance", 3 to "Pace", 4 to "Lap time", 5 to "Lap distance", 6 to "Lap pace",
            7 to "Average pace", 8 to "Speed", 9 to "Average speed", 10 to "Calories", 11 to "Heart rate",
            12 to "Average heart rate", 13 to "Grade", 14 to "Altitude", 15 to "Ascent", 16 to "Descent",
            17 to "Vertical speed", 18 to "Steps", 19 to "Time", 20 to "Zone", 21 to "Cadence", 22 to "Stride",
        )

    /** Each screen as its three item codes; null when the frame is for another activity. A trailing partial group is dropped. */
    fun parse(
        frame: ByteArray,
        activity: Int,
    ): List<List<Int>>? {
        if (frame.size < 2 || frame[0] != CODE.toByte() || (frame[1].toInt() and 0xFF) != activity) return null
        return frame.drop(2).map { it.toInt() and 0xFF }.chunked(3).filter { it.size == 3 }
    }

    fun itemName(code: Int): String = ITEMS[code] ?: "Item $code"
}

/**
 * The per-activity wrapper (0x54). Read request: 54 00 activity class part. Answer and write: 54, activity, class, then
 * the value of that class (some answers may echo the leading 00 before the activity; both shapes are accepted and the
 * shape is kept when writing back). The wrapped value is handled with its own codec through [inner], a frame that starts
 * with the class byte, as if the class had been read on its own.
 *
 * Checked on a GBX-H5600 by writing each value and reading it back: one class per write; the watch confirms every
 * write, also one it drops, so only a read-back shows what it kept ([update] reads back). Classes: [RUN]
 * ([RunMeasurementCodec]), [HEART_RATE] ([HeartRateFlagsCodec]), [TRAINING_ALERT] ([TrainingAlertCodec]). Which
 * activities are on the watch is the activity list (0x53, [ActivityListCodec]).
 */
object ActivityItemCodec {
    const val CODE = 0x54
    const val RUN = 0x40
    const val HEART_RATE = 0x41
    const val TRAINING_ALERT = 0x55
    const val FORM_ALERT = 0x56

    /** Activity codes of the DW-H5600 ([ActivityModels.H5600] offers all but [BIKING]); the others are in [ActivityNames]. */
    const val RUNNING = 0x01
    const val WALKING = 0x02
    const val BIKING = 0x03
    const val GYM_WORKOUT = 0x06
    const val INTERVAL_TIMER = 0x0E

    /** Where the wrapped value starts in the answer frame. */
    data class Item(val activity: Int, val cls: Int, val offset: Int)

    fun request(
        activity: Int,
        cls: Int,
        part: Int = 0,
    ): ByteArray = byteArrayOf(CODE.toByte(), 0, activity.toByte(), cls.toByte(), part.toByte())

    fun parse(
        frame: ByteArray,
        activity: Int,
        cls: Int,
    ): Item? {
        if (activity !in 1..0xFF || frame.size < 4 || frame[0] != CODE.toByte()) return null

        fun at(i: Int) = frame[i].toInt() and 0xFF
        if (at(1) == activity && at(2) == cls) return Item(activity, cls, 3)
        if (frame.size >= 5 && at(1) == 0 && at(2) == activity && at(3) == cls) return Item(activity, cls, 4)
        return null
    }

    /** The wrapped value as a frame that starts with the class byte. */
    fun inner(
        frame: ByteArray,
        item: Item,
    ): ByteArray = byteArrayOf(item.cls.toByte()) + frame.copyOfRange(item.offset, frame.size)

    /** [frame] with the wrapped value replaced by [newInner] (same class byte, same size); the bytes before it stay. */
    fun withInner(
        frame: ByteArray,
        item: Item,
        newInner: ByteArray?,
    ): ByteArray? {
        if (newInner == null || newInner.size != frame.size - item.offset + 1 || newInner[0] != item.cls.toByte()) return null
        return frame.copyOf().also { newInner.copyInto(it, item.offset, 1) }
    }

    /** Frame positions for bytes of the inner frame (inner byte k >= 1 is frame byte offset + k - 1). */
    fun touched(
        item: Item,
        innerBytes: Set<Int>,
    ): Set<Int> = innerBytes.map { it + item.offset - 1 }.toSet()

    /** The write frame `54 <activity> <inner>` for an inner frame that starts with the class byte. */
    fun frame(
        activity: Int,
        inner: ByteArray,
    ): ByteArray = byteArrayOf(CODE.toByte(), activity.toByte()) + inner

    /** Reads [cls] of [activity]: the inner frame (class byte first), or null when the watch did not answer or refused. */
    suspend fun read(
        activity: Int,
        cls: Int,
    ): ByteArray? = readFrame(activity, cls)?.let { f -> parse(f, activity, cls)?.let { inner(f, it) } }

    /**
     * Read, change, write, read back one class of one activity. [change] gets the inner frame and returns the new one (or
     * null to refuse); [innerTouched] are the inner frame bytes it may change (for example [RunMeasurementCodec.FLAG_BYTES]).
     */
    suspend fun update(
        activity: Int,
        cls: Int,
        innerTouched: Set<Int>,
        change: (ByteArray) -> ByteArray?,
    ): SettingWriteResult =
        RawSettingIO.withLock(CODE) {
            update(RawSettingIO.safeWriter(), { readFrame(activity, cls) }, activity, cls, innerTouched, change)
        }

    /** [update] with its own writer and reader. The first read gives the shape (offset) the touched bytes are mapped with. */
    internal suspend fun update(
        writer: SafeSettingWrite,
        readFrame: suspend () -> ByteArray?,
        activity: Int,
        cls: Int,
        innerTouched: Set<Int>,
        change: (ByteArray) -> ByteArray?,
    ): SettingWriteResult {
        var first = readFrame()
        val item =
            first?.let { parse(it, activity, cls) }
                ?: return SettingWriteResult.Failed("The watch did not answer. Nothing was changed.")
        val read: suspend () -> ByteArray? = { first?.also { first = null } ?: readFrame() }
        return writer.updateWith(CODE, read, touched(item, innerTouched)) { frame ->
            parse(frame, activity, cls)?.takeIf { it == item }?.let { withInner(frame, it, change(inner(frame, it))) }
        }
    }

    private suspend fun readFrame(
        activity: Int,
        cls: Int,
    ): ByteArray? = RawSettingIO.read(request(activity, cls)) { parse(it, activity, cls) != null }.frame
}

/**
 * Run measurement (0x40) of one activity. Index 0 bit 0 auto lap, bit 1 auto pause, bit 2 training alerts (the on/off of
 * all alerts of the activity, the watch's TRAINING ALERT item), bit 3 use the phone's location; 1-2 auto lap distance in
 * 0.1 km (u16, [LAP_RANGE]); 4 auto lap screen (0 or 1).
 *
 * Running and Walking keep auto lap and auto pause; Gym workout and Interval timer refuse them. The phone location bit
 * is watch-wide: it is kept only on the bare 0x40 frame, which this codec also reads.
 */
object RunMeasurementCodec {
    const val CODE = 0x40
    private const val MIN_INDEX = 4
    private const val LAP = 1
    private const val PAUSE = 2
    private const val ALERTS = 4
    private const val LOCATION = 8

    /** Auto lap distance in 0.1 km: 0.1 to 10.0 km. */
    val LAP_RANGE: IntRange = 1..100

    data class Setting(
        val autoPause: Boolean,
        val trainingAlerts: Boolean,
        val phoneLocation: Boolean,
        val lapDistanceRaw: Int,
        val lapScreen: Int,
        val autoLap: Boolean = false,
    )

    fun parse(frame: ByteArray): Setting? {
        if (!Frame.hasIndex(frame, CODE, MIN_INDEX)) return null
        val flags = Frame.u8(frame, 0) ?: return null
        val distance = (Frame.u8(frame, 1) ?: return null) or ((Frame.u8(frame, 2) ?: return null) shl 8)
        return Setting(
            flags and PAUSE != 0,
            flags and ALERTS != 0,
            flags and LOCATION != 0,
            distance,
            Frame.u8(frame, 4) ?: return null,
            flags and LAP != 0,
        )
    }

    fun withAutoPause(
        frame: ByteArray,
        on: Boolean,
    ): ByteArray? = withFlag(frame, PAUSE, on)

    fun withTrainingAlerts(
        frame: ByteArray,
        on: Boolean,
    ): ByteArray? = withFlag(frame, ALERTS, on)

    fun withAutoLap(
        frame: ByteArray,
        on: Boolean,
    ): ByteArray? = withFlag(frame, LAP, on)

    fun withPhoneLocation(
        frame: ByteArray,
        on: Boolean,
    ): ByteArray? = withFlag(frame, LOCATION, on)

    /** The auto lap distance in 0.1 km ([LAP_RANGE]). */
    fun withLapDistance(
        frame: ByteArray,
        tenthsKm: Int,
    ): ByteArray? {
        if (parse(frame) == null || tenthsKm !in LAP_RANGE) return null
        return Frame.withBytes(frame, mapOf(1 to (tenthsKm and 0xFF), 2 to (tenthsKm shr 8)))
    }

    /** The auto lap screen (index 4), 0 or 1. */
    fun withLapScreen(
        frame: ByteArray,
        screen: Int,
    ): ByteArray? {
        if (parse(frame) == null || screen !in 0..1) return null
        return Frame.withBytes(frame, mapOf(4 to screen))
    }

    private fun withFlag(
        frame: ByteArray,
        mask: Int,
        on: Boolean,
    ): ByteArray? {
        if (parse(frame) == null) return null
        val flags = Frame.u8(frame, 0) ?: return null
        return Frame.withBytes(frame, mapOf(0 to Frame.bits(flags, mask, on)))
    }

    val FLAG_BYTES: Set<Int> = setOf(1)
    val LAP_BYTES: Set<Int> = setOf(2, 3)
    val LAP_SCREEN_BYTES: Set<Int> = setOf(5)
}

/**
 * Heart-rate switches of one activity (0x41): index 0 bit 2 in-zone notice, bit 3 use target, bit 4 zone alert; index 1
 * the target zone ([ZONES]; 0 and 6 refused). Per activity the watch keeps only the alert bit (on all activities) and the
 * zone, and refuses bits 2 and 3 and the mode bits; the mode is watch-wide (bare 0x41, [HeartRateSettingCodec]: index 0
 * bits 0-1, 0 off, 1 workouts and night, 2 always).
 */
object HeartRateFlagsCodec {
    private const val NOTICE = 4
    private const val TARGET = 8
    private const val ALERT = 16

    /** Target zones the watch keeps. */
    val ZONES: IntRange = 1..5

    data class Flags(val inZoneNotice: Boolean, val useTarget: Boolean, val zoneAlert: Boolean)

    fun parse(frame: ByteArray): Flags? {
        if (HeartRateSettingCodec.parse(frame) == null) return null
        val flags = Frame.u8(frame, 0) ?: return null
        return Flags(flags and NOTICE != 0, flags and TARGET != 0, flags and ALERT != 0)
    }

    fun withInZoneNotice(
        frame: ByteArray,
        on: Boolean,
    ): ByteArray? = withFlag(frame, NOTICE, on)

    fun withUseTarget(
        frame: ByteArray,
        on: Boolean,
    ): ByteArray? = withFlag(frame, TARGET, on)

    fun withZoneAlert(
        frame: ByteArray,
        on: Boolean,
    ): ByteArray? = withFlag(frame, ALERT, on)

    /** The target zone of the activity (index 1), [ZONES]. */
    fun withZone(
        frame: ByteArray,
        zone: Int,
    ): ByteArray? {
        if (parse(frame) == null || zone !in ZONES) return null
        return Frame.withBytes(frame, mapOf(1 to zone))
    }

    val ZONE_BYTES: Set<Int> = setOf(2)

    private fun withFlag(
        frame: ByteArray,
        mask: Int,
        on: Boolean,
    ): ByteArray? {
        if (parse(frame) == null) return null
        val flags = Frame.u8(frame, 0) ?: return null
        return Frame.withBytes(frame, mapOf(0 to Frame.bits(flags, mask, on)))
    }

    val FLAG_BYTES: Set<Int> = setOf(1)
}

/**
 * Training alerts of one activity (0x55): 0 time repeat, 1-2, 3-4 time 1 and 2 interval (u16), 5 distance repeat, 6-7 and
 * 8-9 distance 1 and 2 (u16), 10 calories repeat, 11 calories interval, 12 altitude repeat, 13 altitude interval. Repeat
 * is a count: 0 off, 1 to [MAX_TIMES] times, [NO_LIMIT]. Units of the intervals are not confirmed: only the repeat values
 * are written.
 *
 * The distance alert is kept on Running and Walking only. The altitude alert is stored on Running and Walking, but the
 * DW-H5600 has no altimeter and its menu lists only calories, time and distance. The on/off of all alerts of an activity
 * is [RunMeasurementCodec.withTrainingAlerts].
 */
object TrainingAlertCodec {
    const val CODE = 0x55
    private const val MIN_INDEX = 13
    const val MAX_TIMES = 10
    const val NO_LIMIT = 255

    /** A repeat value the watch takes: 0 off, 1 to [MAX_TIMES] times, [NO_LIMIT]. */
    fun validRepeat(value: Int): Boolean = value in 0..MAX_TIMES || value == NO_LIMIT

    data class Setting(
        val time1: Int,
        val time2: Int,
        val distanceRepeat: Int,
        val distance1: Int,
        val distance2: Int,
        val caloriesRepeat: Int,
        val caloriesInterval: Int,
        val altitudeRepeat: Int,
        val altitudeInterval: Int,
        val timeRepeat: Int = 0,
    )

    fun parse(frame: ByteArray): Setting? {
        if (!Frame.hasIndex(frame, CODE, MIN_INDEX)) return null
        val u = (0..MIN_INDEX).map { Frame.u8(frame, it) ?: return null }
        if (listOf(u[5], u[10], u[12]).any { !validRepeat(it) }) return null
        return Setting(
            u[1] or (u[2] shl 8), u[3] or (u[4] shl 8), u[5], u[6] or (u[7] shl 8), u[8] or (u[9] shl 8),
            u[10], u[11], u[12], u[13], u[0],
        )
    }

    fun withTimeRepeat(
        frame: ByteArray,
        value: Int,
    ): ByteArray? = withRepeat(frame, 0, value)

    fun withDistanceRepeat(
        frame: ByteArray,
        value: Int,
    ): ByteArray? = withRepeat(frame, 5, value)

    fun withCaloriesRepeat(
        frame: ByteArray,
        value: Int,
    ): ByteArray? = withRepeat(frame, 10, value)

    fun withAltitudeRepeat(
        frame: ByteArray,
        value: Int,
    ): ByteArray? = withRepeat(frame, 12, value)

    private fun withRepeat(
        frame: ByteArray,
        index: Int,
        value: Int,
    ): ByteArray? {
        if (parse(frame) == null || !validRepeat(value)) return null
        return Frame.withBytes(frame, mapOf(index to value))
    }

    val TIME_BYTES: Set<Int> = setOf(1)
    val DISTANCE_BYTES: Set<Int> = setOf(6)
    val CALORIES_BYTES: Set<Int> = setOf(11)
    val ALTITUDE_BYTES: Set<Int> = setOf(13)
}
