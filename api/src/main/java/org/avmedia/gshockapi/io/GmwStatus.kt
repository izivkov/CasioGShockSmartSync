package org.avmedia.gshockapi.io

import android.os.Build
import androidx.annotation.RequiresApi
import java.util.UUID
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import org.avmedia.gshockapi.ble.GetSetMode
import org.avmedia.gshockapi.casio.CasioConstants
import org.avmedia.gshockapi.casio.ConnectionKeepAlive
import org.avmedia.gshockapi.driver.DataFile
import org.avmedia.gshockapi.driver.Drivers
import org.avmedia.gshockapi.driver.GmwDriver
import org.avmedia.gshockapi.link.JobOutcome
import org.avmedia.gshockapi.link.WatchLink

/**
 * The GMW-B5000 family (the models of `gmw.json`, not the GMW-BZ5000's own file): the frames of its watch status
 * transfer and the bytes of its other answers that today's code does not read. Pure, no I/O.
 */
object GmwFrames {
    /** The watch status transfer's start, on the data request characteristic (0023). */
    val STATUS_START: ByteArray = byteArrayOf(0x00, 0x05, 0xAB.toByte(), 0x00, 0x00)

    /** Its end, after the answer came. */
    val STATUS_END: ByteArray = byteArrayOf(0x04, 0x05, 0xAB.toByte(), 0x00, 0x00)

    /** The length of the answer (0024) on the B5000 family. */
    const val STATUS_LENGTH = 171

    private const val BATTERY_INDEX = 7
    private const val BARS_BASE = 0x10
    private const val BARS = 5

    /** The battery bars 1..5 of a status answer (byte 7, 0x10..0x14); null when the answer has none of these. */
    fun batteryBars(reply: ByteArray): Int? {
        val b = reply.getOrNull(BATTERY_INDEX)?.toInt()?.and(0xFF) ?: return null
        return (b - BARS_BASE + 1).takeIf { it in 1..BARS }
    }

    /** Bars 1..5 as the percent the app keeps: 20, 40, 60, 80, 100. */
    fun percentOf(bars: Int): Int = bars.coerceIn(1, BARS) * 100 / BARS

    private fun bcd(b: Byte): Int? {
        val v = b.toInt() and 0xFF
        val hi = v shr 4
        val lo = v and 0x0F
        return if (hi > 9 || lo > 9) null else hi * 10 + lo
    }

    /** The BCD time stamp of a status answer (bytes 0..4: year, month, day, hour, minute) as "2026-12-02 07:15"; null when not BCD. */
    fun timestamp(reply: ByteArray): String? {
        if (reply.size < 5) return null
        val v = (0 until 5).map { bcd(reply[it]) ?: return null }
        if (v[1] !in 1..12 || v[2] !in 1..31 || v[3] > 23 || v[4] > 59) return null
        return "20%02d-%02d-%02d %02d:%02d".format(v[0], v[1], v[2], v[3], v[4])
    }

    /** The countdown timer's state in its `18` answer (byte 7); null in a shorter answer or another value. */
    fun timerStatus(frame: ByteArray): TimerStatus? {
        if (frame.firstOrNull()?.toInt()?.and(0xFF) != 0x18) return null
        val v = frame.getOrNull(7)?.toInt()?.and(0xFF) ?: return null
        return TimerStatus.entries.firstOrNull { it.code == v }
    }

    /** The firmware version in the `20` answer (bytes 3 and 4, major.minor); null in a shorter answer. */
    fun firmware(frame: ByteArray): String? {
        if (frame.size < 5 || frame[0].toInt() and 0xFF != 0x20) return null
        return "%d.%d".format(frame[3].toInt() and 0xFF, frame[4].toInt() and 0xFF)
    }

    /** The connection time-out in minutes in the `11` answer (byte 14); null in a shorter answer or a zero. */
    fun connectionTimeoutMinutes(frame: ByteArray): Int? {
        if (frame.size < 15 || frame[0].toInt() and 0xFF != 0x11) return null
        return (frame[14].toInt() and 0xFF).takeIf { it > 0 }
    }

    /** DST bits of a `1D` state byte that the time sync sets: bit 0 on, bit 1 auto. Every other bit is the watch's. */
    const val DST_BITS = 0x03

    /** The `1D` frame [dstState] with its byte 3 set to [dst] in [DST_BITS] only; the other bits stay as the watch has them. */
    fun setDstKeepingBits(dstState: String, dst: Int): String {
        val ints = org.avmedia.gshockapi.utils.Utils.toIntArray(dstState)
        ints[3] = (ints[3] and DST_BITS.inv()) or (dst and DST_BITS)
        return org.avmedia.gshockapi.utils.Utils.fromByteArrayToHexStrWithSpaces(org.avmedia.gshockapi.utils.Utils.byteArrayOfIntArray(ints.toIntArray()))
    }

    /** The clock edit session around world city and home edits (`21 00 01` before, `21 01 01` after). */
    val SESSION_BEGIN: ByteArray = byteArrayOf(0x21, 0x00, 0x01)
    val SESSION_END: ByteArray = byteArrayOf(0x21, 0x01, 0x01)

    fun hex(b: ByteArray?, max: Int = Int.MAX_VALUE): String =
        b?.take(max)?.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }?.let { if (b.size > max) "$it ..." else it } ?: "none"
}

/** The countdown timer's state, `18` byte 7. */
enum class TimerStatus(val code: Int) { IDLE(0), RUNNING(1), PAUSED(2) }

/** Which watches are of the GMW-B5000 family here. */
@RequiresApi(Build.VERSION_CODES.O)
object GmwB5000 {
    /** The family file's id: the GMW-BZ5000 has its own file and keeps today's code. */
    const val FILE_ID = "gmw"

    /**
     * Off: the time sync writes the DST and city values as today. On: they are wrapped in `21 00 01` .. `21 01 01`, a
     * session around the clock edits (not yet confirmed on a watch).
     */
    @Volatile var clockEditSession: Boolean = false

    /** The model names of the family file itself (a model file that extends it, as the GMW-BZ5000's, is not one of them). */
    private val models: Set<String> by lazy {
        runCatching {
            val text = requireNotNull(GmwB5000::class.java.classLoader?.getResourceAsStream(Drivers.GMW_FILE)).bufferedReader().use { it.readText() }
            DataFile.load(text).getOrThrow().also { check(it.id == FILE_ID) }.models.map { it.name }.toSet()
        }.getOrDefault(emptySet())
    }

    fun matches(advertisedName: String): Boolean =
        advertisedName.isNotBlank() && DataFile.modelName(advertisedName) in models &&
            runCatching { Drivers.driverFor(advertisedName) is GmwDriver }.getOrDefault(false)

    /** The model name as the log names it ("GMW-B5000"). */
    fun model(advertisedName: String): String = DataFile.modelName(advertisedName)
}

/** The watch's battery as a GMW-B5000 family read gives it, and where it came from. */
data class GmwBattery(val percent: Int, val source: Source, val bars: Int?, val detail: String) {
    enum class Source(val text: String) { WATCH_STATUS("watch status transfer"), CONDITION("0x28 fallback") }

    /** "60 % (3 of 5 bars, watch status transfer)". */
    fun line(): String = if (bars != null) "$percent % ($bars of 5 bars, ${source.text})" else "$percent % (${source.text}: $detail)"
}

/**
 * One link's GMW-B5000 watch status transfer: `00 05 AB 00 00` on 0023, the answer on 0024, then `04 05 AB 00 00`. It
 * runs as a transfer job of the link ([WatchLink.transfer], behind the [TransferGate] with several watches). While it
 * runs, this link's dispatcher hands the watch's 0023 and 0024 notifications here ([offer]). Made only by its link's
 * [LinkTransfers].
 */
@RequiresApi(Build.VERSION_CODES.O)
class LinkGmwStatus internal constructor(private val link: WatchLink) {
    /** One transfer: the answer as it came (null when none), its battery bars and time stamp, or why it failed. */
    data class Read(val reply: ByteArray?, val bars: Int?, val timestamp: String?, val error: String?) {
        val ok: Boolean get() = error == null && reply != null

        /** "171 bytes 26 12 02 07 15 ...: 3 bars, 2026-12-02 07:15"; the failure in words. */
        fun line(): String {
            val r = reply ?: return "failed: $error"
            val battery = bars?.let { "$it of 5 bars" } ?: "not known (byte 7 ${GmwFrames.hex(r.drop(7).take(1).toByteArray())})"
            return "${r.size} bytes ${GmwFrames.hex(r, PREFIX)}: battery $battery, time stamp ${timestamp ?: "not BCD"}" + (error?.let { ", $it" } ?: "")
        }

        override fun equals(other: Any?): Boolean = other is Read && reply.contentEquals(other.reply) && bars == other.bars && timestamp == other.timestamp && error == other.error

        override fun hashCode(): Int = (reply?.contentHashCode() ?: 0) * 31 + (error?.hashCode() ?: 0)
    }

    @Volatile private var inbox: Channel<ByteArray>? = null

    /** The last transfer of this link (for the log and the probe). */
    @Volatile var last: Read? = null
        private set

    /** The last battery read of this link, with its source. */
    @Volatile var lastBattery: GmwBattery? = null
        private set

    /** How long the answer is waited for after the start; a test seam. */
    @Volatile internal var replyMs: Long = REPLY_MS

    /** Takes the watch's 0023 and 0024 notifications while a transfer runs; false (passed on) at any other time. */
    fun offer(data: String, source: UUID?): Boolean {
        val box = inbox ?: return false
        if (source != CasioConstants.CASIO_CONVOY_CHARACTERISTIC_UUID && source != CasioConstants.CASIO_DATA_REQUEST_CHARACTERISTIC_UUID) return false
        val bytes = runCatching { h5600Bytes(data) }.getOrNull() ?: return false
        if (source == CasioConstants.CASIO_DATA_REQUEST_CHARACTERISTIC_UUID) {
            ConnectionKeepAlive.log("watch status rx 0023 ${GmwFrames.hex(bytes, PREFIX)}")
            return true
        }
        box.trySend(bytes)
        return true
    }

    /** One fresh transfer; a success is kept for this connection (the battery read takes it). Never throws but for cancellation. */
    suspend fun read(): Read {
        val box = Channel<ByteArray>(Channel.UNLIMITED)
        val r = try {
            when (val out = link.transfer("watch status", JOB_DEADLINE_MS, quiet = true) { inbox = box; run(box) }.await()) {
                is JobOutcome.Done -> out.value
                is JobOutcome.Failed -> Read(null, null, null, "the transfer job ended: ${out.detail}")
            }
        } finally {
            inbox = null
        }
        last = r
        ConnectionKeepAlive.log("watch status of ${link.watchInfo.name.ifBlank { org.avmedia.gshockapi.log.LogAddress.short(link.key) }}: ${r.line()}")
        if (r.bars != null) link.cache.put(CACHE_KEY, r)
        return r
    }

    private suspend fun org.avmedia.gshockapi.link.JobScope.run(box: Channel<ByteArray>): Read {
        val sent = exchange(GetSetMode.DATA_REQUEST, GmwFrames.STATUS_START)
        if (!sent.ok) return Read(null, null, null, "the start could not be written: ${sent.reason ?: "failed"}")
        var reply = ByteArray(0)
        withTimeoutOrNull(replyMs) {
            // One notification on 0024 (171 bytes); pieces of a smaller MTU are joined until the length is reached.
            reply += box.receive()
            while (reply.size < GmwFrames.STATUS_LENGTH) {
                reply += withTimeoutOrNull(PIECE_MS) { box.receive() } ?: break
            }
        }
        // The end goes out whatever came, so the watch closes its side.
        val ended = exchange(GetSetMode.DATA_REQUEST, GmwFrames.STATUS_END)
        if (reply.isEmpty()) return Read(null, null, null, "no answer on 0024 within ${replyMs / 1000} s")
        val note = listOfNotNull(
            if (reply.size != GmwFrames.STATUS_LENGTH) "length ${reply.size}, not ${GmwFrames.STATUS_LENGTH}" else null,
            if (!ended.ok) "the end could not be written" else null,
        ).joinToString(", ").ifBlank { null }
        return Read(reply, GmwFrames.batteryBars(reply), GmwFrames.timestamp(reply), note)
    }

    /**
     * The battery: the bars of this connection's status transfer (a fresh one when none is kept), else [fallback] (the
     * `0x28` read). The source is kept in [lastBattery] and logged.
     */
    suspend fun battery(fallback: suspend () -> Int): GmwBattery {
        val kept = runCatching { link.cache.get<Read>(CACHE_KEY) }.getOrNull()
        val r = kept ?: read()
        val b = r.bars?.let { GmwBattery(GmwFrames.percentOf(it), GmwBattery.Source.WATCH_STATUS, it, "") }
            ?: GmwBattery(fallback(), GmwBattery.Source.CONDITION, null, "the watch status transfer ${r.error ?: "gave no battery byte"}")
        lastBattery = b
        ConnectionKeepAlive.log("battery of ${link.watchInfo.name.ifBlank { org.avmedia.gshockapi.log.LogAddress.short(link.key) }}: ${b.line()}")
        return b
    }

    companion object {
        const val CACHE_KEY = "GMW_STATUS"
        internal const val JOB_DEADLINE_MS = 60_000L
        internal const val REPLY_MS = 5_000L
        private const val PIECE_MS = 500L
        const val PREFIX = 16
    }
}
