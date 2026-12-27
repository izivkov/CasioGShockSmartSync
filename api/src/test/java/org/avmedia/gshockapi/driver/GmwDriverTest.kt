package org.avmedia.gshockapi.driver

import com.google.gson.Gson
import com.google.gson.JsonParser
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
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
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The GMW-B5000 family driver against today's code paths for these models, used as the oracle: the frames the old
 * settings, time adjustment and alarm encoders make, and the values their decoders give, for the same inputs. A golden
 * frame is one the old encoder made itself; on it the driver's read-change-write gives the same bytes.
 */
class GmwDriverTest {
    private val text = File("src/main/resources/" + Drivers.GMW_FILE).readText()
    private val file = DataFile.load(text).getOrThrow()
    private val driver = GmwDriver(file)
    private val models = listOf("CASIO GMW-B5000", "CASIO MRG-B5000", "CASIO GCW-B5000")
    private val info = WatchInfo.infoFor("CASIO GMW-B5000")

    private fun hex(b: ByteArray?) = b?.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
    private fun bytes(s: String) = s.split(" ").map { it.toInt(16).toByte() }.toByteArray()
    private fun frame(code: Int, vararg values: Int) = byteArrayOf(code.toByte()) + values.map { it.toByte() }.toByteArray()
    private fun setting(key: Key<*>) = driver.frameSetting(key.id)!!

    // ---- Profile and wiring ----

    @Test fun theProfileIsTheModelTablesAndTheTasks() {
        assertEquals(GmwMoreModelsDriverTest.NAMES.map { DataFile.modelName(it) }, file.models.map { it.name })
        assertFalse(file.keepsConnection)
        for (name in models) {
            val i = WatchInfo.infoFor(name)
            val bound = Drivers.bind(NoLink(name))
            fun has(k: Key<*>) = bound.has(k)
            assertTrue(name, bound.driver is GmwDriver)
            assertEquals(name, i.alarmCount, Drivers.alarmCount(name))
            assertEquals(name, 6, i.worldCitiesCount)
            assertEquals(name, 3, i.dstCount)
            assertEquals(name, i.hasAutoLight, has(Keys.AUTO_LIGHT))
            assertEquals(name, i.hasReminders, has(Keys.REMINDERS))
            assertEquals(name, i.hasBatteryLevel, has(Keys.BATTERY))
            assertEquals(name, i.hasTemperature, has(Keys.TEMPERATURE))
            assertEquals(name, i.worldCities, has(Keys.worldCity(5)))
            assertEquals(name, i.hasHomeTime, has(Keys.HOME_TIME) && has(Keys.dstWatchState(4)))
            assertEquals(name, i.hasTimeAdjustment, has(Keys.TIME_ADJUSTMENT))
            assertEquals(name, i.hasOperationTone, has(Keys.BUTTON_TONE))
            assertEquals(name, i.alwaysConnected, file.keepsConnection)
            assertEquals(name, listOf("2s", "4s"), listOf(i.shortLightDuration, i.longLightDuration))
            assertEquals(name, listOf(9, 19), listOf(i.batteryLevelLowerLimit, i.batteryLevelUpperLimit))
            assertTrue(name, has(Keys.TIME) && has(Keys.HOURLY_SIGNAL) && has(Keys.ALARMS) && has(Keys.LIGHT_DURATION) && has(Keys.BUTTON))
            // No health and no notifications.
            for (k in listOf(Keys.LIFELOG, Keys.STEPS_TODAY, Keys.SLEEP, Keys.WORKOUTS, Keys.NOTIFICATION, Keys.CONDITION)) assertFalse("$name $k", has(k))
        }
        // The facts written in the file are the model table's.
        val facts = JsonParser.parseString(text).asJsonObject.getAsJsonObject("facts")
        assertEquals(info.alarmCount, facts.get("alarm_count").asInt)
        assertEquals(info.worldCitiesCount, facts.get("world_cities").asInt)
        assertEquals(info.dstCount, facts.get("dst_states").asInt)
        assertEquals(info.batteryLevelLowerLimit, facts.getAsJsonObject("battery").get("min").asInt)
        assertEquals(info.batteryLevelUpperLimit, facts.getAsJsonObject("battery").get("max").asInt)
    }

    @Test fun keepsConnectionIsTrueOnlyForTheH5600FamilyUnlessTheFileSaysSo() {
        assertTrue(Drivers.h5600File.keepsConnection)
        assertFalse(file.keepsConnection)
        assertFalse(DataFile.load(text.replace(""""keeps_connection": false,""", "")).getOrThrow().keepsConnection)
        assertTrue(DataFile.load(text.replace(""""keeps_connection": false""", """"keeps_connection": true""")).getOrThrow().keepsConnection)
    }

    @Test fun theDriverIsChosenByModelAndOthersKeepTheirPath() {
        for (name in models) assertEquals(name, "gmw", Drivers.driverFor(name)?.id)
        assertTrue(Drivers.driverFor("CASIO GSR-H1000") is ProtocolDriver)
        assertEquals("gmw", Drivers.driverFor("CASIO GMW-BZ5000")?.id)
        assertTrue(Drivers.driverFor("CASIO DW-H5600") is H5600Driver)
        assertNull(Drivers.driverFor("CASIO GMW-B5000X"))
    }

    // ---- Settings (0x13): the old encoder's frames, the old decoder's values ----

    /** One key: its value in the old Settings, and the old Settings with the driver's value put in. */
    private class Field(val key: Key<*>, val values: List<Any>, val get: (Settings) -> Any, val put: (Settings, Any) -> Settings)

    private val languages = listOf("English", "Spanish", "French", "German", "Italian", "Russian")
    private val fields = listOf(
        Field(Keys.TIME_FORMAT, listOf("12h", "24h"), { it.timeFormat }, { s, v -> s.copy(timeFormat = v as String) }),
        Field(Keys.POWER_SAVING, listOf(true, false), { it.powerSavingMode }, { s, v -> s.copy(powerSavingMode = v as Boolean) }),
        Field(Keys.AUTO_LIGHT, listOf(true, false), { it.autoLight }, { s, v -> s.copy(autoLight = v as Boolean) }),
        Field(Keys.BUTTON_TONE, listOf(true, false), { it.buttonTone }, { s, v -> s.copy(buttonTone = v as Boolean) }),
        Field(Keys.LIGHT_DURATION, listOf("short", "long"), { if (it.lightDuration == "4s") "long" else "short" },
            { s, v -> s.copy(lightDuration = if (v == "long") "4s" else "2s") }),
        Field(Keys.DATE_FORMAT, listOf("mm_dd", "dd_mm"), { if (it.dateFormat == "DD:MM") "dd_mm" else "mm_dd" },
            { s, v -> s.copy(dateFormat = if (v == "dd_mm") "DD:MM" else "MM:DD") }),
        Field(Keys.WEEKDAY_LANGUAGE, languages.map { it.lowercase() }, { it.language.lowercase() },
            { s, v -> s.copy(language = languages.first { it.lowercase() == v }) }),
    )

    private fun oldFrame(s: Settings): ByteArray = SettingsIOFunctional.encode(JSONObject(Gson().toJson(s)), info)

    private fun oldRead(f: ByteArray): Settings? = SettingsIOFunctional.decode(hex(f)!!, info).getOrNull()

    /** Every combination of the values the old Settings holds for this model. */
    private val combos: List<Settings> = buildList {
        for (tf in listOf("12h", "24h")) for (ps in listOf(true, false)) for (al in listOf(true, false)) for (bt in listOf(true, false))
            for (ld in listOf("2s", "4s")) for (df in listOf("MM:DD", "DD:MM")) for (lang in languages) {
                add(Settings(timeFormat = tf, powerSavingMode = ps, autoLight = al, buttonTone = bt, lightDuration = ld, dateFormat = df, language = lang))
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
        val r = java.util.Random(5000)
        val frames = (0 until 400).map { n ->
            val size = listOf(5, 6, 12, 13, 17)[n % 5]
            ByteArray(size) { if (it == 0) 0x13 else r.nextInt(256).toByte() }.also { f ->
                // Mostly values the old decoder knows in the date and language bytes, some it does not.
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
                    old == null -> assertNull("${field.key} ${hex(f)}", got)
                    // The old decoder reads an unknown date order as MM:DD and an unknown language as English; the driver does not guess.
                    unknown -> assertNull("${field.key} ${hex(f)}", got)
                    else -> assertEquals("${field.key} ${hex(f)}", field.get(old), got)
                }
            }
        }
    }

    @Test fun aWriteOnTheWatchsOwnFrameChangesOnlyItsBits() {
        // A frame with bits the old encoder does not know (it would write them as 0): they stay.
        val f = frame(0x13, 0b1010_0011, 0xF0, 0x77, 1, 3, 0x11, 0x22, 0x20, 0, 0, 0, 0b0010_1000, 0x33, 0, 0, 0)
        val on = setting(Keys.BUTTON_TONE).encode(f, true)!!
        assertEquals(0b1010_0001, on[1].toInt() and 0xFF)
        assertEquals(0b0010_1100, on[12].toInt())
        for (i in f.indices) if (i != 1 && i != 12) assertEquals("byte $i", f[i], on[i])
        assertArrayEquals(f, setting(Keys.BUTTON_TONE).encode(on, false))
        val long = setting(Keys.LIGHT_DURATION).encode(f, "long")!!
        assertEquals(0xF1, long[2].toInt() and 0xFF)
        // A short frame: the button tone's second bit is not there and is not written.
        val short = frame(0x13, 0, 0, 0, 0, 0)
        assertArrayEquals(frame(0x13, 2, 0, 0, 0, 0), setting(Keys.BUTTON_TONE).encode(short, false))
        assertNull(setting(Keys.BUTTON_TONE).encode(frame(0x13, 0, 0, 0, 0), false))
        // Values the old code does not have are refused, never written.
        assertNull(setting(Keys.TIME_FORMAT).encode(f, "36h"))
        assertNull(setting(Keys.WEEKDAY_LANGUAGE).encode(f, "dutch"))
        assertNull(setting(Keys.BUTTON_TONE).encode(f, "on"))
    }

    // ---- Time adjustment (0x11): the old encoder changes only bit 7 of byte 12 and byte 13 of the last frame ----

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
            assertNull(minutes.encode(f, 60))
        }
        // The old decoder reads a minute over 59 as 30; the driver reads it as unknown.
        assertEquals(30, TimeAdjustmentIOFunctional.decode("11 0F 0F 0F 06 00 50 00 04 00 01 00 00 50 D2").getOrThrow().adjustmentTimeMinutes)
        assertNull(minutes.decode(bytes("11 0F 0F 0F 06 00 50 00 04 00 01 00 00 50 D2")))
    }

    // ---- Alarms (0x15, 0x16) and the hourly signal (0x15 bit 0x80) ----

    private val spec get() = file.settings.getValue("alarms")
    private fun slotOf(a: Alarm) = AlarmSlot(a.hour, a.minute, a.enabled, a.oneTime, a.hasHourlyChime)
    private fun alarmJson(a: Alarm) = JSONObject(Gson().toJson(a))
    private fun oldFirst(a: Alarm) = AlarmsIO.fromJsonAlarmFirstAlarm(alarmJson(a))
    private fun oldRest(all: List<Alarm>) = AlarmsIO.fromJsonAlarmSecondaryAlarms(JSONArray().also { j -> all.forEach { j.put(alarmJson(it)) } })

    @Test fun alarmsDecodeAsTheAlarmDecoder() {
        for (wire in listOf("15 40 40 07 1E", "15 C0 40 17 3B", "15 80 40 06 00", "15 60 40 01 00", "15 00 00 0C 00",
            "16 40 40 08 00 60 40 09 0F 00 40 0A 1E C0 40 0B 2D", "16 00 40 00 00 20 40 17 3B 80 00 0C 00 E0 40 01 02")) {
            val old = AlarmsIOFunctional.parseReceivedAlarms(wire, info).map(::slotOf)
            val new = DataSettingCodec.decodeRecords(spec, bytes(wire))!!.map(DataDriver::slot)
            assertEquals(wire, old, new)
            if (wire.startsWith("15")) assertEquals(wire, old.single().hourlyChime, setting(Keys.HOURLY_SIGNAL).decode(bytes(wire)))
        }
    }

    @Test fun alarmsAreWrittenAsTheOldWriterOnItsFrames() = runTest {
        val lists = listOf(
            listOf(Alarm(7, 30, true, hasHourlyChime = true), Alarm(8, 0, true, oneTime = true), Alarm(9, 15, false, oneTime = true), Alarm(10, 30, true), Alarm(23, 59, false)),
            listOf(Alarm(6, 0, false, oneTime = true), Alarm(0, 0, false), Alarm(12, 0, true, hasHourlyChime = true), Alarm(1, 2, true, oneTime = true), Alarm(5, 5, true)),
            listOf(Alarm(12, 0, true), Alarm(12, 0, false), Alarm(12, 0, false), Alarm(12, 0, false), Alarm(12, 0, false)),
        )
        for (from in lists) for (to in lists) {
            val watch = FakeConnection("CASIO GMW-B5000", mutableMapOf(0x15 to oldFirst(from[0]), 0x16 to oldRest(from)))
            val bound = Drivers.bind(watch)
            assertEquals(DriverResult.Ok(Unit), bound.set(Keys.ALARMS, to.map(::slotOf)))
            assertEquals("$to", hex(oldFirst(to[0])), hex(watch.frames[0x15]))
            assertEquals("$to", hex(oldRest(to)), hex(watch.frames[0x16]))
            // And read back as the old decoder reads what the old writer wrote.
            val old = AlarmsIOFunctional.parseReceivedAlarms(hex(oldFirst(to[0]))!!, info) + AlarmsIOFunctional.parseReceivedAlarms(hex(oldRest(to))!!, info)
            assertEquals(DriverResult.Ok(old.map(::slotOf)), bound.get(Keys.ALARMS))
        }
    }

    @Test fun theHourlySignalWritesTheOldFirstAlarm() {
        val s = setting(Keys.HOURLY_SIGNAL)
        for (a in listOf(Alarm(7, 30, true), Alarm(7, 30, false, hasHourlyChime = true), Alarm(0, 0, true, hasHourlyChime = true), Alarm(23, 59, false))) {
            val f = oldFirst(a)
            assertEquals(a.hasHourlyChime, s.decode(f))
            for (v in listOf(true, false)) assertEquals("$a $v", hex(oldFirst(a.copy(hasHourlyChime = v))), hex(s.encode(f, v)))
        }
        assertNull(s.decode(frame(0x15, 0x80, 0x40, 7)))
    }

    // ---- Through the checked write, and the parts that stay on today's code ----

    @Test fun settingsGoThroughTheCheckedWrite() = runTest {
        val s = Settings(timeFormat = "24h", autoLight = true, buttonTone = true, lightDuration = "2s", dateFormat = "DD:MM", language = "German")
        val watch = FakeConnection("CASIO GCW-B5000", mutableMapOf(0x13 to oldFrame(s)))
        val bound = Drivers.bind(watch)
        assertEquals(DriverResult.Ok(true), bound.get(Keys.BUTTON_TONE))
        assertEquals(DriverResult.Ok(Unit), bound.set(Keys.BUTTON_TONE, false))
        assertArrayEquals(oldFrame(s.copy(buttonTone = false)), watch.frames[0x13])
        assertEquals(DriverResult.Ok(Unit), bound.set(Keys.LIGHT_DURATION, "long"))
        assertArrayEquals(oldFrame(s.copy(buttonTone = false, lightDuration = "4s")), watch.frames[0x13])
        assertEquals(DriverResult.Ok("german"), bound.get(Keys.WEEKDAY_LANGUAGE))
        val writes = watch.writes
        assertEquals(DriverResult.Ok(Unit), bound.set(Keys.LIGHT_DURATION, "long"))
        assertEquals(writes, watch.writes) // the same value: nothing written
        assertTrue(bound.set(Keys.TEMPERATURE, 20) is DriverResult.Unsupported) // read-only
        assertTrue(bound.get(Keys.STEP_GOAL) is DriverResult.Unsupported)
    }

    /**
     * Time sync, the world cities, the DST states, the reminders, battery and temperature are today's code on the link:
     * a connection without it is refused before anything is sent.
     */
    @Test fun theCodePartsNeedTheLinkAndNothingIsSent() = runTest {
        val watch = NoLink("CASIO GMW-B5000")
        val bound = Drivers.bind(watch)
        val results = listOf(
            bound.set(Keys.TIME, TimeSync("Europe/Brussels")), bound.get(Keys.HOME_TIME), bound.get(Keys.worldCity(5)),
            bound.get(Keys.dstWatchState(0)), bound.get(Keys.dstWatchState(4)), bound.get(Keys.REMINDERS), bound.set(Keys.REMINDERS, emptyList()),
            bound.get(Keys.BATTERY), bound.get(Keys.TEMPERATURE), bound.get(Keys.BUTTON),
        )
        for (r in results) assertTrue(r.toString(), r is DriverResult.Unsupported && r.reason.contains("link engine"))
        assertTrue(bound.set(Keys.NOTIFICATION, org.avmedia.gshockapi.AppNotification(org.avmedia.gshockapi.NotificationType.GENERIC, "20261201T080000", "App", "T", "X"))
            is DriverResult.Unsupported)
        assertEquals(0, watch.asked)
    }

    /** A watch in memory, written through the library's real checked writer. */
    private class FakeConnection(override val name: String, val frames: MutableMap<Int, ByteArray>) : WatchConnection {
        override val state: StateFlow<LinkState> = MutableStateFlow(LinkState.READY)
        var writes = 0
        override suspend fun readFrame(code: Int): ByteArray? = frames[code]?.copyOf()
        override suspend fun modify(
            code: Int, touched: Set<Int>, expectedBack: (ByteArray, ByteArray) -> ByteArray, matches: (ByteArray, ByteArray) -> Boolean, change: (ByteArray) -> ByteArray?,
        ): SettingWriteResult = SafeSettingWrite(::readFrame, { f -> writes++; frames[f[0].toInt() and 0xFF] = f }).update(code, touched, expectedBack, matches, change)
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
