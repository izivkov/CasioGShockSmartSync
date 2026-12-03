package org.avmedia.gshockapi.io

/**
 * The flags of a DW-H5600 family `0x28` answer or notice (code byte first, so "b8" is frame position 8,
 * `28 05 20 00 00 FA 00 00 04 00`):
 * - b7: 1 or 2 when workouts (the activity log) wait ([WorkoutReadTrigger.FLAG_POSITION]);
 * - b8: bit 0x01 the time was changed on the watch, bit 0x02 the home city or DST was changed on the watch, bit 0x04 the
 *   watch asks not to be changed now (no automatic time or DST update while it is set);
 * - b9: bit 0x01 LifeLog data waits.
 * Each value is null when the frame is not a `0x28` or too short. Pure.
 */
object WatchCondition {
    const val CODE = 0x28
    const val ACTIVITY_POSITION = WorkoutReadTrigger.FLAG_POSITION
    const val CHANGE_POSITION = 8
    const val LIFELOG_POSITION = 9
    const val TIME_CHANGED = 0x01
    const val HOME_CHANGED = 0x02
    const val NO_CHANGE = 0x04
    const val LIFELOG_WAITING = 0x01

    private fun at(b: ByteArray?, i: Int): Int? =
        b?.takeIf { (it.firstOrNull()?.toInt()?.and(0xFF)) == CODE }?.getOrNull(i)?.toInt()?.and(0xFF)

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
