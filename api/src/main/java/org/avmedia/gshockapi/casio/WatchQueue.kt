package org.avmedia.gshockapi.casio

import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.avmedia.gshockapi.ble.GetSetMode
import timber.log.Timber

/** The GATT side of the queue: one write, done when Android reports it (with or without response), false when it failed. */
fun interface WatchTransport {
    suspend fun write(channel: WatchChannel, frame: ByteArray): Boolean

    /** [write] with the GATT status of a failed write, when Android gave one. */
    suspend fun writeResult(channel: WatchChannel, frame: ByteArray): WriteResult = WriteResult(write(channel, frame))
}

/** How one GATT write ended: [ok], else the GATT [status] of the failed write (null: none came, a timeout or no link). */
data class WriteResult(val ok: Boolean, val status: Int? = null) {
    companion object {
        /** The reason of a write that failed: the watch refused it ([status]), or no write result came. */
        fun reason(status: Int?): String =
            if (status != null) "The watch refused the write (GATT status $status)." else "The write to the watch failed."
    }
}

/** How one request ended. [answer] is set for a read; [status] is the GATT status of a refused write. */
class Outcome(val ok: Boolean, val reason: String? = null, val answer: ByteArray? = null, val status: Int? = null) {
    companion object {
        fun failed(reason: String) = Outcome(false, reason)
    }
}

/**
 * One queue for every read request and every write to the watch, strictly one at a time and in the order asked (the
 * watch handles one request at a time). A write is done when its write result came. A read is done when its answer came (first byte = the code, the
 * option bytes the table names equal), when an `FF` notification for its code came (that read failed), or after [CommandTable.REQUEST_TIMEOUT_MS].
 * Nothing is retried. Notifications are never consumed here: the handlers of every code, unsolicited ones included, still get all
 * of them while a request waits.
 */
class WatchQueue(
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    @Volatile var transport: WatchTransport,
    private val readTimeoutMs: Long = CommandTable.REQUEST_TIMEOUT_MS,
    /** The DW-H5600 family's answer lengths apply to this watch: its link's own model decides ([CommandTable.layoutsApply] for a test). */
    private val layouts: () -> Boolean = { CommandTable.layoutsApply() },
) {
    private class Item(val handle: GetSetMode, val data: ByteArray) {
        val done = CompletableDeferred<Outcome>()
    }

    private class Waiting(val frame: ByteArray) {
        val answer = CompletableDeferred<ByteArray>()
    }

    private val items = Channel<Item>(Channel.UNLIMITED)
    private val lock = Any()
    private var waiting: Waiting? = null

    init {
        scope.launch { for (item in items) item.done.complete(runOne(item)) }
    }

    /** Puts the frame at the end of the queue. The result completes when the request is done. */
    fun enqueue(handle: GetSetMode, data: ByteArray): Deferred<Outcome> {
        val item = Item(handle, data.copyOf())
        if (items.trySend(item).isFailure) item.done.complete(Outcome.failed("queue closed"))
        return item.done
    }

    /** Fails everything that waits (a link that is gone). */
    fun clear(reason: String) {
        synchronized(lock) { waiting?.answer?.complete(byteArrayOf(0xFF.toByte())) }
        while (true) {
            val item = items.tryReceive().getOrNull() ?: break
            item.done.complete(Outcome.failed(reason))
        }
    }

    /**
     * The link is gone for good: what waits fails and the frame loop ends. Without it the loop waited for ever on the
     * link registry's shared scope and kept the whole closed link (one per released connection).
     */
    fun close(reason: String) {
        items.close()
        clear(reason)
    }

    /** A notification came in on [characteristic]. Only the all-features characteristic can answer a read. */
    fun onNotification(characteristic: UUID, bytes: ByteArray) {
        if (characteristic != CasioConstants.CASIO_ALL_FEATURES_CHARACTERISTIC_UUID || bytes.isEmpty()) return
        val w = synchronized(lock) { waiting } ?: return
        // Every notification that arrives while a read waits is kept in connection.log (first bytes), FF answers included.
        ConnectionKeepAlive.log("read 0x%02X waits, rx %s".format(w.frame[0].toInt() and 0xFF, bytes.take(32).joinToString(" ") { "%02X".format(it) }))
        // An `FF` that names another code is a late refusal of an earlier read, not this one's.
        val refused = bytes[0] == 0xFF.toByte() &&
            org.avmedia.gshockapi.io.LinkRawSettings.refuses(bytes.map { it.toInt() and 0xFF }.toIntArray(), w.frame[0].toInt() and 0xFF)
        if (refused || CommandTable.matches(w.frame, bytes) || (layouts() && CommandTable.endsUnanswered(w.frame, bytes))) w.answer.complete(bytes)
    }

    private suspend fun runOne(item: Item): Outcome =
        try {
            when (val verdict = CommandTable.check(item.handle, item.data)) {
                is Verdict.Reject -> {
                    Timber.w("Watch request refused: ${verdict.reason}")
                    Outcome.failed(verdict.reason)
                }
                is Verdict.Send -> send(WatchChannel.of(item.handle), verdict).also {
                    if (!it.ok) logFailure(WatchChannel.of(item.handle), item.data[0].toInt() and 0xFF, it.reason)
                }
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            Timber.e(t, "Watch request failed")
            Outcome.failed(t.message ?: "error")
        }

    private val unsupportedLogged = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()

    /** A refusal with status 81 means this watch does not have that code: one quiet line per code, not one per ask. */
    private fun logFailure(channel: WatchChannel, code: Int, reason: String?) {
        // A notification text's first byte is not a code (a failed text was logged as "request 20 failed").
        if (channel == WatchChannel.NOTIFICATION) {
            ConnectionKeepAlive.log("notification write failed: $reason")
            return
        }
        if (reason != null && reason.endsWith("(status 81).")) {
            if (unsupportedLogged.add(code)) ConnectionKeepAlive.log("0x%02X is not supported by this watch (FF 81)".format(code))
            return
        }
        ConnectionKeepAlive.log("request %02X failed: %s".format(code, reason))
    }

    private suspend fun send(channel: WatchChannel, verdict: Verdict.Send): Outcome {
        if (channel != WatchChannel.READ_REQUEST) {
            val r = transport.writeResult(channel, verdict.frame)
            return if (r.ok) Outcome(true) else Outcome(false, WriteResult.reason(r.status), status = r.status)
        }

        val w = Waiting(verdict.frame)
        synchronized(lock) { waiting = w }
        try {
            val sent = transport.writeResult(channel, verdict.frame)
            if (!sent.ok) return Outcome(false, "The read request could not be sent" + (sent.status?.let { " (GATT status $it)." } ?: "."), status = sent.status)
            val limit = verdict.spec?.timeoutMs ?: readTimeoutMs
            val answer = withTimeoutOrNull(minOf(limit, readTimeoutMs)) { w.answer.await() }
                ?: return Outcome.failed("The watch did not answer within ${readTimeoutMs / 1000} s.")
            if (answer[0] == 0xFF.toByte()) {
                val status = answer.getOrNull(1)?.let { "%02X".format(it) } ?: "none"
                return Outcome.failed("The watch refused the read (status $status).")
            }
            if (layouts() && CommandTable.endsUnanswered(verdict.frame, answer)) return Outcome(false, "The watch has no value in this slot (its answer names none).", answer)
            if (!CommandTable.longEnough(verdict.frame, answer, layouts())) return Outcome(false, "The answer is shorter than the layout needs.", answer)
            return Outcome(true, null, answer)
        } finally {
            synchronized(lock) { waiting = null }
        }
    }
}
