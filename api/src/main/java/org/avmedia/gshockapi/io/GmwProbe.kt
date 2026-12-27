package org.avmedia.gshockapi.io

import android.os.Build
import androidx.annotation.RequiresApi
import org.avmedia.gshockapi.ble.GetSetMode
import org.avmedia.gshockapi.link.JobOutcome
import org.avmedia.gshockapi.link.WatchLink

/** One raw read: the answer as the watch gave it (code first), or why there is none. */
data class RawAnswer(val request: ByteArray, val frame: ByteArray?, val error: String?) {
    /** "1D 00: 1D 00 01 03 ... (14 bytes)" or "1D 00: failed: ...". */
    fun line(): String = GmwFrames.hex(request) + ": " + (frame?.let { "${GmwFrames.hex(it)} (${it.size} bytes)" } ?: "failed: $error")

    override fun equals(other: Any?): Boolean = other is RawAnswer && request.contentEquals(other.request) && frame.contentEquals(other.frame) && error == other.error

    override fun hashCode(): Int = request.contentHashCode() * 31 + (frame?.contentHashCode() ?: 0)
}

/**
 * The reads that check the GMW-B5000 family's facts on a watch: the raw `28`, the watch status transfer, the raw `18`
 * (its length and byte 7), the three `1D` frames, the raw `11` (byte 14) and `20` (bytes 3, 4). Each read is a command
 * job of the link and its answer still reaches the link's own handlers, so a read of today's code is never taken.
 */
@RequiresApi(Build.VERSION_CODES.O)
object GmwProbe {
    data class Result(
        val watch: String,
        val condition: RawAnswer,
        val status: LinkGmwStatus.Read,
        val timer: RawAnswer,
        val dst: List<RawAnswer>,
        val ble: RawAnswer,
        val version: RawAnswer,
    ) {
        val timerLength: Int? get() = timer.frame?.size
        val timerStatus: TimerStatus? get() = timer.frame?.let(GmwFrames::timerStatus)
        val firmware: String? get() = version.frame?.let(GmwFrames::firmware)
        val connectionTimeoutMinutes: Int? get() = ble.frame?.let(GmwFrames::connectionTimeoutMinutes)

        /** One line per fact, for the App log (the caller names the watch). */
        fun lines(): List<String> = listOf(
            "0x28 raw ${condition.line()}",
            "watch status ${status.line()}",
            "0x18 timer raw ${timer.line()}; length ${timerLength ?: "none"}, byte 7 status ${timerStatus?.name?.lowercase() ?: "not known"}",
        ) + dst.map { "0x1D raw ${it.line()}" } + listOf(
            "0x11 raw ${ble.line()}; byte 14 connection time-out ${connectionTimeoutMinutes?.let { "$it min" } ?: "not known"}",
            "0x20 raw ${version.line()}; firmware ${firmware ?: "not known"}",
        )
    }

    /** A raw read of [request] on [link]: the answer the link's frame sequencer took for it. */
    suspend fun read(link: WatchLink, request: ByteArray): RawAnswer =
        when (val out = link.command(GetSetMode.GET, request).await()) {
            is JobOutcome.Done -> RawAnswer(request, out.value.answer?.takeIf { out.value.ok }, if (out.value.ok) null else out.value.reason ?: "failed")
            is JobOutcome.Failed -> RawAnswer(request, null, out.detail)
        }

    /** Every read, one after the other, on [link]. */
    suspend fun run(link: WatchLink): Result {
        fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
        val condition = read(link, b(0x28))
        val status = link.transfers.watchStatus.read()
        val timer = read(link, b(0x18))
        val dst = listOf(0, 2, 4).map { read(link, b(0x1D, it)) }
        val ble = read(link, b(0x11))
        val version = read(link, b(0x20))
        return Result(link.watchInfo.name.ifBlank { link.key }, condition, status, timer, dst, ble, version)
    }
}
