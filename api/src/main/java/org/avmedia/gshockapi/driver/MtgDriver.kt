package org.avmedia.gshockapi.driver

import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import org.avmedia.gshockapi.WatchApi
import org.avmedia.gshockapi.WatchInfo
import org.avmedia.gshockapi.link.LinkState
import org.avmedia.gshockapi.model.Alarm
import org.avmedia.gshockapi.model.Event
import org.avmedia.gshockapi.model.Settings
import timber.log.Timber

/**
 * The AnalogueProtocol family (MTG-B1000, MTG-B3000, MTG-B3100): the data file ([file], `mtg.json` in the library's
 * resources) for the basic settings (0x13), the time adjustment (0x11) and the one alarm (0x15), and code for what it
 * cannot say: the button tone (two bits in two bytes, [GmwDriver.ButtonTone]), the alarm rules of the old code (the
 * hourly chime bit is never read on these models, one_time never written on the first alarm), the number of world
 * cities and DST states per model (the model table's), and the parts that hand over to today's code on the link (the
 * time sync with its second dial, the time reads, reminders, battery level and temperature). These watches do not keep
 * the connection ([DataFile.keepsConnection] false).
 *
 * An MTG may wrap its answers in a 0x28 envelope; the raw reader takes them out of it by AnalogueProtocol's own rule
 * ([org.avmedia.gshockapi.io.LinkRawSettings.unwrapEnvelope]). Should a settings or alarm read still get no answer, the
 * key goes to today's code path ([Legacy]) instead of failing, with a log line, so no MTG does worse than before.
 */
@RequiresApi(Build.VERSION_CODES.O)
class MtgDriver(
    file: DataFile,
    /** Today's code path for the settings and the alarm, the fallback when a frame read gets no answer; null off the link. */
    private val legacyOf: (WatchConnection) -> Legacy? = { (it as? LinkConnection)?.api?.let(::ApiLegacy) },
) : DataDriver(file) {
    /** Today's calls for the settings (0x13 with 0x11) and the alarms, as the app made them before this driver. */
    interface Legacy {
        suspend fun getSettings(): Settings
        fun setSettings(settings: Settings)
        suspend fun getAlarms(): List<Alarm>
        fun setAlarms(alarms: List<Alarm>)
    }

    @Suppress("DEPRECATION")
    private class ApiLegacy(private val api: WatchApi) : Legacy {
        override suspend fun getSettings(): Settings = api.getSettings()
        override fun setSettings(settings: Settings) = api.setSettings(settings)
        override suspend fun getAlarms(): List<Alarm> = api.getAlarms()
        override fun setAlarms(alarms: List<Alarm>) = api.setAlarms(ArrayList(alarms))
    }

    override fun frameSetting(key: String): FrameSetting? = if (key == GmwDriver.ButtonTone.key) GmwDriver.ButtonTone else super.frameSetting(key)

    /** A world city or DST state the model's time code never reads or writes (its count in the model table). */
    private fun outOfRange(conn: WatchConnection, key: Key<*>): DriverResult.Unsupported? {
        val info = WatchInfo.infoFor(conn.name)
        val i = key.id.substringAfterLast('.').toIntOrNull() ?: return null
        val known = when {
            key.id.startsWith(Keys.WORLD_CITIES + ".") -> (0 until info.worldCitiesCount).toList()
            key.id.startsWith(Keys.DST + ".") -> DST_STATES.take(info.dstCount)
            else -> return null
        }
        return if (i in known) null else DriverResult.Unsupported(key.id, "${DataFile.modelName(conn.name)} has ${Keys.capabilityOf(key.id)} $known")
    }

    override suspend fun <T : Any> get(conn: WatchConnection, key: Key<T>): DriverResult<T> {
        unsupported(key, conn)?.let { return it }
        outOfRange(conn, key)?.let { return it }
        // Time, home time, world cities, DST, battery level, the button: today's per-link calls ([LinkKeys]).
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
            // As the old decoder: the hourly chime bit is not read on these models (no hourly signal).
            Keys.ALARMS -> when (val r = super.get(conn, key)) {
                is DriverResult.Ok -> {
                    @Suppress("UNCHECKED_CAST")
                    DriverResult.Ok(asRead(r.value as List<AlarmSlot>) as T)
                }
                else -> fallbackGet(conn, key, r)
            }
            else -> fallbackGet(conn, key, super.get(conn, key))
        }
    }

    private fun noAnswer(r: DriverResult<*>) = r is DriverResult.Failed && r.message.startsWith(NO_ANSWER_START)

    /**
     * A frame read that got no answer (an answer the raw reader still did not take): the key on today's code path,
     * whose dispatcher reads its frames as it always did. Any other result stays as it is.
     */
    private suspend fun <T : Any> fallbackGet(conn: WatchConnection, key: Key<T>, r: DriverResult<T>): DriverResult<T> {
        if (!noAnswer(r) || !hasLegacy(key)) return r
        val legacy = legacyOf(conn) ?: return r
        Timber.w("MtgDriver: ${key.id} read got no answer on ${conn.name}, read with today's code path")
        return LinkKeys.code(key) {
            if (key == Keys.ALARMS) {
                legacy.getAlarms().take(file.settings.getValue(Keys.ALARMS.id).frames.sumOf { it.count })
                    .map { AlarmSlot(it.hour, it.minute, it.enabled, it.oneTime, it.hasHourlyChime) }
            } else {
                valueOf(key, legacy.getSettings()) ?: error("today's code has no ${key.id}")
            }
        }
    }

    private suspend fun fallbackSet(conn: WatchConnection, key: Key<*>, value: Any, r: DriverResult<Unit>): DriverResult<Unit> {
        if (!noAnswer(r) || !hasLegacy(key)) return r
        val legacy = legacyOf(conn) ?: return r
        Timber.w("MtgDriver: ${key.id} write got no answer to its read on ${conn.name}, written with today's code path")
        return LinkKeys.code(key) {
            if (key == Keys.ALARMS) {
                @Suppress("UNCHECKED_CAST")
                legacy.setAlarms((value as List<AlarmSlot>).map { Alarm(it.hour, it.minute, it.enabled, it.hourlyChime, it.oneTime) })
            } else {
                legacy.setSettings(withValue(key, legacy.getSettings(), value) ?: error("today's code cannot write ${key.id} = $value"))
            }
        }
    }

    override suspend fun <T : Any> set(conn: WatchConnection, key: Key<T>, value: T): DriverResult<Unit> {
        unsupported(key, conn)?.let { return it }
        // The time sync with the second dial: today's per-link call ([LinkKeys]).
        LinkKeys.set(conn, key, value)?.let { return it }
        return when (key) {
            // The data file's record, from a fresh read, with the old writer's "one time" rule.
            Keys.ALARMS -> {
                @Suppress("UNCHECKED_CAST")
                val written = H5600Driver.asWritten(value as List<AlarmSlot>)
                @Suppress("UNCHECKED_CAST")
                fallbackSet(conn, key, written, super.set(conn, key, written as T))
            }
            // Today's reminder writer (titles 0x30, times 0x31), not waited for, as today.
            Keys.REMINDERS -> {
                val api = (conn as? LinkConnection ?: return LinkKeys.needsLink(key)).api
                @Suppress("UNCHECKED_CAST")
                LinkKeys.code(key) { api.setEvents(ArrayList(value as List<Event>)) }
            }
            else -> fallbackSet(conn, key, value, super.set(conn, key, value))
        }
    }

    /** The connection changes, and on the link the button of each new connection. */
    override fun events(conn: WatchConnection): Flow<WatchEvent> {
        val link = conn as? LinkConnection ?: return super.events(conn)
        return merge(super.events(conn), conn.state.filter { it == LinkState.READY }.map { WatchEvent.ButtonPressed(link.button()) })
    }

    companion object {
        /** How [DataDriver.NO_ANSWER] and the checked writer's "The watch did not answer. Nothing was changed." start. */
        private const val NO_ANSWER_START = "The watch did not answer"

        private val LANGUAGES = listOf("English", "Spanish", "French", "German", "Italian", "Russian")

        private val SETTINGS_KEYS = setOf(
            Keys.TIME_FORMAT, Keys.POWER_SAVING, Keys.AUTO_LIGHT, Keys.BUTTON_TONE, Keys.LIGHT_DURATION, Keys.DATE_FORMAT,
            Keys.WEEKDAY_LANGUAGE, Keys.TIME_ADJUSTMENT, Keys.TIME_ADJUSTMENT_MINUTES,
        )

        private fun hasLegacy(key: Key<*>) = key == Keys.ALARMS || key in SETTINGS_KEYS

        /** [key] in today's Settings, as the old decoder put it there. */
        fun valueOf(key: Key<*>, s: Settings): Any? = when (key) {
            Keys.TIME_FORMAT -> s.timeFormat
            Keys.POWER_SAVING -> s.powerSavingMode
            Keys.AUTO_LIGHT -> s.autoLight
            Keys.BUTTON_TONE -> s.buttonTone
            Keys.LIGHT_DURATION -> if (s.lightDuration == "4s") "long" else "short"
            Keys.DATE_FORMAT -> if (s.dateFormat == "DD:MM") "dd_mm" else "mm_dd"
            Keys.WEEKDAY_LANGUAGE -> s.language.lowercase()
            Keys.TIME_ADJUSTMENT -> s.timeAdjustment
            Keys.TIME_ADJUSTMENT_MINUTES -> s.adjustmentTimeMinutes
            else -> null
        }

        /** Today's Settings with [value] for [key], as the old encoder takes it; null for a value it does not have. */
        fun withValue(key: Key<*>, s: Settings, value: Any): Settings? = when (key) {
            Keys.TIME_FORMAT -> (value as? String)?.takeIf { it == "12h" || it == "24h" }?.let { s.copy(timeFormat = it) }
            Keys.POWER_SAVING -> (value as? Boolean)?.let { s.copy(powerSavingMode = it) }
            Keys.AUTO_LIGHT -> (value as? Boolean)?.let { s.copy(autoLight = it) }
            Keys.BUTTON_TONE -> (value as? Boolean)?.let { s.copy(buttonTone = it) }
            Keys.LIGHT_DURATION -> when (value) { "long" -> s.copy(lightDuration = "4s"); "short" -> s.copy(lightDuration = "2s"); else -> null }
            Keys.DATE_FORMAT -> when (value) { "dd_mm" -> s.copy(dateFormat = "DD:MM"); "mm_dd" -> s.copy(dateFormat = "MM:DD"); else -> null }
            Keys.WEEKDAY_LANGUAGE -> LANGUAGES.firstOrNull { it.lowercase() == value }?.let { s.copy(language = it) }
            Keys.TIME_ADJUSTMENT -> (value as? Boolean)?.let { s.copy(timeAdjustment = it) }
            Keys.TIME_ADJUSTMENT_MINUTES -> (value as? Int)?.takeIf { it in 0..59 }?.let { s.copy(adjustmentTimeMinutes = it) }
            else -> null
        }

        /** The DST states today's time code reads, in order: the first `dstCount` of them. */
        val DST_STATES = listOf(0, 2, 4)

        /** The alarms as the old decoder gives them on these models: never an hourly chime. */
        fun asRead(slots: List<AlarmSlot>): List<AlarmSlot> = slots.map { it.copy(hourlyChime = false) }
    }
}

/** The AnalogueProtocol family's code driver, for any file that names family "mtg". */
@RequiresApi(Build.VERSION_CODES.O)
class MtgFamily : DriverFamily {
    override val family: String = "mtg"

    override fun create(file: DataFile): WatchDriver = MtgDriver(file)
}
