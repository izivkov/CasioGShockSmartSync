package org.avmedia.gshockapi.io

import android.os.Build
import androidx.annotation.RequiresApi
import com.google.gson.Gson
import org.avmedia.gshockapi.link.WatchLink
import org.avmedia.gshockapi.model.Alarm
import timber.log.Timber

/**
 * One link's alarms (`15`, `16`), as many as that link's model has. The reads are command jobs on this
 * link, the answers come from this link's watch only and are kept in this link's cache. Made only by its link's [LinkIO].
 */
@RequiresApi(Build.VERSION_CODES.O)
class LinkAlarms internal constructor(private val link: WatchLink) {
    private val alarms = LinkAnswer<ArrayList<Alarm>>()
    private val lock = Any()

    /** This read's alarm 1 (the `15` frame) and the others (the `16` frame), each the last one that came. */
    private var first: List<Alarm>? = null
    private var rest: List<Alarm>? = null

    suspend fun request(): ArrayList<Alarm> =
        link.cache.request("GET_ALARMS") {
            alarms.ask("read alarms") {
                synchronized(lock) {
                    first = null
                    rest = null
                }
                sendToWatch()
            }
        }

    fun set(list: ArrayList<Alarm>) {
        if (list.isEmpty()) {
            Timber.e("Alarm model not initialised!")
            return
        }
        link.cache.set("GET_ALARMS") { sendToWatchSet("{action: \"SET_ALARMS\", value: ${Gson().toJson(list)} }") }
    }

    /**
     * `15` (the first alarm) goes first, `16` (the others) after it, in whichever order they came. Each frame takes its
     * own place: a second `15` (a late answer of an earlier read, or one the watch sent by itself) replaces the first
     * instead of adding a doubled alarm 1 that shifted the list.
     */
    fun onReceived(data: String) {
        val parsed = AlarmsIOFunctional.parseReceivedAlarms(data, link.watchInfo.info)
        val code = runCatching { org.avmedia.gshockapi.utils.Utils.toIntArray(data).firstOrNull() }.getOrNull()
        val count = link.watchInfo.info.alarmCount
        val complete = synchronized(lock) {
            // Before, a single alarm was taken as the 15 frame: the frame's own code says it.
            val isRest = if (code == ALARMS_REST || code == ALARM_FIRST) code == ALARMS_REST else parsed.size != 1
            if (isRest) rest = parsed else first = parsed
            val all = (first ?: emptyList()) + (rest ?: emptyList())
            if (first != null && AlarmsIOFunctional.isAlarmCountComplete(all.size, count)) ArrayList(all) else null
        }
        complete?.let { alarms.complete(it) }
    }

    private companion object {
        const val ALARM_FIRST = 0x15
        const val ALARMS_REST = 0x16
    }

    /** The read of this link's alarms ("GET_ALARMS"). */
    fun sendToWatch() = send(AlarmsIOFunctional.buildFetchCommands(link.watchInfo.info.alarmCount))

    /** The write ("SET_ALARMS", the alarms in `value`). */
    fun sendToWatchSet(message: String) {
        AlarmsIOFunctional.buildSetCommand(message, link.watchInfo.info.alarmCount)
            .onSuccess { send(it) }
            .onFailure { Timber.e("Failed to set alarms: ${it.message}") }
    }

    private fun send(actions: List<BLEAction>) = actions.forEach { action ->
        when (action) {
            is BLEAction.Write -> link.command(action.mode, action.data)
        }
    }
}
