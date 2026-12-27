package org.avmedia.gshockapi.driver

import org.avmedia.gshockapi.io.WorkoutRunResult
import org.avmedia.gshockapi.AppNotification
import org.avmedia.gshockapi.model.SleepData
import org.avmedia.gshockapi.model.StepCounterData

/**
 * A typed capability key: what a driver can read ([get]) or change ([set]), and the type of its value. The [id] is the
 * name the data files use; two keys with the same id are the same capability.
 */
class Key<T : Any>(val id: String, val type: Class<T>, val writable: Boolean = true) {
    override fun equals(other: Any?): Boolean = other is Key<*> && other.id == id
    override fun hashCode(): Int = id.hashCode()
    override fun toString(): String = id

    companion object {
        inline fun <reified T : Any> of(id: String, writable: Boolean = true): Key<T> = Key(id, T::class.javaObjectType, writable)
    }
}

data class TimeOfDay(val hour: Int, val minute: Int)

/** One alarm slot, as a data file's record fields name it. */
data class AlarmSlot(val hour: Int, val minute: Int, val enabled: Boolean, val oneTime: Boolean = false, val hourlyChime: Boolean = false)

/**
 * A time sync request: the zone to set, the clock to read (null: the library's clock at the moment of the write) and
 * the person's offset from it in ms (null: none), as `WatchApi.setTime` takes them.
 */
data class TimeSync(val timeZone: String, val timeMs: Long? = null, val offsetMs: Long? = null)

/**
 * The known keys. A data file may name others; [Key.of] makes a key for any id. A choice is the value name in the
 * data file ("short", "always"); a record list is a list of field maps.
 */
object Keys {
    val AUTO_LIGHT = Key.of<Boolean>("light.auto_light")
    val LIGHT_DURATION = Key.of<String>("light.duration")
    val TIME_FORMAT = Key.of<String>("time.format")
    /** Language of the weekday on the watch: english, spanish, french, german, italian, russian. */
    val WEEKDAY_LANGUAGE = Key.of<String>("time.weekday_language")
    val LENGTH_UNIT = Key.of<String>("units.length")
    val STEP_REMINDER = Key.of<Boolean>("steps.reminder")
    /** The hourly signal: a beep on the hour. Where the watch keeps it in its settings, not in an alarm slot. */
    val HOURLY_SIGNAL = Key.of<Boolean>("sound.hourly_signal")
    val STEP_GOAL = Key.of<Int>("steps.goal")
    val HR_MEASUREMENT = Key.of<String>("hr.measurement")
    val SOUND_MODE = Key.of<String>("sound.mode")
    val FACE = Key.of<Int>("face.number")
    val BEDTIME = Key.of<TimeOfDay>("sleep.bedtime")
    val WAKE_UP = Key.of<TimeOfDay>("sleep.wake_up")
    val SMART_ALARM_ON = Key.of<Boolean>("smart_alarm.on")
    val SMART_ALARM_SNOOZE = Key.of<Boolean>("smart_alarm.snooze")
    val SMART_ALARM_TIME = Key.of<TimeOfDay>("smart_alarm.time")
    val SMART_ALARM_WINDOW = Key.of<Int>("smart_alarm.window")
    val NIGHT_START = Key.of<TimeOfDay>("sleep.night_start")
    val NIGHT_END = Key.of<TimeOfDay>("sleep.night_end")
    val HR_MAX = Key.of<Int>("hr.max")
    val HR_RESTING = Key.of<Int>("hr.resting")
    val VO2MAX = Key.of<Int>("fitness.vo2max")
    /** True while the highest heart rate is the one set by the user; false: the watch measures it. */
    val HR_MAX_BY_YOU = Key.of<Boolean>("hr.max_by_you")
    /** True while the resting heart rate is the one set by the user; false: the watch measures it. */
    val HR_RESTING_BY_YOU = Key.of<Boolean>("hr.resting_by_you")
    /** True while VO2max is the one set by the user; false: the watch measures it. */
    val VO2MAX_BY_YOU = Key.of<Boolean>("fitness.vo2max_by_you")
    val TRAINING_BACKGROUND = Key.of<String>("fitness.training_background")
    val FACE_CUSTOM_ITEM = Key.of<String>("face.custom_item")
    val NOTIFICATION_SOUND = Key.of<String>("notifications.sound")
    val NOTIFICATION_VIBRATION = Key.of<String>("notifications.vibration")
    val NOTIFICATION_PATTERN = Key.of<String>("notifications.pattern")
    /** Text direction of the notifications: left_to_right or right_to_left (Arabic). The id keeps its old name. */
    val NOTIFICATION_LANGUAGE = Key.of<String>("notifications.language")
    /** When the watch shows no notifications: always (never quiet), except_training, except_night, except_training_or_night, off. */
    val NOTIFICATION_OFF_AT_NIGHT = Key.of<String>("notifications.off_at_night")

    /** Breathing exercise length in whole minutes (H5600 family, 0x18 byte 5). */
    val BREATHING_MINUTES = Key.of<Int>("breathing.duration_min")

    /** Monthly running goal: distance in tenths of a kilometre (0x43). */
    val MONTHLY_RUN_DISTANCE = Key.of<Int>("targets.monthly_run_distance")

    /** Monthly running goal: time in minutes (0x43). */
    val MONTHLY_RUN_TIME = Key.of<Int>("targets.monthly_run_time")

    /** The watch takes the phone's location for its sunrise and sunset at each time sync (0x24, inside [TIME]); an id only. */
    const val ALMANAC_LOCATION = "time.almanac_location"

    // Code keys: settings whose layout a data file cannot say (the H5600 driver's code).
    /** Whole centimetres; the driver converts for a watch that counts in inches. */
    val HEIGHT_CM = Key.of<Int>("profile.height_cm")

    /** Whole kilograms; the driver converts for a watch that counts in pounds. */
    val WEIGHT_KG = Key.of<Int>("profile.weight_kg")

    /** `YYYY-MM-DD`. */
    val BIRTH_DATE = Key.of<String>("profile.birth_date")

    /** "male" or "female". */
    val SEX = Key.of<String>("profile.sex")

    /** The countdown timer's start time in seconds, 1 to 3599 (H5600 family, 0x18 bytes 1 to 3). */
    val COUNTDOWN_TIMER = Key.of<Int>("timer.countdown")

    /** One activity in the watch's activity list, on or off: `activities.running`, `activities.gym_workout`. */
    fun activity(name: String): Key<Boolean> = Key.of("activities.${word(name)}")

    /** "Gym workout" is "gym_workout": lower case, words joined by `_`. */
    fun word(text: String): String =
        text.lowercase().map { if (it.isLetterOrDigit()) it else '_' }.joinToString("").trim('_').replace(Regex("_+"), "_")

    @Suppress("UNCHECKED_CAST")
    val ALARMS: Key<List<AlarmSlot>> = Key("alarms", List::class.java as Class<List<AlarmSlot>>)

    // Code-only keys: protocol logic a data file cannot express.
    /** The whole time sync: DST, world cities, the home location and the time, stamped ahead by the Bluetooth lead. */
    val TIME = Key.of<TimeSync>("time.sync")

    /** The home city as the watch names it (`WatchApi.getHomeTime`). */
    val HOME_TIME = Key.of<String>("time.home_time", writable = false)

    /** The watch's DST state answer of [state] (`WatchApi.getDSTWatchState`), raw as the watch sent it. */
    fun dstWatchState(state: Int): Key<String> = Key.of("$DST.$state", writable = false)

    /** World city [index] (0 first) as the watch sent it (`WatchApi.getWorldCities`). */
    fun worldCity(index: Int): Key<String> = Key.of("$WORLD_CITIES.$index", writable = false)

    /**
     * Sets world time cities (slot 1 first; the home city stays the time sync's): the watch's DST state, DST setting and
     * name of each, read back. Only where [WorldCityWrite.slots] is above 0; elsewhere Unsupported.
     */
    @Suppress("UNCHECKED_CAST")
    val WORLD_CITY_SET: Key<List<WorldCity>> = Key("$WORLD_CITIES.set", List::class.java as Class<List<WorldCity>>)

    const val LIFELOG_ID = "lifelog"
    const val DST = "time.dst"
    const val WORLD_CITIES = "time.world_cities"

    /** The capability a key needs: its id, or for a key with an index ([worldCity], [dstWatchState]) its family's id. */
    fun capabilityOf(id: String): String = listOf(DST, WORLD_CITIES, LIFELOG_ID).firstOrNull { id.startsWith("$it.") } ?: id
    val STEPS_TODAY = Key.of<Int>("steps.today", writable = false)
    val BATTERY = Key.of<Int>("battery.level", writable = false)

    /** The LifeLog transfer (steps, heart rate, sleep), read so the watch may drop what was sent (`getStepCount(peek = false)`). */
    val LIFELOG = Key.of<StepCounterData>(LIFELOG_ID, writable = false)

    /** The LifeLog transfer as a look only (`getStepCount(peek = true)`, the usual read). */
    val LIFELOG_PEEK = Key.of<StepCounterData>("$LIFELOG_ID.peek", writable = false)

    /** The nights of a LifeLog read (its 0x5A and 0x53 sections, decoded); null nights when it had none. */
    val SLEEP = Key.of<SleepData>("sleep.records", writable = false)

    /** The watch condition answer (0x28, code first): battery step, temperature, the workout and pending flags. */
    val CONDITION = Key.of<ByteArray>("battery.condition", writable = false)

    /** Reads the watch's new workouts now (the button's read); each goes to the workout sink and on [WatchDriver.events]. */
    val WORKOUTS = Key.of<WorkoutRunResult>("workouts", writable = false)

    /**
     * A phone notification for the watch's screen (`WatchApi.sendAppNotificationAndWait`): Ok when it was sent, else
     * Failed with the sender's outcome name as the message (`HELD_TOO_LONG`, `WRITE_FAILED`, `EMPTY`).
     */
    val NOTIFICATION = Key.of<AppNotification>("notifications.text")

    /** The button that started this connection, as its `IO.WatchButton` name (also [WatchEvent.ButtonPressed] at each connection). */
    val BUTTON = Key.of<String>("connection.button", writable = false)

    // The GMW-B5000 family (gmw.json): its basic settings (0x13), its BLE settings (0x11) and its code keys.
    /** Date order on the watch: mm_dd or dd_mm. */
    val DATE_FORMAT = Key.of<String>("time.date_format")

    /** Power saving on (true) or off. */
    val POWER_SAVING = Key.of<Boolean>("power.saving_mode")

    /** The button tone (the operation sound) on or off. */
    val BUTTON_TONE = Key.of<Boolean>("sound.button_tone")

    /** The watch's own scheduled time adjustment (it connects to sync the time) on or off. */
    val TIME_ADJUSTMENT = Key.of<Boolean>("time.adjustment")

    /** The minute of the hour of that scheduled connection, 0 to 59. */
    val TIME_ADJUSTMENT_MINUTES = Key.of<Int>("time.adjustment_minutes")

    /** Do not disturb on (true) or off (`Settings.DnD`): the ECB models (ecb.json), 0x13 byte 1 bit 0x40, set means off. */
    val DO_NOT_DISTURB = Key.of<Boolean>("sound.do_not_disturb")

    /** The watch's temperature sensor in degrees Celsius (`WatchApi.getWatchTemperature`). */
    val TEMPERATURE = Key.of<Int>("watch.temperature", writable = false)

    /** The watch's reminders (`WatchApi.getEventsFromWatch`, `WatchApi.setEvents`). */
    @Suppress("UNCHECKED_CAST")
    val REMINDERS: Key<List<org.avmedia.gshockapi.model.Event>> = Key("reminders", List::class.java as Class<List<org.avmedia.gshockapi.model.Event>>)

    /** The font of the time display: standard or classic (the GMW-BZ5000, gmw-bz5000.json). */
    val FONT = Key.of<String>("face.font")

    /**
     * The watch mode list (H5600 family, 0x52): function codes in the order the watch shows them, Time and date (01)
     * first ([org.avmedia.gshockapi.io.WatchModesCodec]). Written whole, read back. Checked on a GBX-H5600.
     */
    @Suppress("UNCHECKED_CAST")
    val WATCH_MODES: Key<List<Int>> = Key("watch.modes", List::class.java as Class<List<Int>>)

    /**
     * The screens of a workout per activity (H5600 family, 0x58 + activity,
     * [org.avmedia.gshockapi.io.ActivityScreenListCodec]): which ones the watch shows during it, in order. Read and
     * written per activity with the activity byte, so not through get and set: the key says the watch has it. Checked
     * on a GBX-H5600.
     */
    @Suppress("UNCHECKED_CAST")
    val WORKOUT_SCREENS: Key<List<Int>> = Key("workout.screens", List::class.java as Class<List<Int>>)

    /**
     * The items of measurement screens 1 to 3 per activity (H5600 family, 0x4E + activity,
     * [org.avmedia.gshockapi.io.ActivityFaceCodec]). Read and written per activity, as [WORKOUT_SCREENS]. Checked on a
     * GBX-H5600.
     */
    @Suppress("UNCHECKED_CAST")
    val WORKOUT_SCREEN_ITEMS: Key<List<Int>> = Key("workout.screen_items", List::class.java as Class<List<Int>>)

    /** The wrist the watch is worn on: left or right (H5600 family, 0x45 byte 1 bit 0x02). Checked on a GBX-H5600. */
    val WRIST_SIDE = Key.of<String>("profile.wrist_side")

    /**
     * The weight unit the watch shows: kg or lb (H5600 family, 0x45 byte 1 bit 0x08; the vendor app sets it for pounds
     * and for stones). The weight number stays as it is. A GBX-H5600 refuses it: pounds read back as kg.
     */
    val WEIGHT_UNIT = Key.of<String>("profile.weight_unit")

    /** The energy unit the watch shows: kcal or kj (H5600 family, 0x45 byte 1 bit 0x10). Checked on a GBX-H5600. */
    val ENERGY_UNIT = Key.of<String>("profile.energy_unit")

    /** The back of the watch senses when it is worn (H5600 family, 0x13 byte 12 bit 0x40). Checked on a GBX-H5600. */
    val WEAR_DETECTION = Key.of<Boolean>("sensors.wear_detection")

    /** [WatchEvent.Data.kind] of a copy of a watch read ([org.avmedia.gshockapi.io.WatchDataTap.Read]). */
    const val WATCH_DATA = "watch_data"
}
