package org.avmedia.gshockapi.link

import org.avmedia.gshockapi.ble.GetSetMode
import org.avmedia.gshockapi.casio.Outcome

/** Who asked for a job: shown with its result and used for the order within one priority. */
sealed interface JobSource {
    data object User : JobSource

    data class Plugin(val id: String) : JobSource

    data class System(val name: String) : JobSource
}

/** The order between jobs that wait: a tap in the app first, a background read last. Equal priority: first asked, first run. */
enum class JobPriority { USER, NOTIFICATION, COMMAND, BACKGROUND }

/** What a job does when the link drops: wait for it to come back (up to its deadline) or end at once. */
enum class OnDisconnect { WAIT, CANCEL }

/**
 * One job on one watch link. [deadlineMs] bounds the whole job from the moment it is asked: waiting for the link, waiting
 * behind other jobs and running. A job never outlives it.
 */
data class JobSpec(
    val name: String,
    val source: JobSource,
    val priority: JobPriority,
    val deadlineMs: Long = COMMAND_DEADLINE_MS,
    val onDisconnect: OnDisconnect = OnDisconnect.WAIT,
    /** After this job ended the link stays quiet this long for a job that [startsQuiet]. */
    val settleMs: Long = 0L,
    /**
     * The job's first turn waits until every ended job's [settleMs] passed (other jobs run meanwhile). A transfer start:
     * the watch refused one (`03 01`, `00 01 04` busy) that came right after another exchange or transfer.
     */
    val startsQuiet: Boolean = false,
) {
    companion object {
        /** How long a command waits for a watch that is away before it fails (3 min). */
        const val COMMAND_DEADLINE_MS = 3 * 60 * 1000L

        /** The quiet after a command before a transfer starts (a time exchange is several reads in a row). */
        const val COMMAND_SETTLE_MS = 1_000L

        /** The quiet after a LifeLog or workout transfer before the next one starts (the watch refused a start 5 ms later). */
        const val TRANSFER_SETTLE_MS = 3_000L
    }
}

enum class FailReason {
    /** The deadline passed: while the watch was away, behind other jobs, or while running. */
    DEADLINE,

    /** The link dropped and the job's rule is [OnDisconnect.CANCEL]. */
    DISCONNECTED,

    /** The link was closed for good (watch removed, app ends). */
    LINK_CLOSED,

    /** The caller cancelled it. */
    CANCELLED,

    /** The job's own code failed. */
    ERROR,
}

/** How a job ended. Every job ends in exactly one of these. */
sealed class JobOutcome<out T> {
    data class Done<T>(val value: T) : JobOutcome<T>()

    data class Failed(val reason: FailReason, val detail: String) : JobOutcome<Nothing>()

    val ok: Boolean get() = this is Done
}

/**
 * What a job waited for before its first turn: [jobsFirst] jobs got the link between its asking and its start, and
 * [quietMs] passed between the end of the last of them and its start (the settle of a job that [JobSpec.startsQuiet]).
 */
data class JobWait(val jobsFirst: Int, val quietMs: Long)

/** What a running job can do on its link. Only a job can reach the watch. */
interface JobScope {
    val spec: JobSpec

    /** What this job waited for before it started, for a log line; null when the link does not tell. */
    val waited: JobWait? get() = null

    /** One request or write through the link's frame sequencer. While the link is away it waits (holding nothing). */
    suspend fun exchange(handle: GetSetMode, data: ByteArray): Outcome

    /**
     * Like [exchange] without waiting: the frame goes in line now, behind this job's earlier frames. Only while this job
     * holds the link (from its own code, not while it gave the link up at a [yieldPoint]); else nothing is sent and the
     * result is a failure.
     */
    fun post(handle: GetSetMode, data: ByteArray): kotlinx.coroutines.Deferred<Outcome>

    /**
     * A block boundary of a long job: when a job of higher priority waits it runs now, then this job goes on where it was.
     * Only the write already on the air finishes first.
     */
    suspend fun yieldPoint()
}
