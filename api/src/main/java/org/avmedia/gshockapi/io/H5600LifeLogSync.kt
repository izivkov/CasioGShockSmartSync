package org.avmedia.gshockapi.io

/** Channel a DW-H5600 notification arrived on. The watch does not report it; it is inferred from the bytes. */
enum class H5600Channel(val key: Int) {
    DRSP(0x100),
    CONVOY(0x101),
    STATUS(0x102),
}

/** A write the transfer must perform, and how long to wait before performing it. */
data class H5600Write(
    val channel: H5600Channel,
    val data: ByteArray,
    val delayMs: Long = 0L,
    /** Sent only once the write before it has its write result (the block ack after the echo of `07 2E`). */
    val afterWritten: Boolean = false,
)

/**
 * How a LifeLog transfer ends when the watch sends END (`04 2E`). [CLOSE]: no echo; the job runs the close sequence
 * (kind-4 query, its reply, the long interval, its reply). [ECHO]: END is echoed, as up to 0.1.208.
 */
enum class LifeLogEnding { ECHO, CLOSE }

/** What an attempt that ended without END (not ready, stalled, timed out) sends the watch. */
enum class FailedAttemptEnd {
    /** Nothing: the next attempt (or read) starts on the same link, as up to 0.1.208. */
    NOTHING,

    /** The abort (convoy `03 01`, DRSP `03 2E`) and the close sequence. */
    ABORT_AND_CLOSE,
}

/**
 * Pure core of the DW-H5600 LifeLog transfer: given a message, decide which writes follow.
 *
 * No I/O, so the sequence can be unit-tested against recorded traffic. Captured from the official
 * app and reproduced against the watch on 2026-11-16:
 * poll until ready, two setup writes, echo the first 9-byte reply to 0x06, start on the second,
 * then echo each index announcement (`00 2E`) and each block end (`07 2E`); the block ack (convoy `07` and 14 zeros)
 * follows the echo of the block end once that write went out. The bulk fragments (`05`) get no answer. END (`04 2E`) is
 * echoed only with [LifeLogEnding.ECHO]; with [LifeLogEnding.CLOSE] the reader runs the close sequence instead.
 */
class H5600LifeLogSync(val ending: LifeLogEnding = ENDING) {
    private enum class Phase { IDLE, POLLING, SETUP, SETUP_WAIT, TRANSFER, DONE, REFUSED }

    private var phase = Phase.IDLE
    private var sentSecondSetupWrite = false
    private var sixEchoCount = 0

    /** The watch's END frame, once it came (the fallback of the close sequence echoes it). */
    var endFrame: ByteArray? = null
        private set

    /**
     * The reason byte of a poll answer that refuses the read (1: battery low, 2: too cold), as the workout start ends on
     * them; null while not refused. A refused read sends nothing more.
     */
    var refusedReason: Int? = null
        private set

    val isFinished: Boolean
        get() = phase == Phase.DONE

    /** True until the watch reports ready. Only then does the transfer send setup and data. */
    val isPolling: Boolean
        get() = phase == Phase.POLLING

    /** True from the second START until the watch's END: the data blocks come now. */
    val isTransferring: Boolean
        get() = phase == Phase.TRANSFER

    fun start(): List<H5600Write> {
        phase = Phase.POLLING
        return listOf(poll())
    }

    fun onMessage(
        channel: H5600Channel,
        data: ByteArray,
    ): List<H5600Write> =
        when (channel) {
            H5600Channel.CONVOY -> onConvoy(data)
            H5600Channel.DRSP -> onDrsp(data)
            H5600Channel.STATUS -> emptyList()
        }

    private fun onConvoy(data: ByteArray): List<H5600Write> =
        when (phase) {
            Phase.POLLING ->
                if (data.contentEquals(READY)) {
                    phase = Phase.SETUP
                    listOf(convoy(SETUP_FIRST))
                } else if (notReadyReason(data).let { it == REASON_BATTERY_LOW || it == REASON_TOO_COLD }) {
                    refusedReason = notReadyReason(data)
                    phase = Phase.REFUSED
                    emptyList()
                } else {
                    // busy: the official app waits about 3.5 s before polling again
                    // (reason 4 while the watch finishes a time exchange, 7 in preparation)
                    listOf(poll(delayMs = BUSY_RETRY_MS))
                }

            Phase.SETUP ->
                if (data.startsWith(0x04, 0x00)) {
                    if (!sentSecondSetupWrite) {
                        sentSecondSetupWrite = true
                        listOf(convoy(SETUP_SECOND))
                    } else {
                        phase = Phase.SETUP_WAIT
                        listOf(convoy(SETUP_THIRD))
                    }
                } else {
                    emptyList()
                }

            Phase.SETUP_WAIT ->
                if (data.size == NINE_BYTES && data[0] == 0x06.toByte()) {
                    // The second byte of this reply varies between sessions. Echo the first reply,
                    // then start the transfer on the second.
                    sixEchoCount++
                    if (sixEchoCount == 1) {
                        listOf(convoy(data))
                    } else {
                        phase = Phase.TRANSFER
                        listOf(H5600Write(H5600Channel.DRSP, START))
                    }
                } else {
                    emptyList()
                }

            // The bulk fragments get no answer: the block is acknowledged after its end (`07 2E`), see [onDrsp].
            Phase.TRANSFER -> emptyList()

            Phase.IDLE, Phase.DONE, Phase.REFUSED -> emptyList()
        }

    private fun onDrsp(data: ByteArray): List<H5600Write> {
        if (phase != Phase.TRANSFER) return emptyList()
        return when {
            data.startsWith(0x00, 0x2E) -> listOf(H5600Write(H5600Channel.DRSP, data.copyOf()))

            // The block end: echoed, and the block ack only after that write went out (before 0.1.209 the ack went
            // with every fragment, ahead of the watch's block end).
            data.startsWith(0x07, 0x2E) -> listOf(H5600Write(H5600Channel.DRSP, data.copyOf()), blockAck(afterWritten = true))

            data.startsWith(0x04, 0x2E) -> {
                phase = Phase.DONE
                endFrame = data.copyOf()
                // ECHO: END goes back, as up to 0.1.208 (field logs: the watch then sent convoy `03 01` and dropped the
                // link about 55 s later). CLOSE: nothing here; the reader runs the close sequence.
                if (ending == LifeLogEnding.ECHO) listOf(endEcho()!!) else emptyList()
            }

            else -> emptyList()
        }
    }

    /** The END echo, once END came (the ECHO ending, and the fallback of the close sequence). */
    fun endEcho(): H5600Write? = endFrame?.let { H5600Write(H5600Channel.DRSP, it.copyOf()) }

    companion object {
        /**
         * How this build ends a transfer: the one switch for a field A/B. [LifeLogEnding.ECHO] again from 0.1.213: with
         * the close sequence (0.1.210 to 0.1.212) no second read on the same link got data (17 of 17 attempts: handshake
         * ok, 0 packets), and the watch still hung up about a minute after each read. With the END echo (up to 0.1.208)
         * a second read on the same link worked (10 of 10 retries after a stall, a read 43 s after another).
         */
        val ENDING: LifeLogEnding = LifeLogEnding.ECHO

        /**
         * How an attempt without END ends. [LifeLogEnding.ECHO]: nothing is sent (as up to 0.1.208; the retry on the same
         * link recovered). [LifeLogEnding.CLOSE]: nothing while another attempt follows, the abort and the close sequence
         * after the last one.
         */
        fun failedAttemptEnd(ending: LifeLogEnding, retryFollows: Boolean): FailedAttemptEnd =
            if (ending == LifeLogEnding.ECHO || retryFollows) FailedAttemptEnd.NOTHING else FailedAttemptEnd.ABORT_AND_CLOSE

        /** The block ack on convoy: `07` and 14 zero bytes. */
        fun blockAck(afterWritten: Boolean = false) = H5600Write(H5600Channel.CONVOY, ACK_BLOCK.copyOf(), afterWritten = afterWritten)

        /**
         * The close sequence on convoy: the kind-4 query, then (after its reply) the watch's long interval. The reader asks
         * [TransferEndLink] for the interval frame; this is its default.
         */
        val CLOSE_QUERY: ByteArray get() = SETUP_FIRST.copyOf()
        val CLOSE_INTERVAL: ByteArray get() = LinkIdleShape.DEFAULT.frame()

        /** The abort before the close sequence: convoy `03 01` (abnormal end), then DRSP `03 2E`. */
        val ABORT_CONVOY: ByteArray get() = bytesOf(0x03, 0x01)
        val ABORT_DRSP: ByteArray get() = bytesOf(0x03, 0x2E)

        /** Setup requests, in the order the official app sends them. Each one is answered on STATUS. */
        val SETUP_COMMANDS: List<Int> = listOf(0x23, 0x10, 0x11, 0x3B, 0x3A, 0x26, 0x28, 0x20, 0x2F, 0x43, 0x13, 0x45)

        /** Replies the official app writes back unchanged to STATUS. */
        val ECHO_REPLY_COMMANDS: Set<Int> = setOf(0x11, 0x3B, 0x3A, 0x2F, 0x13, 0x45)

        private const val BUSY_RETRY_MS = 1_000L
        const val REASON_BATTERY_LOW = 1
        const val REASON_TOO_COLD = 2

        /** The reason byte of a not-ready poll answer (`00 <state> <reason>`), or null for another frame. Pure. */
        fun notReadyReason(data: ByteArray): Int? =
            if (data.size >= 3 && data[0] == 0.toByte() && !data.contentEquals(READY)) data[2].toInt() and 0xFF else null

        /** What a reason byte of a poll answer means. Pure. */
        fun reasonText(reason: Int): String =
            when (reason) {
                REASON_BATTERY_LOW -> "battery low"
                REASON_TOO_COLD -> "too cold"
                7 -> "in preparation"
                else -> "busy"
            }
        private const val NINE_BYTES = 9
        private const val BULK_PREFIX: Byte = 0x05

        private val READY = byteArrayOf(0x00, 0x00, 0x00)
        private val SETUP_FIRST = ByteArray(10).also { it[0] = 0x04 }
        private val SETUP_SECOND = bytesOf(0x04, 0x01, 0x18, 0x00, 0x18, 0x00, 0x00, 0x00, 0xDC, 0x05)
        private val SETUP_THIRD = ByteArray(14).also { it[0] = 0x06 }
        private val ACK_BLOCK = ByteArray(15).also { it[0] = 0x07 }
        /** START on DRSP. Written before the first poll and again after the second setup reply. */
        val START = bytesOf(0x00, 0x2E, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF)

        /** Which channel a notification came from, judged from its bytes. */
        fun channelOf(data: ByteArray): H5600Channel =
            when {
                data.startsWith(0x00, 0x2E) || data.startsWith(0x07, 0x2E) || data.startsWith(0x04, 0x2E) ->
                    H5600Channel.DRSP

                data.firstOrNull() == BULK_PREFIX -> H5600Channel.CONVOY
                data.contentEquals(READY) -> H5600Channel.CONVOY
                data.startsWith(0x00, 0x01) -> H5600Channel.CONVOY
                data.startsWith(0x04, 0x00) -> H5600Channel.CONVOY
                // The reply to the close sequence's interval write, and the watch's own convoy `07` after a block ack.
                data.startsWith(0x04, 0x01) -> H5600Channel.CONVOY
                data.firstOrNull() == 0x07.toByte() -> H5600Channel.CONVOY
                data.size == NINE_BYTES && data[0] == 0x06.toByte() -> H5600Channel.CONVOY
                else -> H5600Channel.STATUS
            }

        private fun poll(delayMs: Long = 0L) = H5600Write(H5600Channel.CONVOY, READY.copyOf(), delayMs)

        private fun convoy(data: ByteArray) = H5600Write(H5600Channel.CONVOY, data.copyOf())

        private fun bytesOf(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

        private fun ByteArray.startsWith(vararg prefix: Int): Boolean =
            size >= prefix.size && prefix.indices.all { this[it] == prefix[it].toByte() }
    }
}

/**
 * The not-ready poll answers of one read: each reason byte is logged once per read (the watch can repeat an answer about
 * every 60 ms). Pure.
 */
class NotReadyAnswers {
    private val seen = mutableSetOf<Int>()

    /** The log line for [data], or null when it is no not-ready answer or its reason was logged in this read. */
    fun line(data: ByteArray): String? {
        val reason = H5600LifeLogSync.notReadyReason(data) ?: return null
        if (!seen.add(reason)) return null
        val hex = data.joinToString(" ") { "%02x".format(it.toInt() and 0xFF) }
        return "LifeLog poll: not ready, answer $hex (reason $reason: ${H5600LifeLogSync.reasonText(reason)})"
    }
}
