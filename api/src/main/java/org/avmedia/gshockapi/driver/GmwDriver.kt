package org.avmedia.gshockapi.driver

import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import org.avmedia.gshockapi.link.LinkState
import org.avmedia.gshockapi.model.Event

/**
 * The GMW-B5000 family (GMW-B5000, MRG-B5000, GCW-B5000): the data file ([file], `gmw.json` in the library's
 * resources) for the basic settings (0x13), the time adjustment (0x11), the hourly signal and the alarm slots, and
 * code for what it cannot say: the button tone (two bits in two bytes), the alarm writer's "one time" rule, and the
 * parts that hand over to today's code on the link (time sync and the time reads, reminders, battery level and
 * temperature). Nothing of that code is copied or changed here. These watches do not keep the connection
 * ([DataFile.keepsConnection] false): they connect for their scheduled time adjustment or a button press.
 */
@RequiresApi(Build.VERSION_CODES.O)
open class GmwDriver(file: DataFile) : DataDriver(file) {
    override fun frameSetting(key: String): FrameSetting? = if (key == ButtonTone.key) ButtonTone else super.frameSetting(key)

    override suspend fun <T : Any> get(conn: WatchConnection, key: Key<T>): DriverResult<T> {
        unsupported(key, conn)?.let { return it }
        // Time, battery level, the button: today's per-link calls ([LinkKeys]).
        LinkKeys.get(conn, key)?.let { return it }
        return when (key) {
            Keys.TEMPERATURE -> {
                val api = (conn as? LinkConnection ?: return LinkKeys.needsLink(key)).api
                LinkKeys.code(key) { api.getWatchTemperature() }
            }
            Keys.REMINDERS -> {
                val api = (conn as? LinkConnection ?: return LinkKeys.needsLink(key)).api
                LinkKeys.code(key) { api.getEventsFromWatch() }
            }
            else -> super.get(conn, key)
        }
    }

    override suspend fun <T : Any> set(conn: WatchConnection, key: Key<T>, value: T): DriverResult<Unit> {
        unsupported(key, conn)?.let { return it }
        // The time sync: today's per-link call ([LinkKeys]).
        LinkKeys.set(conn, key, value)?.let { return it }
        return when (key) {
            // The data file's records, each frame from a fresh read, with the old writer's "one time" rule.
            Keys.ALARMS -> {
                @Suppress("UNCHECKED_CAST")
                super.set(conn, key, H5600Driver.asWritten(value as List<AlarmSlot>) as T)
            }
            // Today's reminder writer (titles 0x30, times 0x31), not waited for, as today.
            Keys.REMINDERS -> {
                val api = (conn as? LinkConnection ?: return LinkKeys.needsLink(key)).api
                @Suppress("UNCHECKED_CAST")
                LinkKeys.code(key) { api.setEvents(ArrayList(value as List<Event>)) }
            }
            // World time cities: the watch's DST state, DST setting and name of each, read back.
            Keys.WORLD_CITY_SET -> {
                @Suppress("UNCHECKED_CAST")
                WorldCityWrite.write(conn, file, value as List<WorldCity>)
            }
            else -> super.set(conn, key, value)
        }
    }

    /** The connection changes, and on the link the button of each new connection. */
    override fun events(conn: WatchConnection): Flow<WatchEvent> {
        val link = conn as? LinkConnection ?: return super.events(conn)
        return merge(super.events(conn), conn.state.filter { it == LinkState.READY }.map { WatchEvent.ButtonPressed(link.button()) })
    }

    /**
     * The button tone, as the old settings code has it for a model without vibration: frame byte 1 bit 0x02 set means
     * off; the old encoder also sets byte 12 bit 0x04 for on (and clears it for off) in a long frame. Both change here,
     * nothing else. Read only from a frame of at least 6 bytes, as the old decoder.
     */
    internal object ButtonTone : FrameSetting {
        private const val TONE_OFF = 0x02
        private const val SOUND_ON_INDEX = 12
        private const val SOUND_ON = 0x04
        private const val MIN_LENGTH = 6

        override val key: String = Keys.BUTTON_TONE.id
        override val code: Int = 0x13
        override val touched: Set<Int> = setOf(1, SOUND_ON_INDEX)

        private fun readable(frame: ByteArray) = frame.size >= MIN_LENGTH && (frame[0].toInt() and 0xFF) == code

        private fun bits(b: Byte, mask: Int, set: Boolean): Byte = (if (set) b.toInt() or mask else b.toInt() and mask.inv()).toByte()

        override fun decode(frame: ByteArray): Any? = if (readable(frame)) frame[1].toInt() and TONE_OFF == 0 else null

        override fun encode(frame: ByteArray, value: Any): ByteArray? {
            val on = value as? Boolean ?: return null
            if (!readable(frame)) return null
            return frame.copyOf().also { out ->
                out[1] = bits(out[1], TONE_OFF, !on)
                if (out.size > SOUND_ON_INDEX) out[SOUND_ON_INDEX] = bits(out[SOUND_ON_INDEX], SOUND_ON, on)
            }
        }
    }
}

/** The GMW-B5000 family's code driver, for any file that names family "gmw". */
@RequiresApi(Build.VERSION_CODES.O)
class GmwFamily : DriverFamily {
    override val family: String = "gmw"

    override fun create(file: DataFile): WatchDriver = GmwDriver(file)
}
