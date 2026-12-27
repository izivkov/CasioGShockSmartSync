package org.avmedia.gshockapi.casio

import android.os.Build
import androidx.annotation.RequiresApi
import java.util.UUID
import org.avmedia.gshockapi.link.WatchLink
import org.avmedia.gshockapi.protocols.WatchProtocol
import org.json.JSONObject
import timber.log.Timber

/**
 * The frames of one link's watch to their handlers: that link's settings read first, then the protocol's handlers with
 * that link's own objects (its upkeep and setup, time reads, button info, notification gate and transfers) in place of
 * the single-watch ones. Another link's frames never reach it. Made only by its [WatchLink].
 */
@RequiresApi(Build.VERSION_CODES.O)
class LinkDispatcher internal constructor(private val link: WatchLink) {
    /**
     * A notification of this link's watch, as the manager logs it ("0x28 06 1D"), that came on [source] (null when not
     * known). [protocol]: this link's own model's, unless a test names one.
     */
    fun onReceived(data: String, protocol: WatchProtocol = link.watchInfo.info.protocol, source: UUID? = null) {
        // A GMW-B5000 watch status transfer that runs takes its watch's 0023 and 0024 notifications (none otherwise).
        if (link.transfers.watchStatus.offer(data, source)) return
        // A 0x28 of a LifeLog watch that no read of ours waits for: the watch's own notice (LifeLog waiting, do not change).
        if (protocol === org.avmedia.gshockapi.protocols.H5600Protocol) noticeOf(data, source)
        // The answer to a settings read that waits goes to that read; everything else is dispatched as usual.
        if (link.rawSettings.offer(data)) return
        val key = protocol.linkKey(link, data, source) ?: return
        Timber.d("LinkDispatcher ${org.avmedia.gshockapi.log.LogAddress.short(link.key)}: key $key, data $data")
        val handler = protocol.linkHandlers(link)[key]
        if (handler == null) {
            Timber.e("No handler registered for key: $key")
            return
        }
        handler(protocol.unwrapPayload(data, key))
    }

    /** A `0x28` on the settings characteristic: an answer to a read of this link, or the watch's own notice (logged, copied). */
    private fun noticeOf(data: String, source: UUID?) {
        val bytes = runCatching { org.avmedia.gshockapi.io.h5600Bytes(data) }.getOrNull() ?: return
        if (bytes.size <= org.avmedia.gshockapi.io.WatchCondition.LIFELOG_POSITION || bytes[0] != org.avmedia.gshockapi.io.WatchCondition.CODE.toByte()) return
        if (org.avmedia.gshockapi.io.H5600WorkoutReader.channelOf(source, data) != org.avmedia.gshockapi.io.H5600Channel.STATUS) return
        if (!link.conditions.unasked()) {
            // An answer to a read of ours (the connection setup's, the LifeLog setup's): copied too, the busy flag is in it.
            org.avmedia.gshockapi.io.WatchDataTap.answer(link.watchInfo.name, link.key, bytes)
            return
        }
        ConnectionKeepAlive.log("0x28 from the watch, unasked: ${org.avmedia.gshockapi.io.WatchCondition.bytesLine(bytes)}")
        org.avmedia.gshockapi.io.WatchDataTap.notice(link.watchInfo.name, link.key, bytes)
    }

    /** An outbound message of this link (`{action: "GET_ALARMS"}`): the link's own object for its action carries it out. */
    fun sendToWatch(message: String) {
        val action = runCatching { JSONObject(message).getString("action") }.getOrNull()
        val sender = action?.let { link.io.senders[it] }
        if (sender == null) {
            Timber.e("LinkDispatcher ${org.avmedia.gshockapi.log.LogAddress.short(link.key)}: no sender for $message")
            return
        }
        sender(message)
    }

    /** This link's watch has an outbound action of that name. */
    fun sends(action: String): Boolean = action in link.io.senders
}
