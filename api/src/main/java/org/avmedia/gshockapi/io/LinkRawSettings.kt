package org.avmedia.gshockapi.io

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.avmedia.gshockapi.casio.ConnectionKeepAlive
import kotlinx.coroutines.withTimeoutOrNull
import org.avmedia.gshockapi.ble.GetSetMode
import org.avmedia.gshockapi.link.JobOutcome
import org.avmedia.gshockapi.link.WatchLink
import org.avmedia.gshockapi.protocols.AnalogueProtocol
import org.avmedia.gshockapi.protocols.WatchProtocol
import org.avmedia.gshockapi.utils.Utils
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap

/** "42 05 3D …" */
internal fun IntArray.toHex(): String = joinToString(" ") { "%02X".format(it) }

/** The wire as a settings reader needs it. The real one writes through its link; a fake in the unit tests. */
interface SettingLink {
    /** A read request: one byte (the code), or several (for example `54 00 01 40 00`). */
    fun sendRequest(bytes: ByteArray)

    /**
     * [sendRequest] that tells how it went: [onSent] is asked right before the request goes out (false: nobody waits any
     * more, nothing is sent). Null once it went out, else why it was refused or could not be sent.
     */
    suspend fun sendRequestChecked(bytes: ByteArray, onSent: () -> Boolean): String? {
        if (onSent()) sendRequest(bytes)
        return null
    }

    /** A full packet, not waited for. */
    fun sendPacket(packet: IntArray)

    /** A full packet; true when the watch confirmed the write. */
    suspend fun sendChecked(bytes: ByteArray): Boolean

    /** [sendChecked] with the GATT status of a refused write, when one came. */
    suspend fun sendWrite(bytes: ByteArray): org.avmedia.gshockapi.casio.WriteResult = org.avmedia.gshockapi.casio.WriteResult(sendChecked(bytes))
}

/** The wire of one link: each request and packet is a command job on that link. */
internal class LinkSettingWire(private val link: WatchLink) : SettingLink {
    override fun sendRequest(bytes: ByteArray) {
        link.command(GetSetMode.GET, bytes.copyOf())
    }

    /** The request goes out when its job's turn comes; a refusal of the command table or a failed send is its answer. */
    override suspend fun sendRequestChecked(bytes: ByteArray, onSent: () -> Boolean): String? {
        val frame = bytes.copyOf()
        val job = link.command(GetSetMode.GET, (frame.firstOrNull()?.toInt() ?: 0) and 0xFF) {
            check(onSent()) { "the read ended before its turn" }
            frame
        }
        return when (val out = job.await()) {
            // A read that got an answer (even a short one) leaves the answer to [LinkRawSettings.offer].
            is JobOutcome.Done -> if (out.value.ok || out.value.answer != null) null else out.value.reason ?: "the request failed"
            is JobOutcome.Failed -> out.detail
        }
    }

    override fun sendPacket(packet: IntArray) {
        link.command(GetSetMode.SET, Utils.byteArrayOfIntArray(packet))
    }

    override suspend fun sendChecked(bytes: ByteArray): Boolean = sendWrite(bytes).ok

    override suspend fun sendWrite(bytes: ByteArray): org.avmedia.gshockapi.casio.WriteResult =
        when (val out = link.command(GetSetMode.SET, bytes.copyOf()).await()) {
            is JobOutcome.Done -> org.avmedia.gshockapi.casio.WriteResult(out.value.ok, out.value.status)
            is JobOutcome.Failed -> org.avmedia.gshockapi.casio.WriteResult(false).also { ConnectionKeepAlive.log("request %02X: %s".format(bytes.firstOrNull() ?: 0, out.detail)) }
        }
}

/**
 * The one reader / writer for settings packets whose first byte is the command code (DW-H5600: 0x24, 0x39, 0x3D,
 * 0x41, 0x42, 0x45, 0x4F, 0x50, 0x51, 0x2E, 0x54 and the rest of the raw table, and raw 0x13 restores).
 *
 * Read:  the request on the read-request characteristic (GetSetMode.GET, 26eb002c): the code alone, `3D 30` for 0x3D,
 *        or several bytes. The watch answers with a notification whose first byte is the code, or `FF ...` when it refuses.
 *        The link's dispatcher offers every notification to [offer] first: it takes only the answer to the request that waits
 *        and passes everything else (LifeLog, CONVOY, other codes) on, so no handler is ever replaced.
 * Write: the full packet on the all-features characteristic (GetSetMode.SET, 26eb002d); [safeWriter] reads, changes
 *        only the target bytes, writes with a write result and reads back.
 *
 * One per link: its own request in flight, its own locks, the wait for its own setup; another watch's answer never
 * completes it. One request at a time ([sendLock]). During a transfer the request is a command job that goes at the transfer's next
 * boundary.
 * [request] (retried, shared by concurrent readers of the same request) and [read] (one try, plain-words failure)
 * are the same exchange; [modifySafe] serializes read-modify-write per code, so two quick changes cannot undo each other.
 */
class LinkRawSettings internal constructor(private val watchLink: WatchLink) {
    companion object {
        private const val TRIES = 1

        /** How a checked write ended, in the log's words: confirmed, refused by the watch (its GATT status), or no write result. */
        fun writeWords(result: org.avmedia.gshockapi.casio.WriteResult): String = when {
            result.ok -> "confirmed"
            result.status != null -> "write refused (status ${result.status})"
            else -> "no write result"
        }

        /** The alarm frames (0x15, 0x16) and the cache key of their read ([LinkAlarms]). */
        private val ALARM_CODES = setOf(0x15, 0x16)
        private const val ALARMS_CACHE_KEY = "GET_ALARMS"

        /** The watch answers a settings read within 10 s. */
        const val READ_TIMEOUT_MS = 10_000L

        /** A reader of the same request within this time after an answer gets that answer, with no request of its own. */
        const val RECENT_MS = 2_000L

        /** DST, home city and world time frames: a write of one may change the others. */
        val TIED_CODES = setOf(0x1D, 0x1E, 0x1F)

        /** During one held stretch of the link (a sync) an answer is good for the rest of it, up to this long. */
        const val STRETCH_MAX_MS = 30_000L

        private const val LOG_BYTES = 32

        /** The codes the MTG family's driver reads, whose answers an MTG may wrap in a 0x28 envelope. */
        val ENVELOPED_CODES: Set<Int> = setOf(0x11, 0x13, 0x15)

        /**
         * The answer [data] to a read of [code], taken out of its 0x28 envelope by [protocol]'s own rule, the one its
         * dispatcher applies ([WatchProtocol.extractKey], [WatchProtocol.unwrapPayload]): `28 00 x code ...` or
         * `28 01 x y code ...`. Only for AnalogueProtocol (the MTG family) and [ENVELOPED_CODES]; null for anything
         * else, which is then taken as it came.
         */
        fun unwrapEnvelope(protocol: WatchProtocol, data: String, code: Int): IntArray? {
            if (protocol !== AnalogueProtocol || code !in ENVELOPED_CODES) return null
            val ints = runCatching { Utils.toIntArray(data) }.getOrNull() ?: return null
            if (ints.firstOrNull() != 0x28 || protocol.extractKey(data) != code) return null
            return runCatching { Utils.toIntArray(protocol.unwrapPayload(data, code)).toIntArray() }.getOrNull()?.takeIf { it.isNotEmpty() }
        }

        /** What a read of [code] sends: the code alone, except 0x3D, which is read as `3D 30` and never bare. */
        fun requestFor(code: Int): ByteArray = if (code == 0x3D) byteArrayOf(0x3D, 0x30) else byteArrayOf(code.toByte())

        /**
         * Whether the `FF` answer [ints] is the refusal of a read of [code]: `FF status code`, `FF code status`, or `FF status`
         * with no code (taken as the waiting read's). An `FF` that names another code is a late answer to another read.
         */
        fun refuses(ints: IntArray, code: Int): Boolean =
            ints.isNotEmpty() && ints[0] == 0xFF && (ints.size < 3 || ints[1] == code || ints[2] == code)

        /** The status of an `FF` answer: `FF status`, or `FF code status` (-1 when there is none). */
        fun failureStatus(ints: IntArray, code: Int): Int =
            when {
                ints.size >= 3 && ints[1] == code -> ints[2]
                ints.size >= 2 && ints[1] != code -> ints[1]
                else -> -1
            }
    }

    /** This link's own wire, what [link] is when no test put another in. */
    val linkWire: SettingLink = LinkSettingWire(watchLink)

    // Seams for unit tests (a fake watch); production values below.
    /** Another wire (a test's fake watch) keeps no answer of the last one. */
    @Volatile var link: SettingLink = linkWire
        set(value) {
            field = value
            forgetAnswers()
        }
    var tryTimeoutMs = 3_000L
    var retryBaseDelayMs = 0L
    var settleMs = 0L

    /** How long a read waits for its request to go out (behind other jobs) before the wait for its answer starts. */
    var queueWaitMs = 30_000L

    /** The result of [read]: the [frame] (code first), or the plain-words [failure]. */
    class Reply(val frame: ByteArray?, val failure: String?)

    private class Pending(val key: String, val code: Int, val accept: (IntArray) -> Boolean) {
        val deferred = CompletableDeferred<IntArray>()

        /** Completes when the request went out, or the read ended: the wait for the answer starts then. */
        val sent = CompletableDeferred<Unit>()

        /** True once the request went out; [generation] is the answers' generation then (a write after it makes the answer old). */
        @Volatile var wentOut = false
        @Volatile var generation = -1L
        /** The code's own write count when the request went out ([forgetWritten]): a write of that code since makes it old. */
        @Volatile var codeGeneration = -1L

        init {
            deferred.invokeOnCompletion { sent.complete(Unit) }
        }
    }

    /** An answer kept for readers of the same request that come soon after ([recent]). */
    private class Answer(val frame: IntArray, val atMs: Long, val stretch: Long, val generation: Long, val codeGeneration: Long = 0L)

    private val lock = Any()
    private var current: Pending? = null

    /** The reads asked for and not ended, by request: a reader of the same request waits for that answer ([attempt]). */
    private val asked = HashMap<String, Pending>()

    /** The last answer of each request; any write on the link, a new link or a frame of the same code drops them. */
    private val answers = HashMap<String, Answer>()

    /** Counts what made the kept answers old: a write, a new link. An answer is kept only when no write came while it was asked. */
    private var generation = 0L

    /** The clock of [recent]; a test seam. */
    @Volatile var clock: () -> Long = System::currentTimeMillis

    /** Reads sent, and reads that needed no request of their own (joined or recent), since the link was made. */
    @Volatile var sentCount = 0
        private set
    @Volatile var savedCount = 0
        private set

    /** Every kept answer is old now: a write went out, or the link is new. */
    fun forgetAnswers() {
        synchronized(lock) {
            generation++
            answers.clear()
        }
    }

    /** Per code, what made its kept answer old: a command frame of that code written. */
    private val codeGeneration = HashMap<Int, Long>()

    /**
     * A command frame of [code] went out: only the answers of that code are old (and of the codes it is tied to: the
     * DST and home city frames 1D, 1E, 1F together). Other codes' answers stay good, so a connection setup that writes
     * the time and its own frames between reads asks each setting once.
     */
    fun forgetWritten(code: Int) {
        val codes = if (code in TIED_CODES) TIED_CODES else setOf(code)
        synchronized(lock) {
            for (c in codes) codeGeneration[c] = (codeGeneration[c] ?: 0L) + 1
            if (answers.isNotEmpty()) answers.keys.removeAll { (it.take(2).toIntOrNull(16) ?: -1) in codes }
        }
    }

    private fun codeGen(code: Int): Long = codeGeneration[code] ?: 0L

    /**
     * The answer to [key] that is still good: taken within [RECENT_MS], or during the held stretch that still runs
     * ([org.avmedia.gshockapi.link.LinkSpeedHold]) and within [STRETCH_MAX_MS]; [accept] must take it.
     */
    private fun recent(key: String, accept: (IntArray) -> Boolean): IntArray? {
        val a = synchronized(lock) {
            answers[key]?.takeIf { it.generation == generation && it.codeGeneration == codeGen(key.take(2).toIntOrNull(16) ?: -1) }
        } ?: return null
        val age = clock() - a.atMs
        val good = age in 0..RECENT_MS || (age in 0..STRETCH_MAX_MS && watchLink.fast.sameStretch(a.stretch))
        return if (good && accept(a.frame)) a.frame.copyOf() else null
    }
    private val sendLock = Mutex()
    private val locks = ConcurrentHashMap<Int, Mutex>()

    private class Failure(val text: String) : IllegalStateException(text)

    private class NoAnswer(code: Int) : IllegalStateException("no answer to 0x%02X".format(code))

    /** The default check of a code read: the answer is longer than the code and, for `3D 30`, names the same sub-request. */
    private fun answersRequest(request: ByteArray, frame: IntArray): Boolean =
        frame.size > 1 && (request.size < 2 || frame[1] == (request[1].toInt() and 0xFF))

    /** Reads packet [code] from the watch; throws after [tries] unanswered or refused tries. */
    suspend fun request(code: Int, tries: Int = TRIES): IntArray {
        val request = requestFor(code)
        if (WatchQuiet.holdsNow(watchLink.key, code)) throw Failure(WatchQuiet.BUSY)
        var last: Throwable = NoAnswer(code)
        for (attempt in 0 until tries) {
            try {
                return attempt(request, tryTimeoutMs) { true }
            } catch (e: Failure) {
                last = e
            } catch (e: NoAnswer) {
                last = e
            }
            Timber.w("0x%02X read try %d failed: %s".format(code, attempt + 1, last.message))
            if (attempt < tries - 1) delay(retryBaseDelayMs * (attempt + 1))
        }
        throw last
    }

    /**
     * One settings read: sends [request], waits up to [timeoutMs] (the watch answers within 10 s) and returns the first answer that
     * begins with the code and that [accept] takes. A refusal (`FF`) names its status; nothing is retried. [fresh]: sent for this
     * call, never joined to the same request already asked for (that answer may predate a write).
     */
    suspend fun read(request: ByteArray, timeoutMs: Long = READ_TIMEOUT_MS, fresh: Boolean = false, accept: (ByteArray) -> Boolean = { true }): Reply {
        // A watch in a measurement or exercise screen is not asked ([WatchQuiet]); its 0x28 still is (it says when it ends).
        if (request.isNotEmpty() && WatchQuiet.holdsNow(watchLink.key, request[0].toInt() and 0xFF)) {
            ConnectionKeepAlive.log("read %02X not sent: ${WatchQuiet.BUSY}".format(request[0].toInt() and 0xFF))
            return Reply(null, WatchQuiet.BUSY)
        }
        return try {
            val frame = attempt(request, timeoutMs, join = !fresh) { it.size > 1 && accept(Utils.byteArrayOfIntArray(it)) }
            Reply(Utils.byteArrayOfIntArray(frame), null)
        } catch (e: Failure) {
            Reply(null, e.text)
        } catch (e: NoAnswer) {
            Reply(null, "The watch did not answer within ${timeoutMs / 1000} s.")
        }
    }

    /**
     * The answer to the default request of [code] as frame bytes (code first), or null; [read] says why. [fresh]: the
     * request is sent for this call and never joins one already asked for (which may predate a write); every write's
     * read and read-back are fresh.
     */
    suspend fun readFrame(code: Int, fresh: Boolean = false): ByteArray? {
        val request = requestFor(code)
        return read(request, READ_TIMEOUT_MS, fresh) { answersRequest(request, it.map { b -> b.toInt() and 0xFF }.toIntArray()) }.frame
    }

    private suspend fun attempt(request: ByteArray, timeoutMs: Long, join: Boolean = true, accept: (IntArray) -> Boolean): IntArray {
        val code = request[0].toInt() and 0xFF
        val key = request.joinToString("") { "%02X".format(it) }
        // A reader of the same request takes an answer that just came, or waits for the one already asked for, sent or
        // still in the queue (never a fresh read: a write starts from its own).
        if (join) joined(key, code, timeoutMs, accept)?.let { return it }
        val pending = Pending(key, code, accept)
        synchronized(lock) { if (asked[key]?.deferred?.isActive != true) asked[key] = pending }
        try {
            return watchLink.fast.hold("settings read") { exchange(request, key, code, timeoutMs, join, pending) }
        } finally {
            // Readers that joined a read that ended without its request going out make their own.
            if (pending.deferred.isActive) pending.deferred.completeExceptionally(NoAnswer(code))
            synchronized(lock) { if (asked[key] === pending) asked.remove(key) }
        }
    }

    private suspend fun exchange(request: ByteArray, key: String, code: Int, timeoutMs: Long, join: Boolean, pending: Pending): IntArray {
        watchLink.connection.setup.awaitIdle()
        return sendLock.withLock {
            // The same request may have been answered while this one waited for its turn.
            val before = if (join) recent(key, pending.accept) else null
            if (before != null) {
                saved(code, "answered just before")
                pending.deferred.complete(before)
                before
            } else {
                try {
                    send(request, code, timeoutMs, pending)
                } catch (e: Failure) {
                    // Sent but not answered (the link ended under it, a refusal): the sync's line counts it as failed, not as a read.
                    if (pending.wentOut) watchLink.fast.onReadFailed()
                    throw e
                } catch (e: NoAnswer) {
                    if (pending.wentOut) watchLink.fast.onReadFailed()
                    throw e
                }
            }
        }
    }

    private suspend fun send(request: ByteArray, code: Int, timeoutMs: Long, pending: Pending): IntArray {
        synchronized(lock) { current = pending }
        try {
            ConnectionKeepAlive.log("read tx " + request.toHex() + " (waits up to ${timeoutMs / 1000} s)")
            return coroutineScope {
                // A request the command table refuses, or that could not be sent, ends the read at once.
                val sender = launch {
                    val failure = link.sendRequestChecked(request) { pending.deferred.isActive.also { if (it) wentOut(pending) } }
                    if (failure != null && pending.deferred.completeExceptionally(Failure(failure))) {
                        ConnectionKeepAlive.log("read 0x%02X failed: %s".format(code, failure))
                    }
                }
                try { await(pending, timeoutMs, code) } finally { sender.cancel() }
            }
        } finally {
            synchronized(lock) { if (current === pending) current = null }
        }
    }

    private fun wentOut(pending: Pending) {
        synchronized(lock) { pending.generation = generation; pending.codeGeneration = codeGen(pending.code) }
        pending.wentOut = true
        sentCount++
        watchLink.fast.onRead()
        pending.sent.complete(Unit)
    }

    /** The answer for a reader that joins: a recent one, or the one of the same request already asked for; null: read it. */
    private suspend fun joined(key: String, code: Int, timeoutMs: Long, accept: (IntArray) -> Boolean): IntArray? {
        recent(key, accept)?.let { saved(code, "answered just before"); return it }
        val other = synchronized(lock) { asked[key]?.takeIf { it.deferred.isActive } ?: current?.takeIf { it.key == key && it.deferred.isActive } } ?: return null
        val frame = try {
            // A joiner's own time limit ends only its own wait: the read it joined goes on for its owner.
            await(other, timeoutMs, code, owner = false)
        } catch (e: NoAnswer) {
            // That read never went out (it ended in the queue): this one asks for itself.
            if (!other.wentOut) return null
            throw e
        }
        if (!accept(frame)) return null
        saved(code, "joined the same request")
        return frame
    }

    private fun saved(code: Int, how: String) {
        savedCount++
        watchLink.fast.onSaved()
        ConnectionKeepAlive.log("read 0x%02X: %s, no request of its own".format(code, how))
    }

    private suspend fun await(pending: Pending, timeoutMs: Long, code: Int, owner: Boolean = true): IntArray {
        if (withTimeoutOrNull(queueWaitMs) { pending.sent.await() } == null) {
            ConnectionKeepAlive.log("read 0x%02X: not sent within %d s".format(code, queueWaitMs / 1000))
            if (owner) pending.deferred.completeExceptionally(NoAnswer(code))
            throw NoAnswer(code)
        }
        val reply = withTimeoutOrNull(timeoutMs) { pending.deferred.await() }
        if (reply != null) return reply
        ConnectionKeepAlive.log("read 0x%02X: no answer within %d ms".format(code, timeoutMs) + if (owner) "" else " (a joined read; its owner waits on)")
        // readers that joined it retry on their own
        if (owner) pending.deferred.completeExceptionally(NoAnswer(code))
        throw NoAnswer(code)
    }

    private fun ByteArray.toHex() = joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }

    /**
     * Called by this link's [org.avmedia.gshockapi.casio.LinkDispatcher] for every notification before anything else.
     * Takes the answer to the request that waits (first byte = its code), or an `FF` refusal of its code ([refuses]);
     * returns false for everything else, which then goes to the library as usual.
     */
    fun offer(data: String): Boolean {
        val pending = synchronized(lock) { current }
        val wire = runCatching { Utils.toIntArray(data).toIntArray() }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return false
        if (pending == null || (wire[0] != pending.code && wire[0] != 0x28 && wire[0] != 0xFF)) {
            // A frame the watch sent by itself, of a code an answer was kept for: that answer may be old now.
            forgetCode(wire[0])
            if (pending == null) return false
        }
        // The read's own request has not gone out yet (it waits for its turn behind another job): an answer now is that
        // job's (a LifeLog setup's GET 43, a time read's 1D), never this read's.
        if (!pending.wentOut) {
            if (wire[0] == pending.code) forgetCode(wire[0])
            return false
        }
        val ints = unwrapEnvelope(watchLink.watchInfo.info.protocol, data, pending.code)
            ?.also { ConnectionKeepAlive.log("read 0x%02X: 0x28 envelope unwrapped by the AnalogueProtocol rule".format(pending.code)) }
            ?: wire
        if (ints[0] != pending.code && !refuses(ints, pending.code)) return false
        // Every answer that arrives while a read waits is logged (first bytes only), so a refused or lost answer can be seen.
        ConnectionKeepAlive.log("read 0x%02X rx %s".format(pending.code, ints.take(LOG_BYTES).toIntArray().toHex()))
        Timber.i("RawSettingIO received: ${ints.toHex()}")
        if (ints[0] == 0xFF) {
            val status = failureStatus(ints, pending.code)
            pending.deferred.completeExceptionally(
                Failure(if (status < 0) "watch refused: no status" else "watch refused: status %02X".format(status)),
            )
        } else if (pending.accept(ints)) {
            // Kept for readers of the same request soon after, unless a write went out while it was asked.
            synchronized(lock) {
                if (pending.wentOut && pending.generation == generation && pending.codeGeneration == codeGen(pending.code)) {
                    answers[pending.key] = Answer(ints.copyOf(), clock(), watchLink.fast.stretch, generation, pending.codeGeneration)
                }
            }
            pending.deferred.complete(ints)
            WatchDataTap.setting(watchLink.watchInfo.name, ints, watchLink.key)
        }
        // The connection setup and the button info wait for these codes too: the frame goes on to them as well.
        return !(ints[0] != 0xFF && ints[0] in org.avmedia.gshockapi.casio.ConnectionSetup.WATCHED_CODES)
    }

    private fun forgetCode(code: Int) {
        synchronized(lock) {
            if (answers.isEmpty()) return
            answers.keys.removeAll { (it.take(2).toIntOrNull(16) ?: -1) == code }
        }
    }

    /** Handler registered in WatchProtocol.dataReceivedHandlers for the codes upstream reads; answers are taken by [offer]. */
    fun onReceived(data: String) {
        Timber.d("RawSettingIO: unsolicited answer ignored: $data")
    }

    /**
     * Read, change only [touched] bytes, write (the write result must be OK), read back and compare, serialized per code.
     * [change] gets a fresh copy of the frame and returns the frame to write, or null (refused) / an equal frame (no write).
     * [matches] decides the read-back (default: the whole frame equals the one written).
     */
    suspend fun modifySafe(
        code: Int,
        touched: Set<Int>,
        matches: (back: ByteArray, expected: ByteArray) -> Boolean = { back, expected -> back.contentEquals(expected) },
        change: (ByteArray) -> ByteArray?,
    ): SettingWriteResult = withLock(code) { safeWriter().update(code, touched, matches = matches) { change(it.copyOf()) } }

    /** [modifySafe] for a frame the watch answers differently from the one written ([expectedBack]), compared by [matches]. */
    suspend fun modifySafe(
        code: Int,
        touched: Set<Int>,
        expectedBack: (before: ByteArray, written: ByteArray) -> ByteArray,
        matches: (back: ByteArray, expected: ByteArray) -> Boolean,
        change: (ByteArray) -> ByteArray?,
    ): SettingWriteResult = withLock(code) { safeWriter().update(code, touched, expectedBack, matches) { change(it.copyOf()) } }

    /** The checked writer every setting write goes through: [read] defaults to a fresh [readFrame]. */
    fun safeWriter(read: suspend (Int) -> ByteArray? = { readFrame(it, fresh = true) }): SafeSettingWrite =
        SafeSettingWrite(
            read = read,
            write = { frame ->
                val result = writeChecked(frame)
                // The alarms' own read keeps its answer: a slot written here makes it stale (the next read asks the watch).
                if (((frame.firstOrNull()?.toInt() ?: 0) and 0xFF) in ALARM_CODES) watchLink.cache.remove(ALARMS_CACHE_KEY)
                if (!result.ok) throw WriteNotConfirmed(writeWords(result), result.status)
            },
            settle = { delay(settleMs) },
        )

    /** Runs [block] holding the per-code lock of [modifySafe] (for packets read through another IO). */
    suspend fun <T> withLock(code: Int, block: suspend () -> T): T = locks.getOrPut(code) { Mutex() }.withLock { block() }

    /**
     * Writes a full packet (first byte = code) and waits for its write result; the log line says confirmed, write
     * refused (with the GATT status) or no write result.
     */
    suspend fun writeChecked(frame: ByteArray): org.avmedia.gshockapi.casio.WriteResult {
        Timber.i("RawSettingIO write: ${frame.toHex()}")
        frame.firstOrNull()?.let { forgetWritten(it.toInt() and 0xFF) }
        val result = link.sendWrite(frame)
        ConnectionKeepAlive.log("write 0x%02X tx %s: %s".format(frame[0].toInt() and 0xFF, frame.toHex(), writeWords(result)))
        return result
    }

    /** Writes a full packet (first byte = code) to the watch, not waited for. */
    fun write(packet: IntArray) {
        Timber.i("RawSettingIO write: ${packet.toHex()}")
        packet.firstOrNull()?.let { forgetWritten(it) }
        link.sendPacket(packet)
    }
}
