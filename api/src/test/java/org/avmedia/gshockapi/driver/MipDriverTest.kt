package org.avmedia.gshockapi.driver

import com.google.gson.Gson
import com.google.gson.JsonParser
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.avmedia.gshockapi.AppNotification
import org.avmedia.gshockapi.NotificationType
import org.avmedia.gshockapi.WatchInfo
import org.avmedia.gshockapi.io.AlarmsIO
import org.avmedia.gshockapi.io.AlarmsIOFunctional
import org.avmedia.gshockapi.io.SafeSettingWrite
import org.avmedia.gshockapi.io.SettingWriteResult
import org.avmedia.gshockapi.io.SettingsIOFunctional
import org.avmedia.gshockapi.io.TimeAdjustmentIOFunctional
import org.avmedia.gshockapi.link.LinkState
import org.avmedia.gshockapi.model.Alarm
import org.avmedia.gshockapi.model.Settings
import org.avmedia.gshockapi.protocols.MipProtocol
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The GW-BX5600 through the MIP family file (mip.json) and [GmwDriver], against today's code for this model
 * (WatchInfo GW_BX5600, MipProtocol: StandardProtocol's settings, time adjustment and alarm code, its own time sync)
 * as the oracle: the frames the old encoders make and the values the old decoders give. Other models keep their driver.
 */
class MipDriverTest {
    private val name = "CASIO GW-BX5600"
    private val familyText = File("src/main/resources/" + Drivers.MIP_FILE).readText()
    private val driver = Drivers.driverFor(name) as GmwDriver
    private val file = driver.file
    private val info = WatchInfo.infoFor(name)

    private fun hex(b: ByteArray?) = b?.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
    private fun bytes(s: String) = s.split(" ").map { it.toInt(16).toByte() }.toByteArray()
    private fun frame(code: Int, vararg values: Int) = byteArrayOf(code.toByte()) + values.map { it.toByte() }.toByteArray()
    private fun setting(key: Key<*>) = driver.frameSetting(key.id)!!

    // ---- Profile and wiring ----

    @Test fun theProfileIsTheModelTables() {
        assertEquals(WatchInfo.WatchModel.GW_BX5600, WatchInfo.resolvedFor(name).first)
        assertEquals("mip", driver.id)
        assertEquals("mip", file.family)
        assertFalse(file.keepsConnection)
        val bound = Drivers.bind(NoLink(name))
        fun has(k: Key<*>) = bound.has(k)
        assertEquals(info.alarmCount, Drivers.alarmCount(name))
        assertEquals(info.hasAutoLight, has(Keys.AUTO_LIGHT))
        assertFalse(info.hasReminders)
        assertFalse(has(Keys.REMINDERS))
        assertEquals(info.hasMultipleFonts, has(Keys.FONT))
        assertEquals(info.hasBatteryLevel, has(Keys.BATTERY))
        assertEquals(info.hasTemperature, has(Keys.TEMPERATURE))
        assertEquals(info.worldCities, has(Keys.worldCity(5)))
        assertEquals(info.hasHomeTime, has(Keys.HOME_TIME) && has(Keys.dstWatchState(4)))
        assertEquals(info.hasTimeAdjustment, has(Keys.TIME_ADJUSTMENT))
        assertEquals(info.hasTimeAdjustmentMinutes, has(Keys.TIME_ADJUSTMENT_MINUTES))
        assertEquals(info.hasOperationTone, has(Keys.BUTTON_TONE))
        assertEquals(info.hasPowerSavingMode, has(Keys.POWER_SAVING))
        assertEquals(info.hasTimeFormat, has(Keys.TIME_FORMAT))
        assertEquals(info.hasDateFormat, has(Keys.DATE_FORMAT))
        assertEquals(info.weekLanguageSupported, has(Keys.WEEKDAY_LANGUAGE))
        assertEquals(info.alwaysConnected, file.keepsConnection)
        assertTrue(has(Keys.TIME) && has(Keys.HOURLY_SIGNAL) && has(Keys.ALARMS) && has(Keys.LIGHT_DURATION) && has(Keys.BUTTON))
        // The hourly signal is the first alarm's bit, as today (no chime in the settings, no vibration).
        assertTrue(info.hasHourlyChime && !info.chimeInSettings && !info.vibrate && !info.findButtonUserDefined)
        // No health and no notifications (the table's hasAppNotifications is its default, see the notification test).
        for (k in listOf(Keys.LIFELOG, Keys.STEPS_TODAY, Keys.SLEEP, Keys.WORKOUTS, Keys.NOTIFICATION, Keys.CONDITION)) assertFalse("$k", has(k))
        // The facts written in the file are the model table's.
        val facts = JsonParser.parseString(familyText).asJsonObject.getAsJsonObject("facts")
        assertEquals(info.alarmCount, facts.get("alarm_count").asInt)
        assertEquals(info.worldCitiesCount, facts.get("world_cities").asInt)
        assertEquals(info.dstCount, facts.get("dst_states").asInt)
        assertEquals(info.batteryLevelLowerLimit, facts.getAsJsonObject("battery").get("min").asInt)
        assertEquals(info.batteryLevelUpperLimit, facts.getAsJsonObject("battery").get("max").asInt)
        val light = facts.getAsJsonObject("light_durations")
        assertEquals(listOf(info.shortLightDuration, info.longLightDuration), listOf(light.get("short").asString, light.get("long").asString))
        assertEquals(17, info.settingsSize)
    }

    @Test fun everyKeyOfTheOldProtocolDriverIsStillOfferedButNotifications() {
        val old = ProtocolDriver("mip", MipProtocol).capabilitiesOf(name)
        assertTrue(old.isNotEmpty())
        assertEquals(emptySet<String>(), old - Keys.NOTIFICATION.id - Drivers.capabilities(name))
        assertTrue(Keys.NOTIFICATION.id in old)
    }

    @Test fun theDriverIsChosenByModelAndOthersKeepTheirs() {
        assertTrue(Drivers.driverFor(name) is GmwDriver)
        val others = mapOf(
            "CASIO GW-B5600" to "gmw", "CASIO GA-B2100" to "standard", "CASIO ECB-30" to "ecb",
            "CASIO GMW-B5000" to "gmw", "CASIO MRG-B5000" to "gmw", "CASIO GCW-B5000" to "gmw", "CASIO GMW-BZ5000" to "gmw",
            "CASIO MTG-B1000" to "mtg", "CASIO MTG-B3000" to "mtg", "CASIO OCW-S400" to "ocw",
            "CASIO DW-H5600" to "h5600", "CASIO GBX-H5600" to "h5600",
        )
        for ((other, id) in others) {
            assertEquals(other, id, Drivers.driverFor(other)?.id)
            assertNotEquals(other, MipProtocol, WatchInfo.resolvedFor(other).second)
        }
        assertNull(Drivers.driverFor("CASIO GW-BX5600X"))
        assertNull(Drivers.driverFor("CASIO GW-BX56"))
    }

    @Test fun theSettingsAreTheGmwBz5000sOnTheSameFlags() {
        // The model table differs only in the battery range and the unused hasNewTimeFormat: the same frames.
        val bz = WatchInfo.infoFor("CASIO GMW-BZ5000")
        assertEquals(bz.copy(model = info.model, batteryLevelLowerLimit = 14, hasNewTimeFormat = true, protocol = MipProtocol), info)
        val bzFile = (Drivers.driverFor("CASIO GMW-BZ5000") as GmwDriver).file
        assertEquals(bzFile.settings.keys, file.settings.keys)
        for (k in file.settings.keys) assertEquals(k, bzFile.settings[k], file.settings[k])
        assertEquals(bzFile.capabilities, file.capabilities)
    }

    // ---- Settings (0x13): the old encoder's frames, the old decoder's values ----

    private class Field(val key: Key<*>, val values: List<Any>, val get: (Settings) -> Any, val put: (Settings, Any) -> Settings)

    private val languages = listOf("English", "Spanish", "French", "German", "Italian", "Russian")
    private val fields = listOf(
        Field(Keys.TIME_FORMAT, listOf("12h", "24h"), { it.timeFormat }, { s, v -> s.copy(timeFormat = v as String) }),
        Field(Keys.POWER_SAVING, listOf(true, false), { it.powerSavingMode }, { s, v -> s.copy(powerSavingMode = v as Boolean) }),
        Field(Keys.AUTO_LIGHT, listOf(true, false), { it.autoLight }, { s, v -> s.copy(autoLight = v as Boolean) }),
        Field(Keys.BUTTON_TONE, listOf(true, false), { it.buttonTone }, { s, v -> s.copy(buttonTone = v as Boolean) }),
        // The old decoder names long "4s"; this model's app values are 1.5 s and 3 s, which the old encoder takes.
        Field(Keys.LIGHT_DURATION, listOf("short", "long"), { if (it.lightDuration == "4s" || it.lightDuration == "3s") "long" else "short" },
            { s, v -> s.copy(lightDuration = if (v == "long") "3s" else "1.5s") }),
        Field(Keys.DATE_FORMAT, listOf("mm_dd", "dd_mm"), { if (it.dateFormat == "DD:MM") "dd_mm" else "mm_dd" },
            { s, v -> s.copy(dateFormat = if (v == "dd_mm") "DD:MM" else "MM:DD") }),
        Field(Keys.WEEKDAY_LANGUAGE, languages.map { it.lowercase() }, { it.language.lowercase() },
            { s, v -> s.copy(language = languages.first { it.lowercase() == v }) }),
        Field(Keys.FONT, listOf("standard", "classic"), { it.font.lowercase() }, { s, v -> s.copy(font = if (v == "classic") "Classic" else "Standard") }),
    )

    private fun oldFrame(s: Settings): ByteArray = SettingsIOFunctional.encode(JSONObject(Gson().toJson(s)), info)

    private fun oldRead(f: ByteArray): Settings? = SettingsIOFunctional.decode(hex(f)!!, info).getOrNull()

    private val combos: List<Settings> = buildList {
        for (tf in listOf("12h", "24h")) for (ps in listOf(true, false)) for (al in listOf(true, false)) for (bt in listOf(true, false))
            for (ld in listOf("1.5s", "3s")) for (df in listOf("MM:DD", "DD:MM")) for (lang in languages) for (font in listOf("Standard", "Classic")) {
                add(Settings(timeFormat = tf, powerSavingMode = ps, autoLight = al, buttonTone = bt, lightDuration = ld, dateFormat = df, language = lang, font = font))
            }
    }

    @Test fun everySettingWritesTheOldEncodersFrame() {
        for (s in combos) {
            val before = oldFrame(s)
            assertEquals(17, before.size)
            for (f in fields) {
                val codec = setting(f.key)
                assertEquals("${f.key} read of ${hex(before)}", f.get(s), codec.decode(before))
                for (v in f.values) {
                    val wanted = oldFrame(f.put(s, v))
                    assertEquals("${f.key} = $v on ${hex(before)}", hex(wanted), hex(codec.encode(before, v)))
                }
            }
        }
    }

    @Test fun everySettingReadsAsTheOldDecoderOnAnyFrame() {
        val r = java.util.Random(5600)
        val frames = (0 until 500).map { n ->
            val size = listOf(5, 6, 9, 12, 17)[n % 5]
            ByteArray(size) { if (it == 0) 0x13 else r.nextInt(256).toByte() }.also { f ->
                if (size > 5 && n % 7 != 0) { f[4] = r.nextInt(2).toByte(); f[5] = r.nextInt(6).toByte() }
            }
        }
        for (f in frames) {
            val old = oldRead(f)
            for (field in fields) {
                val got = setting(field.key).decode(f)
                val unknown = (field.key == Keys.DATE_FORMAT && f.size > 4 && f[4].toInt() !in 0..1) ||
                    (field.key == Keys.WEEKDAY_LANGUAGE && f.size > 5 && f[5].toInt() !in 0..5)
                when {
                    // The old decoder of this model reads the font byte (8) for every frame, so a frame shorter than 9
                    // bytes gives it nothing at all; the driver reads each setting whose bytes are there, as for the family.
                    old == null && f.size in 6..8 && field.key != Keys.FONT -> assertTrue("${field.key} ${hex(f)}", got != null || unknown)
                    old == null -> assertNull("${field.key} ${hex(f)}", got)
                    unknown -> assertNull("${field.key} ${hex(f)}", got)
                    else -> assertEquals("${field.key} ${hex(f)}", field.get(old), got)
                }
            }
        }
    }

    @Test fun theFontChangesOnlyItsBit() {
        val f = frame(0x13, 0b1010_0011, 0xF0, 0x77, 1, 3, 0x11, 0x22, 0x5F, 0, 0, 0, 0b0010_1000, 0x33, 0, 0, 0)
        val font = setting(Keys.FONT)
        assertEquals("standard", font.decode(f))
        val classic = font.encode(f, "classic")!!
        assertEquals(0x7F, classic[8].toInt() and 0xFF)
        for (i in f.indices) if (i != 8) assertEquals("byte $i", f[i], classic[i])
        assertArrayEquals(f, font.encode(classic, "standard"))
        assertNull(font.encode(f, "bold"))
        assertNull(font.decode(frame(0x13, 0, 0, 0, 0, 0, 0, 0)))
    }

    // ---- Time adjustment (0x11) ----

    @Test fun theTimeAdjustmentWritesTheOldEncodersFrame() {
        val frames = listOf(
            "11 0F 0F 0F 06 00 50 00 04 00 01 00 80 37 D2", "11 0F 0F 0F 06 00 50 00 04 00 01 00 00 37 D2",
            "11 0F 0F 0F 06 00 50 00 04 00 01 00 05 1E D2", "11 0F 0F 0F 06 00 50 00 04 00 01 00 85 00 D2 00",
        )
        val on = setting(Keys.TIME_ADJUSTMENT)
        val minutes = setting(Keys.TIME_ADJUSTMENT_MINUTES)
        for (w in frames) {
            val f = bytes(w)
            val old = TimeAdjustmentIOFunctional.decode(w).getOrThrow()
            assertEquals(w, old.isTimeAdjustmentSet, on.decode(f))
            assertEquals(w, old.adjustmentTimeMinutes, minutes.decode(f))
            for (v in listOf(true, false)) {
                assertEquals(w, hex(TimeAdjustmentIOFunctional.encode(w, v, old.adjustmentTimeMinutes).getOrThrow()), hex(on.encode(f, v)))
            }
            for (m in listOf(0, 15, 30, 59)) {
                assertEquals(w, hex(TimeAdjustmentIOFunctional.encode(w, old.isTimeAdjustmentSet, m).getOrThrow()), hex(minutes.encode(f, m)))
            }
        }
    }

    // ---- Alarms (0x15, 0x16) and the hourly signal ----

    private val spec get() = file.settings.getValue("alarms")
    private fun slotOf(a: Alarm) = AlarmSlot(a.hour, a.minute, a.enabled, a.oneTime, a.hasHourlyChime)
    private fun alarmJson(a: Alarm) = JSONObject(Gson().toJson(a))
    private fun oldFirst(a: Alarm) = AlarmsIO.fromJsonAlarmFirstAlarm(alarmJson(a))
    private fun oldRest(all: List<Alarm>) = AlarmsIO.fromJsonAlarmSecondaryAlarms(JSONArray().also { j -> all.forEach { j.put(alarmJson(it)) } })

    @Test fun alarmsDecodeAsTheAlarmDecoder() {
        for (wire in listOf("15 40 40 07 1E", "15 C0 40 17 3B", "15 80 40 06 00", "15 60 40 01 00",
            "16 40 40 08 00 60 40 09 0F 00 40 0A 1E C0 40 0B 2D", "16 00 40 00 00 20 40 17 3B 80 00 0C 00 E0 40 01 02")) {
            val old = AlarmsIOFunctional.parseReceivedAlarms(wire, info).map(::slotOf)
            assertEquals(wire, old, DataSettingCodec.decodeRecords(spec, bytes(wire))!!.map(DataDriver::slot))
            if (wire.startsWith("15")) assertEquals(wire, old.single().hourlyChime, setting(Keys.HOURLY_SIGNAL).decode(bytes(wire)))
        }
    }

    @Test fun alarmsAreWrittenAsTheOldWriterOnItsFrames() = runTest {
        val lists = listOf(
            listOf(Alarm(7, 30, true, hasHourlyChime = true), Alarm(8, 0, true, oneTime = true), Alarm(9, 15, false, oneTime = true), Alarm(10, 30, true), Alarm(23, 59, false)),
            listOf(Alarm(6, 0, false, oneTime = true), Alarm(0, 0, false), Alarm(12, 0, true, hasHourlyChime = true), Alarm(1, 2, true, oneTime = true), Alarm(5, 5, true)),
        )
        for (from in lists) for (to in lists) {
            val watch = FakeConnection(name, mutableMapOf(0x15 to oldFirst(from[0]), 0x16 to oldRest(from)))
            val bound = Drivers.bind(watch)
            assertEquals(DriverResult.Ok(Unit), bound.set(Keys.ALARMS, to.map(::slotOf)))
            assertEquals("$to", hex(oldFirst(to[0])), hex(watch.frames[0x15]))
            assertEquals("$to", hex(oldRest(to)), hex(watch.frames[0x16]))
            val old = AlarmsIOFunctional.parseReceivedAlarms(hex(oldFirst(to[0]))!!, info) + AlarmsIOFunctional.parseReceivedAlarms(hex(oldRest(to))!!, info)
            assertEquals(DriverResult.Ok(old.map(::slotOf)), bound.get(Keys.ALARMS))
        }
    }

    // ---- Through the checked write, and the parts that stay on today's code ----

    @Test fun theFontGoesThroughTheCheckedWrite() = runTest {
        val s = Settings(timeFormat = "24h", autoLight = true, buttonTone = true, lightDuration = "1.5s", dateFormat = "DD:MM", language = "French")
        val watch = FakeConnection(name, mutableMapOf(0x13 to oldFrame(s)))
        val bound = Drivers.bind(watch)
        assertEquals(DriverResult.Ok("standard"), bound.get(Keys.FONT))
        assertEquals(DriverResult.Ok(Unit), bound.set(Keys.FONT, "classic"))
        assertArrayEquals(oldFrame(s.copy(font = "Classic")), watch.frames[0x13])
        assertEquals(DriverResult.Ok(Unit), bound.set(Keys.LIGHT_DURATION, "long"))
        assertArrayEquals(oldFrame(s.copy(font = "Classic", lightDuration = "3s")), watch.frames[0x13])
        assertEquals(DriverResult.Ok(Unit), bound.set(Keys.BUTTON_TONE, false))
        assertArrayEquals(oldFrame(s.copy(font = "Classic", lightDuration = "3s", buttonTone = false)), watch.frames[0x13])
    }

    @Test fun theTimeAdjustmentGoesThroughTheCheckedWrite() = runTest {
        val w = "11 0F 0F 0F 06 00 50 00 04 00 01 00 80 37 D2"
        val watch = FakeConnection(name, mutableMapOf(0x11 to bytes(w)))
        val bound = Drivers.bind(watch)
        assertEquals(DriverResult.Ok(false), bound.get(Keys.TIME_ADJUSTMENT))
        assertEquals(DriverResult.Ok(Unit), bound.set(Keys.TIME_ADJUSTMENT, true))
        assertEquals(hex(TimeAdjustmentIOFunctional.encode(w, true, 0x37).getOrThrow()), hex(watch.frames[0x11]))
        assertEquals(DriverResult.Ok(Unit), bound.set(Keys.TIME_ADJUSTMENT_MINUTES, 10))
        assertEquals(hex(TimeAdjustmentIOFunctional.encode(w, true, 10).getOrThrow()), hex(watch.frames[0x11]))
    }

    @Test fun theHourlySignalIsTheFirstAlarmsBit() = runTest {
        val first = Alarm(6, 45, true)
        val watch = FakeConnection(name, mutableMapOf(0x15 to oldFirst(first)))
        val bound = Drivers.bind(watch)
        assertEquals(DriverResult.Ok(false), bound.get(Keys.HOURLY_SIGNAL))
        assertEquals(DriverResult.Ok(Unit), bound.set(Keys.HOURLY_SIGNAL, true))
        assertEquals(hex(oldFirst(first.copy(hasHourlyChime = true))), hex(watch.frames[0x15]))
    }

    @Test fun theTimeSyncStaysOnMipProtocolsCode() = runTest {
        // The time key is today's link call (api.setTime), whose protocol for this name is MipProtocol (GwBx5600TimeIO).
        assertTrue(WatchInfo.resolvedFor(name).second === MipProtocol)
        val watch = NoLink(name)
        val bound = Drivers.bind(watch)
        val results = listOf(
            bound.set(Keys.TIME, TimeSync("Europe/Brussels")), bound.get(Keys.HOME_TIME), bound.get(Keys.worldCity(5)),
            bound.get(Keys.dstWatchState(0)), bound.get(Keys.dstWatchState(4)), bound.get(Keys.BATTERY), bound.get(Keys.TEMPERATURE), bound.get(Keys.BUTTON),
        )
        for (r in results) assertTrue(r.toString(), r is DriverResult.Unsupported && r.reason.contains("link engine"))
        assertEquals(0, watch.asked)
    }

    @Test fun remindersAndNotificationsAreRefused() = runTest {
        val watch = NoLink(name)
        val bound = Drivers.bind(watch)
        val n = AppNotification(NotificationType.GENERIC, "20261201T080000", "App", "T", "X")
        for (r in listOf(bound.get(Keys.REMINDERS), bound.set(Keys.REMINDERS, emptyList()), bound.set(Keys.NOTIFICATION, n))) {
            assertTrue(r.toString(), r is DriverResult.Unsupported && r.reason.contains("does not have"))
        }
        assertEquals(0, watch.asked)
    }

    private class FakeConnection(override val name: String, val frames: MutableMap<Int, ByteArray>) : WatchConnection {
        override val state: StateFlow<LinkState> = MutableStateFlow(LinkState.READY)
        override suspend fun readFrame(code: Int): ByteArray? = frames[code]?.copyOf()
        override suspend fun modify(
            code: Int, touched: Set<Int>, expectedBack: (ByteArray, ByteArray) -> ByteArray, matches: (ByteArray, ByteArray) -> Boolean, change: (ByteArray) -> ByteArray?,
        ): SettingWriteResult = SafeSettingWrite(::readFrame, { f -> frames[f[0].toInt() and 0xFF] = f }).update(code, touched, expectedBack, matches, change)
    }

    private class NoLink(override val name: String) : WatchConnection {
        override val state: StateFlow<LinkState> = MutableStateFlow(LinkState.READY)
        var asked = 0
        override suspend fun readFrame(code: Int): ByteArray? = null.also { asked++ }
        override suspend fun modify(
            code: Int, touched: Set<Int>, expectedBack: (ByteArray, ByteArray) -> ByteArray, matches: (ByteArray, ByteArray) -> Boolean, change: (ByteArray) -> ByteArray?,
        ): SettingWriteResult = SettingWriteResult.Failed("no").also { asked++ }
    }
}
