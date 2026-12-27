package org.avmedia.gshockapi.io

import android.os.Build
import androidx.annotation.RequiresApi
import org.avmedia.gshockapi.ble.GetSetMode
import org.avmedia.gshockapi.link.WatchLink
import org.avmedia.gshockapi.utils.Utils
import timber.log.Timber

/**
 * One link's countdown timer (`18`), in the size that link's protocol writes. The read is a command job on this link,
 * its answer comes from this link's watch only and is kept in this link's cache. Made only by its link's [LinkIO].
 */
@RequiresApi(Build.VERSION_CODES.O)
class LinkTimer internal constructor(private val link: WatchLink) {
    private val timer = LinkAnswer<Int>()

    suspend fun request(requestString: String = "18"): Int =
        link.cache.request(requestString) { key -> timer.ask("read $key") { link.request(key) } }

    fun set(seconds: Int) {
        link.cache.set("18") { sendToWatchSet("{action: \"SET_TIMER\", value: $seconds}") }
    }

    /** The length of this watch's last `18` answer (null before one came). */
    @Volatile var replyLength: Int? = null
        private set

    /** The timer's state in this watch's last `18` answer (byte 7; null when the answer has none). */
    @Volatile var status: TimerStatus? = null
        private set

    fun onReceived(data: String) {
        runCatching { Utils.toIntArray(data) }.getOrNull()?.let { ints ->
            replyLength = ints.size
            status = GmwFrames.timerStatus(Utils.byteArrayOfIntArray(ints.toIntArray()))
        }
        TimerIOFunctional.decode(data).map { it.totalSeconds }.fold(
            onSuccess = { timer.complete(it) },
            onFailure = {
                Timber.e(it, "Failed to decode timer data")
                timer.fail(it)
            },
        )
    }

    /** The read of this link's timer ("GET_TIMER"). */
    fun sendToWatch() {
        link.command(GetSetMode.GET, TimerIOFunctional.buildFetchCommand())
    }

    /** The timer write ("SET_TIMER"), in the size this link's protocol writes. */
    fun sendToWatchSet(message: String) {
        TimerIOFunctional.buildSetCommand(message, writeSize()).fold(
            onSuccess = { link.command(GetSetMode.SET, it) },
            onFailure = { Timber.e("Failed to set timer: ${it.message}") },
        )
    }

    /**
     * The length of the timer write: this link's protocol's, except on a GMW-B5000 family watch, which gets the length of
     * its own last `18` answer (8 bytes on these models), once one came.
     */
    fun writeSize(): Int {
        val protocolSize = link.watchInfo.info.protocol.getTimerSize()
        if (!GmwB5000.matches(link.watchInfo.name)) return protocolSize
        return replyLength?.takeIf { it >= MIN_WRITE } ?: protocolSize.also {
            org.avmedia.gshockapi.casio.ConnectionKeepAlive.log("timer write of ${link.watchInfo.name}: $it bytes (no 18 answer of this watch yet)")
        }
    }

    private companion object {
        /** The code and hours, minutes, seconds. */
        const val MIN_WRITE = 4
    }
}
