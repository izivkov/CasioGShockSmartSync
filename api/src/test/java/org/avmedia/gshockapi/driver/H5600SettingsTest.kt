package org.avmedia.gshockapi.driver

import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.avmedia.gshockapi.io.WatchDataTap
import org.avmedia.gshockapi.io.ActivityListCodec
import org.avmedia.gshockapi.io.BasicHealthFieldsCodec
import org.avmedia.gshockapi.io.HeartRateSettingCodec
import org.avmedia.gshockapi.io.LengthUnit
import org.avmedia.gshockapi.io.LightSettingsCodec
import org.avmedia.gshockapi.io.NotificationManagerCodec
import org.avmedia.gshockapi.io.NotificationSoundCodec
import org.avmedia.gshockapi.io.PhysicalSettingsCodec
import org.avmedia.gshockapi.io.ProfileCodec
import org.avmedia.gshockapi.io.SafeSettingWrite
import org.avmedia.gshockapi.io.SettingWriteResult
import org.avmedia.gshockapi.io.SmartAlarmCodec
import org.avmedia.gshockapi.io.StepGoalCodec
import org.avmedia.gshockapi.io.WatchFaceCodec
import org.avmedia.gshockapi.link.LinkState
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.avmedia.gshockapi.io.AlarmsIO
import org.avmedia.gshockapi.model.Alarm
import org.json.JSONArray
import org.json.JSONObject
import com.google.gson.Gson

/**
 * Every H5600 setting of the driver against today's codec, used as the oracle: the same value from each frame, the same
 * bytes for each write (or both refused), the same bytes touched. The frames are the ones of the codec tests
 * (WatchSettingCodecsTest, NotificationCodecsTest, ActivityItemCodecsTest), plus frames that break a frame's layout.
 */
class H5600SettingsTest {
    private val file = DataFile.load(File("src/main/resources/" + Drivers.H5600_FILE).readText()).getOrThrow()
    private val driver = H5600Driver(file)

    private fun frame(code: Int, vararg values: Int) = byteArrayOf(code.toByte()) + values.map { it.toByte() }.toByteArray()
    private fun basic(flags: Int = 0b0010_0100, light: Int = 0x01, nightStart: Int = 22, nightEnd: Int = 6) =
        frame(0x13, light, 0x02, 0, 1, 0, 0, 0, 0, 0, 3, 0, flags, nightStart, 30, nightEnd, 15, 0)

    private fun t(p: Pair<Int, Int>?) = p?.let { TimeOfDay(it.first, it.second) }

    /** One setting: its old read and write (in the driver's values), the frames and values to try. */
    private class Oracle(
        val key: Key<*>,
        val touched: Set<Int>,
        val read: (ByteArray) -> Any?,
        val write: (ByteArray, Any) -> ByteArray?,
        val frames: List<ByteArray>,
        val values: List<Any>,
    )

    private val face = listOf(frame(0x51, 2, 0, 10, 12, 19, 0x77), frame(0x51, 2, 0, 10, 12, 19, 0x77, 0x88), frame(0x51, 1, 2, 3), frame(0x51, 0, 0, 0, 0, 0, 0), frame(0x51, 5, 0, 0, 0, 25, 0))
    private val basics = listOf(basic(), basic(0b0000_0010), basic(0b0000_0001, light = 0x04), basic(0b0010_0111, light = 0xF1), basic(light = 0x05),
        basic(nightStart = 24), basic(nightEnd = 99), frame(0x13, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12), frame(0x13, 1), frame(0x13, 0x00, 0x03))
    private val hr = listOf(frame(0x41, 0b0001_0110, 2, 120, 130, 0x55), frame(0x41, 0, 0, 120, 130), frame(0x41, 3, 0, 120, 130), frame(0x41, 1, 0, 120))
    private val physical = listOf(frame(0x4F, 3, 23, 15, 6, 45, 1, 190, 60, 45), frame(0x4F, 3, 23, 15, 6, 45, 0b001, 190, 60, 45, 0x77),
        frame(0x4F, 3, 23, 15, 6, 45, 0, 0, 0, 0), frame(0x4F, 9, 23, 15, 6, 45, 0, 190, 60, 45), frame(0x4F, 3, 99, 15, 6, 45), frame(0x4F, 3, 23, 15, 6, 61, 7, 250, 20, 95))
    private val steps = listOf(frame(0x43, 0x10, 0x27, 0x00, 9, 9, 7, 7, 7, 1, 1, 1, 1, 1, 0, 5, 1), frame(0x43, 0x10, 0x27, 0x00, 9), frame(0x43, 0x10, 0, 0, 9), frame(0x43, 1, 2))
    private val targets = frame(0x43, 0x40, 0x1F, 0, 0, 0, 0xE8, 0x03, 0, 0x58, 0x02, 0, 0, 0, 0, 0, 0)
    private val timers = listOf(frame(0x18, 0, 0x0A, 0, 0, 3, 0, 0, 0, 0, 0, 0, 0, 0, 0), frame(0x18, 0, 1, 2, 0, 12), frame(0x18, 0, 1, 2, 0), frame(0x19, 0, 0, 0, 0, 3))
    private fun le(f: ByteArray, at: Int, n: Int) = (0 until n).sumOf { (f[at + it].toInt() and 0xFF) shl (8 * it) }
    private fun putLe(f: ByteArray, at: Int, n: Int, v: Int) = f.copyOf().also { o -> for (i in 0 until n) o[at + i] = (v shr (8 * i)).toByte() }
    private val smart = listOf(frame(0x50, 6, 30, 0b11, 30), frame(0x50, 6, 30, 0b01, 30, 1, 2, 3, 4), frame(0x50, 7, 0, 0b10, 15), frame(0x50, 6, 30, 0b00, 30),
        frame(0x50, 6, 30, 0b11, 30, 9), frame(0x50, 25, 0, 0b01, 30), frame(0x50, 6, 30, 0b01, 20), frame(0x50, 6, 30))
    private val sounds = listOf(frame(0x42, 0b1001, 0x05, 0x01, 0x02, 0x40, 2, 0x77), frame(0x42, 0b1111_1001, 0, 0, 0, 0, 1), frame(0x42, 0x0A, 0xFF, 0x7F, 0xFF, 0x7F),
        frame(0x42, 3, 0, 0, 0, 0, 1), frame(0x42, 0, 0, 0, 0, 0, 4), frame(0x42, 0, 0, 0, 0), frame(0x42, 0x05, 0x3D, 0x11, 0x22, 0x33))
    private fun manager(cmd: Int = 0x30, lang: Int = 0x01, night: Int = 0b0000_0100, popUp: Int = 1) =
        frame(0x3D, cmd, lang, 0xA5, 0, 0, 0, night, 0, 0, 0, 0, 0, 0, 0x5A, 0, 0, popUp)
    private val managers = listOf(manager(), manager(lang = 0xFE, night = 0xFF), manager(lang = 3, night = 0), manager(lang = 0, night = 0b1111_0101),
        manager(lang = 0xFC, night = 0b0000_0010), frame(0x3D, 0x30, 1, 2, 3), frame(0x3D, 0x30, 1, 2, 3, 4, 5, 6))
    private val directions = mapOf(0 to "left_to_right", 1 to "right_to_left")
    private val quiets = mapOf(0 to "always", 2 to "except_training", 4 to "except_night", 6 to "except_training_or_night", 7 to "off")
    private fun raw(names: Map<Int, String>, v: Any?) = names.entries.firstOrNull { it.value == v }?.key ?: -1
    private fun profile(vararg v: Int) = ProfileCodec.flip(frame(0x45, *v))
    private val profiles = listOf(
        frame(0x45, 0x00, 0x97, 0xFE, 0x9B, 0xFF, 0x6F, 0xE6, 0xF8, 0xF6, 0xAA), frame(0x45, 0x01, 0x97, 0xFE, 0x9B, 0xFF, 0x6F, 0xE6, 0xF8, 0xF6, 0xAA),
        frame(0x45, 0x08, 0x97, 0xFE, 0x9B, 0xFF, 0x6F, 0xE6, 0xF8, 0xF6, 0xAA), profile(0x00, 0x70, 0x01, 0x70, 0x00, 0x90, 0x19, 0x01, 0x01),
        profile(0x00, 0x01, 0x70, 0x00, 0x70, 0x19, 0x90, 0x01, 0x01), profile(0x04, 0x67, 0x00, 0x54, 0x01, 0x85, 0x19, 0x12, 0x31),
        profile(0x0C, 0x70, 0x00, 0x60, 0x01, 0x00, 0x00, 0x00, 0x00), profile(0x00, 0x99, 0x99, 0x99, 0x99, 0x99, 0x99, 0x99, 0x99), frame(0x45, 1, 2, 3),
    )
    private val lists = listOf(frame(0x53, 1, 2, 3, 6, 7, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0), frame(0x53, 1, 2, 0, 9, 0, 0), frame(0x53, 14, 6, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 5, 5, 5),
        frame(0x53, 1, 2), frame(0x53), frame(0x53, 1, 99, 0))

    private fun time(v: Any) = (v as TimeOfDay).let { it.hour to it.minute }
    private val times = listOf<Any>(TimeOfDay(22, 30), TimeOfDay(7, 0), TimeOfDay(0, 0), TimeOfDay(23, 59), TimeOfDay(24, 0), TimeOfDay(5, 60))
    private val heartModes = listOf("off", "activities", "always")
    private val soundModes = listOf("off", "custom_per_event", "on")
    private val patterns = listOf("mute", "pattern_a", "pattern_b", "pattern_c")
    private val backgrounds = PhysicalSettingsCodec.TRAINING_BACKGROUNDS.map(Keys::word)
    private val items = WatchFaceCodec.ITEM_NAMES.map(Keys::word)

    private val oracles: List<Oracle> = listOf(
        Oracle(Keys.AUTO_LIGHT, LightSettingsCodec.AUTO_LIGHT_BYTES, LightSettingsCodec::autoLight, { f, v -> LightSettingsCodec.withAutoLight(f, v as Boolean) }, basics, listOf(true, false)),
        Oracle(Keys.TIME_FORMAT, LightSettingsCodec.AUTO_LIGHT_BYTES, { f -> if (f.size >= 3 && f[0] == 0x13.toByte()) (if (f[1].toInt() and 1 != 0) "24h" else "12h") else null },
            { f, v -> if (f.size >= 3 && f[0] == 0x13.toByte() && v in listOf("12h", "24h")) f.copyOf().also { it[1] = ((f[1].toInt() and 0xFE) or (if (v == "24h") 1 else 0)).toByte() } else null },
            basics, listOf("12h", "24h", "36h")),
        Oracle(Keys.LIGHT_DURATION, LightSettingsCodec.DURATION_BYTES, LightSettingsCodec::duration, { f, v -> LightSettingsCodec.withDuration(f, v as String) }, basics, listOf("short", "long", "medium")),
        Oracle(Keys.LENGTH_UNIT, BasicHealthFieldsCodec.FLAGS_BYTES, { f -> BasicHealthFieldsCodec.parse(f)?.unit?.let { if (it == LengthUnit.MILES) "miles" else "km" } },
            { f, v -> BasicHealthFieldsCodec.withUnit(f, if (v == "miles") LengthUnit.MILES else LengthUnit.KM) }, basics, listOf("km", "miles")),
        Oracle(Keys.STEP_REMINDER, BasicHealthFieldsCodec.FLAGS_BYTES, { f -> BasicHealthFieldsCodec.parse(f)?.stepReminder }, { f, v -> BasicHealthFieldsCodec.withStepReminder(f, v as Boolean) }, basics, listOf(true, false)),
        Oracle(Keys.HOURLY_SIGNAL, BasicHealthFieldsCodec.FLAGS_BYTES, { f -> BasicHealthFieldsCodec.parse(f)?.let { f[12].toInt() and 0x20 != 0 } },
            { f, v -> BasicHealthFieldsCodec.parse(f)?.let { f.copyOf().also { o -> o[12] = (if (v as Boolean) f[12].toInt() or 0x20 else f[12].toInt() and 0x20.inv()).toByte() } } }, basics, listOf(true, false)),
        // Wear detection: bit 0x40 of the same byte as the hourly signal, read and written only while the basic settings are readable.
        Oracle(Keys.WEAR_DETECTION, BasicHealthFieldsCodec.FLAGS_BYTES, { f -> BasicHealthFieldsCodec.parse(f)?.let { f[12].toInt() and 0x40 != 0 } },
            { f, v -> BasicHealthFieldsCodec.parse(f)?.let { f.copyOf().also { o -> o[12] = (if (v as Boolean) f[12].toInt() or 0x40 else f[12].toInt() and 0x40.inv()).toByte() } } },
            basics + listOf(basic(0b0110_0100)), listOf(true, false)),
        // Wrist side: bit 0x02 of the profile's flag byte (not inverted), in a profile frame of at least 10 bytes.
        Oracle(Keys.WRIST_SIDE, setOf(1), { f -> if (f.size >= 10 && f[0] == 0x45.toByte()) (if (f[1].toInt() and 0x02 != 0) "right" else "left") else null },
            { f, v -> if (f.size >= 10 && f[0] == 0x45.toByte() && v in listOf("left", "right")) f.copyOf().also { o -> o[1] = ((f[1].toInt() and 0x02.inv()) or (if (v == "right") 0x02 else 0)).toByte() } else null },
            profiles + listOf(frame(0x45, 0x02, 0x8A, 0xFE, 0xFF, 0xFE, 0x79, 0xE6, 0xFC, 0xDB, 0x00)), listOf("left", "right", "middle")),
        // Weight and energy unit: bits 0x08 and 0x10 of the profile's flag byte (not inverted); the numbers stay.
        Oracle(Keys.WEIGHT_UNIT, setOf(1), { f -> if (f.size >= 10 && f[0] == 0x45.toByte()) (if (f[1].toInt() and 0x08 != 0) "lb" else "kg") else null },
            { f, v -> if (f.size >= 10 && f[0] == 0x45.toByte() && v in listOf("kg", "lb")) f.copyOf().also { o -> o[1] = ((f[1].toInt() and 0x08.inv()) or (if (v == "lb") 0x08 else 0)).toByte() } else null },
            profiles + listOf(frame(0x45, 0x00, 0x8A, 0xFE, 0xFF, 0xFE, 0x79, 0xE6, 0xFC, 0xDB, 0x00)), listOf("kg", "lb", "st")),
        Oracle(Keys.ENERGY_UNIT, setOf(1), { f -> if (f.size >= 10 && f[0] == 0x45.toByte()) (if (f[1].toInt() and 0x10 != 0) "kj" else "kcal") else null },
            { f, v -> if (f.size >= 10 && f[0] == 0x45.toByte() && v in listOf("kcal", "kj")) f.copyOf().also { o -> o[1] = ((f[1].toInt() and 0x10.inv()) or (if (v == "kj") 0x10 else 0)).toByte() } else null },
            profiles + listOf(frame(0x45, 0x00, 0x8A, 0xFE, 0xFF, 0xFE, 0x79, 0xE6, 0xFC, 0xDB, 0x00)), listOf("kcal", "kj", "joule")),
        Oracle(Keys.NIGHT_START, BasicHealthFieldsCodec.NIGHT_BYTES, { f -> t(BasicHealthFieldsCodec.parse(f)?.nightStart) },
            { f, v -> BasicHealthFieldsCodec.parse(f)?.let { BasicHealthFieldsCodec.withNightWindow(f, time(v), it.nightEnd) } }, basics, times),
        Oracle(Keys.NIGHT_END, BasicHealthFieldsCodec.NIGHT_BYTES, { f -> t(BasicHealthFieldsCodec.parse(f)?.nightEnd) },
            { f, v -> BasicHealthFieldsCodec.parse(f)?.let { BasicHealthFieldsCodec.withNightWindow(f, it.nightStart, time(v)) } }, basics, times),
        Oracle(Keys.HR_MEASUREMENT, HeartRateSettingCodec.MODE_BYTES, { f -> HeartRateSettingCodec.parse(f)?.mode?.let(heartModes::get) },
            { f, v -> HeartRateSettingCodec.withMode(f, heartModes.indexOf(v)) }, hr, heartModes + "sometimes"),
        Oracle(Keys.BEDTIME, PhysicalSettingsCodec.BEDTIME_BYTES, { f -> t(PhysicalSettingsCodec.parse(f)?.bedtime) }, { f, v -> time(v).let { (h, m) -> PhysicalSettingsCodec.withBedtime(f, h, m) } }, physical, times),
        Oracle(Keys.WAKE_UP, PhysicalSettingsCodec.WAKE_BYTES, { f -> t(PhysicalSettingsCodec.parse(f)?.wakeUp) }, { f, v -> time(v).let { (h, m) -> PhysicalSettingsCodec.withWakeUp(f, h, m) } }, physical, times),
        Oracle(Keys.TRAINING_BACKGROUND, PhysicalSettingsCodec.BACKGROUND_BYTES, { f -> PhysicalSettingsCodec.parseBody(f)?.trainingBackground?.let(backgrounds::get) },
            { f, v -> PhysicalSettingsCodec.withTrainingBackground(f, backgrounds.indexOf(v)) }, physical, backgrounds + "olympic"),
        Oracle(Keys.HR_MAX, PhysicalSettingsCodec.MAX_HR_BYTES, { f -> PhysicalSettingsCodec.parseBody(f)?.maxHr }, { f, v -> PhysicalSettingsCodec.withMaxHeartRate(f, v as Int) }, physical, listOf(99, 100, 190, 230, 231)),
        Oracle(Keys.HR_RESTING, PhysicalSettingsCodec.RESTING_HR_BYTES, { f -> PhysicalSettingsCodec.parseBody(f)?.restingHr }, { f, v -> PhysicalSettingsCodec.withRestingHeartRate(f, v as Int) }, physical, listOf(29, 30, 60, 120, 121)),
        Oracle(Keys.VO2MAX, PhysicalSettingsCodec.VO2MAX_BYTES, { f -> PhysicalSettingsCodec.parseBody(f)?.vo2max }, { f, v -> PhysicalSettingsCodec.withVo2max(f, v as Int) }, physical, listOf(9, 10, 45, 90, 91)),
        Oracle(Keys.HR_MAX_BY_YOU, PhysicalSettingsCodec.BY_USER_BYTES, { f -> PhysicalSettingsCodec.parseBody(f)?.maxHrByUser },
            { f, v -> PhysicalSettingsCodec.withByUser(f, PhysicalSettingsCodec.Measured.MAX_HR, v as Boolean) }, physical, listOf(true, false)),
        Oracle(Keys.HR_RESTING_BY_YOU, PhysicalSettingsCodec.BY_USER_BYTES, { f -> PhysicalSettingsCodec.parseBody(f)?.restingHrByUser },
            { f, v -> PhysicalSettingsCodec.withByUser(f, PhysicalSettingsCodec.Measured.RESTING_HR, v as Boolean) }, physical, listOf(true, false)),
        Oracle(Keys.VO2MAX_BY_YOU, PhysicalSettingsCodec.BY_USER_BYTES, { f -> PhysicalSettingsCodec.parseBody(f)?.vo2maxByUser },
            { f, v -> PhysicalSettingsCodec.withByUser(f, PhysicalSettingsCodec.Measured.VO2MAX, v as Boolean) }, physical, listOf(true, false)),
        Oracle(Keys.STEP_GOAL, StepGoalCodec.BYTES, StepGoalCodec::parse, { f, v -> StepGoalCodec.withSteps(f, v as Int) }, steps, listOf(99, 100, 10_000, 12_345, 200_000, 200_001)),
        // The monthly running goal: little-endian after the step goal, read only while the step goal is readable.
        Oracle(Keys.MONTHLY_RUN_DISTANCE, setOf(6, 7, 8), { f -> if (f.size >= 10 && StepGoalCodec.parse(f) != null) le(f, 6, 3) else null },
            { f, v -> if (f.size >= 10 && StepGoalCodec.parse(f) != null && v as Int in 0..100000) putLe(f, 6, 3, v) else null }, steps + listOf(targets), listOf(0, 1000, 100000, 100001, -1)),
        Oracle(Keys.MONTHLY_RUN_TIME, setOf(9, 10), { f -> if (f.size >= 11 && StepGoalCodec.parse(f) != null) le(f, 9, 2) else null },
            { f, v -> if (f.size >= 11 && StepGoalCodec.parse(f) != null && v as Int in 0..60000) putLe(f, 9, 2, v) else null }, steps + listOf(targets), listOf(0, 600, 60000, 60001)),
        // Breathing length: byte 5 of the timer frame, written 2 to 20.
        Oracle(Keys.BREATHING_MINUTES, setOf(5), { f -> if (f.size >= 6 && f[0] == 0x18.toByte()) f[5].toInt() and 0xFF else null },
            { f, v -> if (f.size >= 6 && f[0] == 0x18.toByte() && v as Int in 2..20) f.copyOf().also { it[5] = v.toByte() } else null }, timers, listOf(1, 2, 3, 20, 21)),
        Oracle(Keys.SMART_ALARM_ON, SmartAlarmCodec.FLAG_BYTES, { f -> SmartAlarmCodec.parse(f)?.on }, { f, v -> SmartAlarmCodec.withOn(f, v as Boolean) }, smart, listOf(true, false)),
        Oracle(Keys.SMART_ALARM_SNOOZE, SmartAlarmCodec.FLAG_BYTES, { f -> SmartAlarmCodec.parse(f)?.snooze }, { f, v -> SmartAlarmCodec.withSnooze(f, v as Boolean) }, smart, listOf(true, false)),
        Oracle(Keys.SMART_ALARM_TIME, SmartAlarmCodec.TIME_BYTES, { f -> SmartAlarmCodec.parse(f)?.let { TimeOfDay(it.hour, it.minute) } },
            { f, v -> time(v).let { (h, m) -> SmartAlarmCodec.withTime(f, h, m) } }, smart, times),
        Oracle(Keys.SMART_ALARM_WINDOW, SmartAlarmCodec.WINDOW_BYTES, { f -> SmartAlarmCodec.parse(f)?.windowMinutes }, { f, v -> SmartAlarmCodec.withWindow(f, v as Int) }, smart, listOf(15, 20, 30, 45, 60, 90)),
        Oracle(Keys.FACE, WatchFaceCodec.FACE_BYTES, { f -> WatchFaceCodec.parse(f)?.face }, { f, v -> WatchFaceCodec.withFace(f, v as Int) }, face, listOf(0, 1, 2, 3, 4, 5)),
        Oracle(Keys.FACE_CUSTOM_ITEM, WatchFaceCodec.TOP_RIGHT_BYTES, { f -> WatchFaceCodec.parse(f)?.items?.get(WatchFaceCodec.TOP_RIGHT_SLOT - 1)?.let { items.getOrNull(it) } },
            { f, v -> WatchFaceCodec.withTopRight(f, items.indexOf(v)) }, face, items + "nothing"),
        Oracle(Keys.NOTIFICATION_SOUND, NotificationSoundCodec.MODE_BYTES, { f -> NotificationSoundCodec.parse(f)?.soundMode?.let(soundModes::getOrNull) },
            { f, v -> NotificationSoundCodec.withSoundMode(f, soundModes.indexOf(v)) }, sounds, soundModes + "loud"),
        Oracle(Keys.NOTIFICATION_VIBRATION, NotificationSoundCodec.MODE_BYTES, { f -> NotificationSoundCodec.parse(f)?.vibrationMode?.let(soundModes::getOrNull) },
            { f, v -> NotificationSoundCodec.withVibrationMode(f, soundModes.indexOf(v)) }, sounds, soundModes),
        Oracle(Keys.NOTIFICATION_PATTERN, NotificationSoundCodec.PATTERN_BYTES, { f -> NotificationSoundCodec.parse(f)?.pattern?.let(patterns::getOrNull) },
            { f, v -> NotificationSoundCodec.withPattern(f, patterns.indexOf(v)) }, sounds, patterns + "pattern_d"),
        Oracle(Keys.NOTIFICATION_LANGUAGE, NotificationManagerCodec.DIRECTION_BYTES, { f -> NotificationManagerCodec.parse(f)?.direction?.let(directions::get) },
            { f, v -> NotificationManagerCodec.withTextDirection(f, raw(directions, v)) }, managers, directions.values + "top_to_bottom"),
        Oracle(Keys.NOTIFICATION_OFF_AT_NIGHT, NotificationManagerCodec.QUIET_BYTES, { f -> NotificationManagerCodec.parse(f)?.quiet?.let(quiets::get) },
            { f, v -> NotificationManagerCodec.withQuiet(f, raw(quiets, v)) }, managers, quiets.values + "sometimes"),
        Oracle(Keys.HEIGHT_CM, ProfileCodec.BYTES, { f -> ProfileCodec.parse(f)?.heightCm },
            { f, v -> ProfileCodec.parse(f)?.let { p -> ProfileCodec.withHeightAndWeight(f, if (p.imperialLength) Math.round((v as Int) / 2.54).toInt() else v as Int, p.weight) } },
            profiles, listOf(99, 100, 170, 183, 250, 251)),
        Oracle(Keys.WEIGHT_KG, ProfileCodec.BYTES, { f -> ProfileCodec.parse(f)?.weightKg },
            { f, v -> ProfileCodec.parse(f)?.let { p -> ProfileCodec.withHeightAndWeight(f, p.height, if (p.imperialLength) Math.round((v as Int) * 2.2046226).toInt() else v as Int) } },
            profiles, listOf(19, 20, 70, 300, 301)),
        Oracle(Keys.BIRTH_DATE, ProfileCodec.BIRTH_BYTES,
            { f -> ProfileCodec.parse(f)?.let { p -> if (p.birthYear != null && p.birthMonth != null && p.birthDay != null) "%04d-%02d-%02d".format(p.birthYear, p.birthMonth, p.birthDay) else null } },
            { f, v -> (v as String).split("-").map(String::toInt).let { (y, m, d) -> ProfileCodec.withBirthDate(f, y, m, d) } }, profiles, listOf("1990-04-21", "2000-02-29", "2001-02-29", "1899-12-31")),
        Oracle(Keys.SEX, ProfileCodec.SEX_BYTES, { f -> ProfileCodec.parse(f)?.let { if (it.female) "female" else "male" } }, { f, v -> ProfileCodec.withFemale(f, v == "female") }, profiles, listOf("male", "female")),
    ) + listOf(1, 2, 6, 14).map { code ->
        val name = mapOf(1 to "running", 2 to "walking", 6 to "gym_workout", 14 to "interval_timer").getValue(code)
        Oracle(Key.of<Boolean>("activities.$name"), (1..ActivityListCodec.MAX).toSet(),
            { f -> if (ActivityListCodec.layoutOk(f)) ActivityListCodec.parse(f)?.let { code in it } else null },
            { f, v -> ActivityListCodec.parse(f)?.let { ActivityListCodec.encode(f, ActivityListCodec.toggle(it, code, v as Boolean)) } }, lists, listOf(true, false))
    }

    private fun hex(b: ByteArray?) = b?.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }

    @Test fun everySettingGivesTheOldCodecsValuesAndBytes() {
        for (o in oracles) {
            val s = assertNotNull("no setting for ${o.key}", driver.frameSetting(o.key.id)).let { driver.frameSetting(o.key.id)!! }
            if (o.key == Keys.NIGHT_START || o.key == Keys.NIGHT_END) {
                // The old write sends the whole window; the data file changes only its own half (the other half is written as it was).
                assertTrue("${o.key}", o.touched.containsAll(s.touched))
            } else {
                assertEquals("${o.key} touched", o.touched, s.touched)
            }
            for (f in o.frames) {
                val wanted = runCatching { o.read(f) }.getOrNull()
                assertEquals("${o.key} read of ${hex(f)}", wanted, s.decode(f))
                for (v in o.values) {
                    val old = runCatching { o.write(f, v) }.getOrNull()
                    assertEquals("${o.key} = $v on ${hex(f)}", hex(old), hex(s.encode(f, v)))
                }
            }
        }
    }

    @Test fun everyDataFileSettingAndCodeKeyIsTested() {
        val tested = oracles.map { it.key.id }.toSet()
        val frameKeys = file.settings.values.filter { it.type != "records" && it.key != "sound.mode" }.map { it.key } +
            file.capabilities.filter { it.startsWith("profile.") || it.startsWith("activities.") }
        assertEquals(frameKeys.toSet() - tested, emptySet<String>())
    }

    @Test fun aValueSetByHandGoesBackToTheWatch() {
        // Resting heart rate set to 40 by hand (flag 0x02), highest heart rate set too (0x01).
        val f = frame(0x4F, 3, 23, 15, 6, 45, 0b011, 190, 40, 45)
        val s = driver.frameSetting(Keys.HR_RESTING_BY_YOU.id)!!
        assertEquals(true, s.decode(f))
        assertEquals(false, driver.frameSetting(Keys.VO2MAX_BY_YOU.id)!!.decode(f))
        assertEquals(hex(frame(0x4F, 3, 23, 15, 6, 45, 0b001, 190, 40, 45)), hex(s.encode(f, false)))
        assertEquals(hex(s.encode(f, false)), hex(PhysicalSettingsCodec.withAuto(f, PhysicalSettingsCodec.Measured.RESTING_HR)))
    }

    /** No watch of the family has a weekday language: no model lists it, and its byte (0x13 byte 5) goes back as read. */
    @Test fun noModelHasAWeekdayLanguage() {
        for (m in listOf("GBX-H5600", "DW-H5600", "GM-H5600", "GBD-H2000", "DW-GH5600")) {
            assertTrue(m, Keys.WEEKDAY_LANGUAGE.id !in Drivers.capabilities("CASIO $m"))
        }
        assertEquals(null, driver.frameSetting(Keys.WEEKDAY_LANGUAGE.id))
        val f = frame(0x13, 0x05, 0, 0, 0, 3, 0, 0, 0, 0, 0, 0, 0b0000_0011, 0x16, 0, 0x09, 0x1E)
        assertEquals(3, driver.frameSetting(Keys.TIME_FORMAT.id)!!.encode(f, "12h")!![5].toInt())
        assertEquals(3, driver.frameSetting(Keys.LENGTH_UNIT.id)!!.encode(f, "km")!![5].toInt())
    }

    @Test fun theNotificationManagerIsReadBackWithItsReadCommand() {
        val s = driver.frameSetting(Keys.NOTIFICATION_LANGUAGE.id)!!
        val before = manager()
        val written = s.encode(before, "left_to_right")!!
        assertEquals(NotificationManagerCodec.DIRECTION_CHANGED, written[1].toInt())
        assertArrayEquals(NotificationManagerCodec.expectedBack(before, written), s.expectedBack(before, written))
        assertArrayEquals(before, s.encode(before, "right_to_left")) // the same value: nothing to write
        val night = driver.frameSetting(Keys.NOTIFICATION_OFF_AT_NIGHT.id)!!
        assertEquals(NotificationManagerCodec.QUIET_CHANGED, night.encode(before, "off")!![1].toInt())
        // A direction the file does not know (2) reads as unknown and is not written over; the quiet setting of the same frame still works.
        val unknownDirection = manager(lang = 2, night = 0b0000_0110)
        assertEquals(null, s.decode(unknownDirection))
        assertEquals(null, s.encode(unknownDirection, "left_to_right"))
        assertEquals("except_training_or_night", night.decode(unknownDirection))
        assertEquals(0b0000_0111, night.encode(unknownDirection, "off")!![7].toInt())
    }

    @Test fun theActivityListIsComparedOnItsSlotsOnly() {
        val s = driver.frameSetting("activities.running")!!
        val a = frame(0x53, 1, 2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1)
        val b = frame(0x53, 1, 2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 9)
        assertEquals(ActivityListCodec.sameSlots(a, b), s.matches(a, b))
        assertTrue(!s.matches(a, frame(0x53, 2, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1)))
    }

    @Test fun aBadFileIsRefusedWithItsReason() {
        val text = File("src/main/resources/" + Drivers.H5600_FILE).readText()
        fun refused(from: String, to: String): String? = DataFile.load(text.replaceFirst(from, to)).exceptionOrNull()?.message
        assertTrue(refused(""""key": "steps.goal", "type": "uint"""", """"key": "steps.goal", "type": "uint", "write_over_unknown": true""")!!.contains("write_over_unknown"))
        assertTrue(refused(""""valid_with": ["sleep.wake_up"]""", """"valid_with": ["smart_alarm.time"]""")!!.contains("same frame"))
        assertTrue(refused(""""on_write_set": {"6": "0x01"}""", """"on_write_set": {"0": "0x01"}""")!!.contains("code byte"))
        assertTrue(refused(""""settable": ["steps"""", """"settable": ["nothing"""")!!.contains("settable"))
    }

    /** A watch in memory, written through the library's real checked writer. */
    private class FakeConnection(override val name: String, val frames: MutableMap<Int, ByteArray>, val answer: (ByteArray) -> ByteArray = { it }) : WatchConnection {
        override val state: StateFlow<LinkState> = MutableStateFlow(LinkState.READY)
        var writes = 0
        override suspend fun readFrame(code: Int): ByteArray? = frames[code]?.copyOf()
        override suspend fun modify(
            code: Int, touched: Set<Int>, expectedBack: (ByteArray, ByteArray) -> ByteArray, matches: (ByteArray, ByteArray) -> Boolean, change: (ByteArray) -> ByteArray?,
        ): SettingWriteResult = SafeSettingWrite(::readFrame, { f -> writes++; frames[f[0].toInt() and 0xFF] = answer(f) }).update(code, touched, expectedBack, matches, change)
    }

    @Test fun getAndSetGoThroughTheCheckedWriteForEveryKind() = runTest {
        val watch = FakeConnection("CASIO DW-H5600", mutableMapOf(0x13 to basic(), 0x4F to frame(0x4F, 3, 23, 15, 6, 45, 0, 0, 60, 45), 0x45 to profiles[0], 0x53 to lists[0], 0x3D to manager()),
            answer = { f -> if (f[0].toInt() == 0x3D) f.copyOf().also { it[1] = 0x30 } else f })
        val bound = DriverEngine(DriverRegistry(listOf(driver), discovered = { emptyList() })).bind(watch)
        assertEquals(DriverResult.Ok(TimeOfDay(22, 30)), bound.get(Keys.NIGHT_START))
        assertEquals(DriverResult.Ok(Unit), bound.set(Keys.NIGHT_START, TimeOfDay(23, 0)))
        assertEquals(DriverResult.Ok(TimeOfDay(6, 15)), bound.get(Keys.NIGHT_END))
        assertEquals(DriverResult.Ok(0), bound.get(Keys.HR_MAX)) // read whatever it is, as the old codec
        assertEquals(DriverResult.Ok(Unit), bound.set(Keys.HR_MAX, 185))
        assertArrayEquals(frame(0x4F, 3, 23, 15, 6, 45, 1, 185, 60, 45), watch.frames[0x4F])
        assertTrue(bound.set(Keys.HR_MAX, 250) is DriverResult.Failed)
        assertEquals(DriverResult.Ok(Unit), bound.set(Keys.HEIGHT_CM, 180))
        assertEquals(DriverResult.Ok(180), bound.get(Keys.HEIGHT_CM))
        assertEquals(DriverResult.Ok(Unit), bound.set(Keys.activity("Interval timer"), true))
        assertEquals(DriverResult.Ok(true), bound.get(Keys.activity("Interval timer")))
        assertEquals(DriverResult.Ok(Unit), bound.set(Keys.NOTIFICATION_LANGUAGE, "left_to_right")) // read back with 30, compared as the watch answers
        assertEquals(DriverResult.Ok("left_to_right"), bound.get(Keys.NOTIFICATION_LANGUAGE))
        val before = watch.writes
        assertEquals(DriverResult.Ok(Unit), bound.set(Keys.NOTIFICATION_LANGUAGE, "left_to_right"))
        assertEquals(before, watch.writes) // unchanged: nothing written
        assertTrue(bound.set(Keys.FACE, 4) is DriverResult.Unsupported) // a DW-H5600 has 3 faces
    }

    /** The hourly signal is bit 5 of the flags byte of 0x13; the unit, the step reminder and the night window stay. */
    @Test fun theHourlySignalChangesOnlyItsBit() {
        val s = driver.frameSetting(Keys.HOURLY_SIGNAL.id)!!
        // As the GBX-H5600 sent it on 1 Dec 2026: signal off, night 22:00 to 09:30.
        val f = frame(0x13, 0x05, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0b0000_0011, 0x16, 0, 0x09, 0x1E)
        assertEquals(false, s.decode(f))
        val on = s.encode(f, true)!!
        assertEquals(0b0010_0011, on[12].toInt())
        for (i in f.indices) if (i != 12) assertEquals("byte $i", f[i], on[i])
        assertEquals(true, s.decode(on))
        assertEquals(true, driver.frameSetting(Keys.STEP_REMINDER.id)!!.decode(on))
        assertEquals("miles", driver.frameSetting(Keys.LENGTH_UNIT.id)!!.decode(on))
        assertEquals(TimeOfDay(22, 0), driver.frameSetting(Keys.NIGHT_START.id)!!.decode(on))
        assertArrayEquals(f, s.encode(on, false))
    }

    /** The alarm slots: each frame from its own read, only the slots' fields and fixed byte change, as the old writer where nothing else is set. */
    @Test fun alarmsAreWrittenPerFrameFromAFreshRead() = runTest {
        val unknown = frame(0x16, 0x48, 0x40, 8, 0, 0x01, 0x40, 9, 15, 0x00, 0x40, 10, 30)
        val watch = FakeConnection("CASIO DW-H5600", mutableMapOf(0x15 to frame(0x15, 0x00, 0x40, 6, 0), 0x16 to unknown))
        val bound = DriverEngine(DriverRegistry(listOf(driver), discovered = { emptyList() })).bind(watch)
        assertEquals(DriverResult.Ok(listOf(AlarmSlot(6, 0, false), AlarmSlot(8, 0, true), AlarmSlot(9, 15, false), AlarmSlot(10, 30, false))), bound.get(Keys.ALARMS))
        val slots = listOf(AlarmSlot(7, 30, true, oneTime = true), AlarmSlot(8, 0, true, oneTime = true), AlarmSlot(9, 15, false, oneTime = true), AlarmSlot(10, 45, true, hourlyChime = true))
        // The hourly signal is not an alarm field in this family (0x13 holds it): a slot that asks for it writes no bit for it.
        assertEquals(DriverResult.Ok(Unit), bound.set(Keys.ALARMS, slots))
        // As the old writer: no "one time" on the first alarm or on one that is off.
        val old = listOf(Alarm(7, 30, true), Alarm(8, 0, true, oneTime = true), Alarm(9, 15, false), Alarm(10, 45, true))
        assertArrayEquals(AlarmsIO.fromJsonAlarmFirstAlarm(JSONObject(Gson().toJson(old[0]))), watch.frames[0x15])
        val oldRest = AlarmsIO.fromJsonAlarmSecondaryAlarms(JSONArray().also { a -> old.forEach { a.put(JSONObject(Gson().toJson(it))) } })
        // The bits the old writer does not know (0x08 of alarm 2, 0x01 of alarm 3) stay as the watch had them.
        assertArrayEquals(oldRest.copyOf().also { it[1] = (it[1].toInt() or 0x08).toByte(); it[5] = (it[5].toInt() or 0x01).toByte() }, watch.frames[0x16])
        assertEquals(2, watch.writes)
        assertEquals(DriverResult.Ok(HourMinute.slots(old)), bound.get(Keys.ALARMS))
        assertEquals(DriverResult.Ok(Unit), bound.set(Keys.ALARMS, slots))
        assertEquals(2, watch.writes) // the same slots again: nothing written
        assertTrue(bound.set(Keys.ALARMS, listOf(AlarmSlot(24, 0, true))) is DriverResult.Failed)
        assertEquals(2, watch.writes)
    }

    /** The real watch (frames as it sent them) answers 00 in the fixed byte and keeps it 00: a write is still checked, only the changed frame is written. */
    @Test fun alarmsWriteWhenTheWatchKeepsItsFixedByte() = runTest {
        val zeroFixed: (ByteArray) -> ByteArray = { f ->
            f.copyOf().also { out -> (if (f[0].toInt() == 0x15) listOf(2) else listOf(2, 6, 10)).forEach { out[it] = 0 } }
        }
        val a15 = frame(0x15, 0x00, 0x00, 0x0C, 0x00)
        val a16 = frame(0x16, 0x00, 0x00, 0x0C, 0x00, 0x00, 0x00, 0x0C, 0x00, 0x40, 0x00, 0x08, 0x03, 0x00, 0x00, 0x00, 0x00)
        val watch = FakeConnection("CASIO DW-H5600", mutableMapOf(0x15 to a15, 0x16 to a16), answer = zeroFixed)
        val bound = DriverEngine(DriverRegistry(listOf(driver), discovered = { emptyList() })).bind(watch)
        val slots = (bound.get(Keys.ALARMS) as DriverResult.Ok).value
        assertEquals(AlarmSlot(8, 3, true), slots[3])
        assertEquals(DriverResult.Ok(Unit), bound.set(Keys.ALARMS, slots.take(3) + slots[3].copy(enabled = false)))
        assertEquals(1, watch.writes) // only 0x16
        assertArrayEquals(a15, watch.frames[0x15])
        assertArrayEquals(frame(0x16, 0x00, 0x00, 0x0C, 0x00, 0x00, 0x00, 0x0C, 0x00, 0x00, 0x00, 0x08, 0x03, 0x00, 0x00, 0x00, 0x00), watch.frames[0x16])
        assertEquals(AlarmSlot(8, 3, false), (bound.get(Keys.ALARMS) as DriverResult.Ok).value[3])

        // A field the watch did not keep is still a failure.
        val stubborn = FakeConnection("CASIO DW-H5600", mutableMapOf(0x15 to a15, 0x16 to a16), answer = { f -> zeroFixed(f).also { it[3] = 0x0C } })
        val bound2 = DriverEngine(DriverRegistry(listOf(driver), discovered = { emptyList() })).bind(stubborn)
        assertTrue(bound2.set(Keys.ALARMS, listOf(AlarmSlot(6, 0, false)) + slots.drop(1)) is DriverResult.Failed)
    }

    private object HourMinute {
        fun slots(alarms: List<Alarm>) = alarms.map { AlarmSlot(it.hour, it.minute, it.enabled, it.oneTime, it.hasHourlyChime) }
    }

    /** The time is code on the link: a connection without it is refused before anything is sent; the keys with an index share one capability. */
    @Test fun timeKeysNeedTheLinkAndShareTheirCapability() = runTest {
        val watch = FakeConnection("CASIO GBX-H5600", mutableMapOf())
        val bound = DriverEngine(DriverRegistry(listOf(driver), discovered = { emptyList() })).bind(watch)
        assertTrue(bound.has(Keys.TIME) && bound.has(Keys.HOME_TIME) && bound.has(Keys.worldCity(1)) && bound.has(Keys.dstWatchState(0)))
        for (r in listOf(bound.set(Keys.TIME, TimeSync("Europe/Brussels", offsetMs = 250)), bound.get(Keys.HOME_TIME), bound.get(Keys.worldCity(0)), bound.get(Keys.dstWatchState(0)))) {
            assertTrue(r.toString(), r is DriverResult.Unsupported && r.reason.contains("link engine"))
        }
        assertTrue(bound.get(Keys.dstWatchState(3)) is DriverResult.Unsupported)
        assertTrue(bound.get(Keys.TIME) is DriverResult.Unsupported)
        assertEquals(0, watch.writes)
        assertEquals("time.world_cities", Keys.capabilityOf(Keys.worldCity(5).id))
        assertEquals("time.sync", Keys.capabilityOf(Keys.TIME.id))
    }

    /** Health data: the transfers are code on the link (refused here, nothing sent); 0x28 is a plain read; each watch read's copy is an event of its watch. */
    @Test fun healthKeysAndTheWatchDataCopies() = runTest {
        val condition = frame(0x28, 6, 21, 0, 0, 0, 0, 1, 0, 0)
        val watch = FakeConnection("CASIO DW-H5600", mutableMapOf(0x28 to condition))
        val bound = DriverEngine(DriverRegistry(listOf(driver), discovered = { emptyList() })).bind(watch)
        assertArrayEquals(condition, (bound.get(Keys.CONDITION) as DriverResult.Ok).value)
        for (k in listOf(Keys.LIFELOG, Keys.LIFELOG_PEEK, Keys.SLEEP, Keys.WORKOUTS)) {
            val r = bound.get(k)
            assertTrue("$k $r", bound.has(k) && r is DriverResult.Unsupported && r.reason.contains("link engine"))
        }
        assertEquals(0, watch.writes)
        val got = mutableListOf<WatchEvent>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { bound.events.collect { got += it } }
        testScheduler.runCurrent()
        WatchDataTap.emit(WatchDataTap.Read("setting", byteArrayOf(0x13), null, code = 0x13, model = "CASIO DW-H5600"))
        WatchDataTap.emit(WatchDataTap.Read("setting", byteArrayOf(0x13), null, code = 0x13, model = "CASIO GW-B5600"))
        WatchDataTap.emit(WatchDataTap.Read("workout", byteArrayOf(1), null))
        testScheduler.runCurrent()
        job.cancel()
        val data = got.filterIsInstance<WatchEvent.Data>()
        assertEquals(listOf("setting", "workout"), data.map { (it.value as WatchDataTap.Read).kind })
        assertTrue(data.all { it.kind == Keys.WATCH_DATA })
    }

    /** The notification text and the connection's button are code on the link: refused before anything is sent without it. */
    @Test fun notificationsAndTheButtonNeedTheLink() = runTest {
        val watch = FakeConnection("CASIO GBX-H5600", mutableMapOf())
        val bound = DriverEngine(DriverRegistry(listOf(driver), discovered = { emptyList() })).bind(watch)
        val n = org.avmedia.gshockapi.AppNotification(org.avmedia.gshockapi.NotificationType.GENERIC, "20261128T080000", "App", "Title", "Text")
        for (r in listOf(bound.set(Keys.NOTIFICATION, n), bound.get(Keys.BUTTON))) {
            assertTrue(r.toString(), r is DriverResult.Unsupported && r.reason.contains("link engine"))
        }
        assertTrue(bound.set(Keys.BUTTON, "LOWER_RIGHT") is DriverResult.Unsupported)
        assertEquals(0, watch.writes)
    }

    /** What an app asks the driver instead of the model table gives the same answer for every model of the file. */
    @Test fun theDriversCapabilitiesAgreeWithTheModelTable() {
        for (m in file.models) {
            val name = "CASIO ${m.name}"
            val info = org.avmedia.gshockapi.WatchInfo.infoFor(name)
            val caps = Drivers.capabilities(name)
            fun has(k: Key<*>) = Keys.capabilityOf(k.id) in caps
            assertEquals(name, info.hasAutoLight, has(Keys.AUTO_LIGHT))
            assertEquals(name, info.hasLight, has(Keys.LIGHT_DURATION))
            assertEquals(name, info.hasBatteryLevel, has(Keys.BATTERY))
            assertEquals(name, info.worldCities, has(Keys.worldCity(0)))
            assertEquals(name, info.hasHomeTime, has(Keys.HOME_TIME))
            assertEquals(name, info.hasStepCounter, has(Keys.STEPS_TODAY))
            assertEquals(name, info.alarmCount > 0, has(Keys.ALARMS))
            assertEquals(name, info.alarmCount, Drivers.alarmCount(name))
            assertTrue(name, has(Keys.LIFELOG) && has(Keys.LIFELOG_PEEK))
        }
        assertNull(Drivers.alarmCount("CASIO GSR-H1000"))
    }

    @Test fun theLibraryFindsItsOwnFile() {
        assertTrue(Drivers.driverFor("CASIO GBX-H5600") is H5600Driver)
        assertTrue(Drivers.driverFor("CASIO GSR-H1000") is ProtocolDriver) // GENERIC: its protocol family, no data file
        assertNull(Drivers.driverFor(""))
        assertEquals(4, Drivers.faceCount("CASIO GBX-H5600"))
        assertEquals(3, Drivers.faceCount("CASIO DW-H5600"))
        assertTrue("face.tide" in Drivers.capabilities("CASIO GBX-H5600") && "face.tide" !in Drivers.capabilities("CASIO GM-H5600"))
        assertEquals(emptySet<String>(), Drivers.capabilities("CASIO GSR-H1000"))
    }
}
