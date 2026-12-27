package org.avmedia.gshockapi.io

import org.avmedia.gshockapi.model.StepCounterData
import org.avmedia.gshockapi.model.WorkoutSession
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import timber.log.Timber

/**
 * A copy of the watch reads that feed a screen (LifeLog, sleep, `0x28`, workouts, setting reads), raw and decoded, for
 * an app that keeps them for analysis. Nothing is done while [sink] is null. A sink that throws never touches the read.
 */
object WatchDataTap {
    /**
     * One read: its [kind] ("lifelog", "sleep", "condition", "notice" (a `0x28` the watch sent unasked), "workout",
     * "setting"), the [raw] bytes, more raw parts by
     * name (a LifeLog section by its tag, "0x53"), the [decoded] result as the library made it, the request [code] of a
     * setting read, the watch's [model] name ("" when unknown) and the key of its link [watch] (its address; "" when
     * not known), so two watches of one model stay apart. [at]: when the watch sent [raw] (a copy made later, the
     * LifeLog read's `0x28`, keeps the time it came), so a newer `0x28` is told from an older one; on
     * [WatchQuiet.clock], not the wall clock.
     */
    class Read(
        val kind: String,
        val raw: ByteArray,
        val decoded: Any?,
        val parts: Map<String, ByteArray> = emptyMap(),
        val code: Int? = null,
        val model: String = "",
        val watch: String = "",
        val at: Long = WatchQuiet.now(),
    )

    @Volatile
    var sink: ((Read) -> Unit)? = null

    private val _reads = MutableSharedFlow<Read>(extraBufferCapacity = READ_BUFFER, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Every read as it is copied, for the drivers' events ([org.avmedia.gshockapi.driver.WatchDriver.events]); never waits. */
    val reads: SharedFlow<Read> = _reads.asSharedFlow()

    /** Someone takes the copies: the [sink] or a collector of [reads]. */
    private fun wanted(): Boolean = sink != null || _reads.subscriptionCount.value > 0

    private const val READ_BUFFER = 64
    private const val FRAME_HEADER_SIZE = 5
    private const val TAG_SLEEP_STAGES = 0x53
    private const val TAG_NIGHT = 0x5A

    fun emit(read: Read) {
        _reads.tryEmit(read)
        val s = sink ?: return
        runCatching { s(read) }.onFailure { Timber.w(it, "Watch data copy failed") }
    }

    private fun tag(t: Int) = "0x%02X".format(t)

    /**
     * A decoded LifeLog read: the stream's header with every section as a part ("lifelog"), the sleep sections with the
     * decoded nights and stages ("sleep"), and the `0x28` answer of its setup ("condition", received at [conditionAt]).
     */
    internal fun lifeLog(
        model: String, watch: String, notifications: List<ByteArray>, announced: Map<Int, Int>, condition: ByteArray?, decoded: StepCounterData,
        conditionAt: Long = WatchQuiet.now(),
    ) {
        if (!wanted()) return
        runCatching {
            val stream = H5600HealthDecoder.lifeLogStream(notifications, announced)
            val spans = H5600HealthDecoder.locateFrames(stream, announced)
            val bodies = spans.mapValues { (_, r) -> if (r.first + FRAME_HEADER_SIZE <= r.last + 1) stream.copyOfRange(r.first + FRAME_HEADER_SIZE, r.last + 1) else ByteArray(0) }
            val headerEnd = spans.values.minOfOrNull { it.first } ?: stream.size
            emit(Read("lifelog", stream.copyOf(headerEnd), decoded.copy(raw = null), bodies.mapKeys { tag(it.key) }, model = model, watch = watch))
            val night = bodies[TAG_NIGHT]
            val stages = bodies[TAG_SLEEP_STAGES]
            if (night != null || stages != null) {
                emit(Read("sleep", night ?: ByteArray(0), decoded.h5600?.sleep, stages?.let { mapOf(tag(TAG_SLEEP_STAGES) to it) }.orEmpty(), model = model, watch = watch))
            }
            if (condition != null) emit(Read("condition", condition, conditionFlags(condition), model = model, watch = watch, at = conditionAt))
        }.onFailure { Timber.w(it, "Watch data copy failed") }
    }

    /**
     * What the library reads from a `0x28` answer (code byte first, [WatchCondition]): the workout flag (b7), workouts
     * waiting (b7 is 1 or 2), LifeLog waiting (b9 bit 0x01) and the watch asking not to be changed (b8 bit 0x04).
     */
    fun conditionFlags(b: ByteArray): Map<String, Any?> = mapOf(
        "workoutFlag" to b.getOrNull(WatchCondition.ACTIVITY_POSITION)?.let { it.toInt() and 0xFF },
        "activityLogPending" to WatchCondition.activityWaiting(b),
        "lifeLogPending" to WatchCondition.lifeLogWaiting(b),
        "noChange" to WatchCondition.noChange(b),
    )

    /** A `0x28` the watch sent by itself (no read of ours waited for it): kind "notice", code first. */
    internal fun notice(model: String, watch: String, frame: ByteArray) {
        if (!wanted() || frame.isEmpty()) return
        emit(Read("notice", frame, conditionFlags(frame), code = WatchCondition.CODE, model = model, watch = watch))
    }

    /** A `0x28` that answered a read of the link (the connection or LifeLog setup's): kind "answer", code first. */
    internal fun answer(model: String, watch: String, frame: ByteArray) {
        if (!wanted() || frame.isEmpty()) return
        emit(Read("answer", frame, conditionFlags(frame), code = WatchCondition.CODE, model = model, watch = watch))
    }

    /** A workout read: the header, the data, lap and one-minute lap blocks as read (each block whole), and the decoded session. */
    internal fun workout(
        header: WorkoutHeader,
        data: List<ByteArray>,
        laps: List<ByteArray>,
        session: WorkoutSession,
        watch: String = "",
        minuteLaps: List<ByteArray> = emptyList(),
    ) {
        if (!wanted()) return
        emit(Read("workout", header.raw, session, mapOf("data" to concat(data), "laps" to concat(laps), "minuteLaps" to concat(minuteLaps)), watch = watch))
    }

    private fun concat(blocks: List<ByteArray>): ByteArray = blocks.fold(ByteArray(0)) { a, b -> a + b }

    /** A setting read that was answered: the frame, code first. */
    internal fun setting(model: String, frame: IntArray, watch: String = "") {
        if (!wanted() || frame.isEmpty()) return
        emit(Read("setting", ByteArray(frame.size) { frame[it].toByte() }, null, code = frame[0], model = model, watch = watch))
    }
}
