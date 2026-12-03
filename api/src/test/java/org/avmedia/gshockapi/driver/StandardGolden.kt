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
import org.avmedia.gshockapi.protocols.StandardProtocol
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The golden tests of a StandardProtocol family file: for each model name, today's code with that name's own model
 * info is the oracle (the settings, time adjustment and alarm encoders and decoders), and the driver must give the same
 * frames and values. The capabilities are the model table's answers, minus the notifications (a default of the table,
 * left out as in the GMW-B5000 file).
 */
abstract class StandardGolden(private val names: List<String>, private val fileId: String, private val resource: String) {
    companion object {
        /** Every exact name of the model table (WatchInfo's private map, read by reflection: no change to WatchInfo). */
        @Suppress("UNCHECKED_CAST")
        val tableNames: Set<String> by lazy {
            val f = WatchInfo::class.java.getDeclaredField("exactModelMap").apply { isAccessible = true }
            (f.get(WatchInfo) as Map<String, WatchInfo.WatchModel>).keys
        }

        /** The capabilities the model table gives [name] on the Standard frames (no notifications). */
        fun expectedCapabilities(name: String): Set<String> {
            val i = WatchInfo.infoFor(name)
            return buildSet {
                addAll(listOf(Keys.TIME.id, Keys.BUTTON.id, Keys.TIME_FORMAT.id, Keys.LIGHT_DURATION.id))
                if (i.hasOperationTone) add(Keys.BUTTON_TONE.id)
                if (i.hasHourlyChime) add(Keys.HOURLY_SIGNAL.id)
                if (i.alarmCount > 0) add(Keys.ALARMS.id)
                if (i.hasTimeAdjustment) add(Keys.TIME_ADJUSTMENT.id)
                if (i.hasTimeAdjustmentMinutes) add(Keys.TIME_ADJUSTMENT_MINUTES.id)
                if (i.hasPowerSavingMode) add(Keys.POWER_SAVING.id)
                if (i.hasAutoLight) add(Keys.AUTO_LIGHT.id)
                if (i.hasDateFormat) add(Keys.DATE_FORMAT.id)
                if (i.weekLanguageSupported) add(Keys.WEEKDAY_LANGUAGE.id)
                if (i.hasHomeTime) { add(Keys.HOME_TIME.id); add(Keys.DST) }
                if (i.worldCities) add(Keys.WORLD_CITIES)
                if (i.hasBatteryLevel) add(Keys.BATTERY.id)
                if (i.hasTemperature) add(Keys.TEMPERATURE.id)
                if (i.hasReminders) add(Keys.REMINDERS.id)
                if (i.hasStepCounter) add(Keys.STEPS_TODAY.id)
                if (i.findButtonUserDefined) add(Keys.DO_NOT_DISTURB.id)
            }
        }

        fun hex(b: ByteArray?) = b?.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
        fun bytes(s: String) = s.split(" ").map { it.toInt(16).toByte() }.toByteArray()
    }

    private val text = File("src/main/resources/$resource").readText()
    private fun driver(name: String) = Drivers.driverFor(name) as DataDriver
    private fun setting(name: String, key: Key<*>) = driver(name).frameSetting(key.id)!!
    private fun info(name: String) = WatchInfo.infoFor(name)
    private fun has(name: String, key: Key<*>) = Keys.capabilityOf(key.id) in Drivers.capabilities(name)

    // ---- Profile and wiring ----

    @Test fun eachNameGetsThisFilesDriverAndTheModelTablesProfile() {
        val own = DataFile.load(text).getOrThrow()
        assertEquals(fileId, own.id)
        assertFalse(own.keepsConnection)
        for (name in names) {
            val i = info(name)
            assertTrue(name, WatchInfo.resolvedFor(name).second === StandardProtocol)
            assertTrue(name, i.model != WatchInfo.WatchModel.GENERIC)
            assertEquals(name, fileId, Drivers.driverFor(name)?.id)
            assertTrue(name, Drivers.driverFor(name) is GmwDriver)
            assertFalse(name, Drivers.files.fileFor(name)!!.keepsConnection)
            // The old settings layout this file holds: one 17-byte 0x13 frame, no vibration, no fonts, no chime in it.
            assertEquals(name, listOf(17, true, true, false, false, false),
                listOf(i.settingsSize, i.hasWatchSettings, i.hasTimeFormat, i.vibrate, i.hasMultipleFonts, i.chimeInSettings))
            assertEquals(name, 5, i.alarmCount)
            assertEquals(name, i.alarmCount, Drivers.alarmCount(name))
            assertEquals(name, expectedCapabilities(name), Drivers.capabilities(name))
            // What today's protocol driver gave, but the notifications, is all still there.
            val before = ProtocolDriver("standard", StandardProtocol).capabilitiesOf(name) - Keys.NOTIFICATION.id
            assertTrue("$name lost ${before - Drivers.capabilities(name)}", Drivers.capabilities(name).containsAll(before))
            for (k in listOf(Keys.LIFELOG, Keys.SLEEP, Keys.WORKOUTS, Keys.NOTIFICATION, Keys.CONDITION)) assertFalse("$name $k", has(name, k))
        }
        // The facts written in the file are the model table's for every name.
        val facts = JsonParser.parseString(text).asJsonObject.getAsJsonObject("facts")
        for (name in names) {
            val i = info(name)
            assertEquals(name, i.alarmCount, facts.get("alarm_count").asInt)
            assertEquals(name, i.worldCitiesCount, facts.get("world_cities").asInt)
            assertEquals(name, i.dstCount, facts.get("dst_states").asInt)
            val light = facts.getAsJsonObject("light_durations")
            assertEquals(name, listOf(i.shortLightDuration, i.longLightDuration), listOf(light.get("short").asString, light.get("long").asString))
            facts.getAsJsonObject("battery")?.let { b ->
                if (i.hasBatteryLevel) assertEquals(name, listOf(i.batteryLevelLowerLimit, i.batteryLevelUpperLimit), listOf(b.get("min").asInt, b.get("max").asInt))
            }
        }
    }

    // ---- Settings (0x13) ----

    private class Field(val key: Key<*>, val values: List<Any>, val get: (Settings) -> Any, val put: (Settings, Any) -> Settings)

    private val languages = listOf("English", "Spanish", "French", "German", "Italian", "Russian")
    private val allFields = listOf(
        Field(Keys.TIME_FORMAT, listOf("12h", "24h"), { it.timeFormat }, { s, v -> s.copy(timeFormat = v as String) }),
        Field(Keys.POWER_SAVING, listOf(true, false), { it.powerSavingMode }, { s, v -> s.copy(powerSavingMode = v as Boolean) }),
        Field(Keys.AUTO_LIGHT, listOf(true, false), { it.autoLight }, { s, v -> s.copy(autoLight = v as Boolean) }),
        Field(Keys.BUTTON_TONE, listOf(true, false), { it.buttonTone }, { s, v -> s.copy(buttonTone = v as Boolean) }),
        Field(Keys.DO_NOT_DISTURB, listOf(true, false), { it.DnD }, { s, v -> s.copy(DnD = v as Boolean) }),
        Field(Keys.LIGHT_DURATION, listOf("short", "long"), { if (it.lightDuration == "4s") "long" else "short" },
            { s, v -> s.copy(lightDuration = if (v == "long") "4s" else "2s") }),
        Field(Keys.DATE_FORMAT, listOf("mm_dd", "dd_mm"), { if (it.dateFormat == "DD:MM") "dd_mm" else "mm_dd" },
            { s, v -> s.copy(dateFormat = if (v == "dd_mm") "DD:MM" else "MM:DD") }),
        Field(Keys.WEEKDAY_LANGUAGE, languages.map { it.lowercase() }, { it.language.lowercase() },
            { s, v -> s.copy(language = languages.first { it.lowercase() == v }) }),
    )

    private fun fields(name: String) = allFields.filter { has(name, it.key) }

    private val oldFrames = HashMap<Pair<WatchInfo.ModelInfo, Settings>, ByteArray>()
    private fun oldFrame(name: String, s: Settings): ByteArray =
        oldFrames.getOrPut(info(name) to s) { SettingsIOFunctional.encode(JSONObject(Gson().toJson(s)), info(name)) }

    private val combos: List<Settings> = buildList {
        for (tf in listOf("12h", "24h")) for (ps in listOf(true, false)) for (al in listOf(true, false)) for (bt in listOf(true, false))
            for (dnd in listOf(true, false)) for (ld in listOf("2s", "4s")) for (df in listOf("MM:DD", "DD:MM")) for (lang in languages) {
                add(Settings(timeFormat = tf, powerSavingMode = ps, autoLight = al, buttonTone = bt, DnD = dnd, lightDuration = ld, dateFormat = df, language = lang))
            }
    }

    @Test fun everySettingWritesTheOldEncodersFrame() {
        for (name in names) {
            val fields = fields(name)
            for (s in combos) {
                val before = oldFrame(name, s)
                assertEquals(17, before.size)
                for (f in fields) {
                    val codec = setting(name, f.key)
                    assertEquals("$name ${f.key} read of ${hex(before)}", f.get(s), codec.decode(before))
                    for (v in f.values) assertEquals("$name ${f.key} = $v on ${hex(before)}", hex(oldFrame(name, f.put(s, v))), hex(codec.encode(before, v)))
                }
            }
        }
    }

    @Test fun everySettingReadsAsTheOldDecoderOnAnyFrame() {
        val r = java.util.Random(fileId.hashCode().toLong())
        for (name in names) {
            for (n in 0 until 300) {
                val size = listOf(5, 6, 12, 13, 17)[n % 5]
                val f = ByteArray(size) { if (it == 0) 0x13 else r.nextInt(256).toByte() }
                if (size > 5 && n % 7 != 0) { f[4] = r.nextInt(2).toByte(); f[5] = r.nextInt(6).toByte() }
                val old = SettingsIOFunctional.decode(hex(f)!!, info(name)).getOrNull()
                for (field in fields(name)) {
                    val got = setting(name, field.key).decode(f)
                    // The old decoder reads an unknown date order as MM:DD and an unknown language as English; the driver does not guess.
                    val unknown = (field.key == Keys.DATE_FORMAT && f.size > 4 && f[4].toInt() !in 0..1) ||
                        (field.key == Keys.WEEKDAY_LANGUAGE && f.size > 5 && f[5].toInt() !in 0..5)
                    when {
                        // A 0x13 frame under 6 bytes (the watches send 17) is read by no setting here, as in gmw.json; the
                        // old decoder of a model without date order or weekday language still reads one of 3 to 5 bytes.
                        old == null || unknown || f.size < 6 -> assertNull("$name ${field.key} ${hex(f)}", got)
                        else -> assertEquals("$name ${field.key} ${hex(f)}", field.get(old), got)
                    }
                }
            }
        }
    }

    /** A setting the model table does not give the model is refused before anything is read or written. */
    @Test fun theSettingsTheModelLacksAreRefused() = runTest {
        for (name in names) {
            val watch = NoLink(name)
            val bound = Drivers.bind(watch)
            for (f in allFields.filter { !has(name, it.key) }) {
                assertTrue("$name ${f.key}", bound.get(f.key) is DriverResult.Unsupported)
                @Suppress("UNCHECKED_CAST")
                assertTrue("$name ${f.key}", bound.set(f.key as Key<Any>, f.values.first()) is DriverResult.Unsupported)
            }
            assertEquals(name, 0, watch.asked)
        }
    }

    // ---- Time adjustment (0x11) ----

    @Test fun theTimeAdjustmentWritesTheOldEncodersFrame() {
        val frames = listOf(
            "11 0F 0F 0F 06 00 50 00 04 00 01 00 80 37 D2", "11 0F 0F 0F 06 00 50 00 04 00 01 00 00 37 D2",
            "11 0F 0F 0F 06 00 50 00 04 00 01 00 05 1E D2", "11 0F 0F 0F 06 00 50 00 04 00 01 00 85 00 D2 00",
        )
        for (name in names) for (w in frames) {
            val f = bytes(w)
            val on = setting(name, Keys.TIME_ADJUSTMENT)
            val minutes = setting(name, Keys.TIME_ADJUSTMENT_MINUTES)
            val old = TimeAdjustmentIOFunctional.decode(w).getOrThrow()
            assertEquals("$name $w", old.isTimeAdjustmentSet, on.decode(f))
            assertEquals("$name $w", old.adjustmentTimeMinutes, minutes.decode(f))
            for (v in listOf(true, false)) {
                assertEquals("$name $w", hex(TimeAdjustmentIOFunctional.encode(w, v, old.adjustmentTimeMinutes).getOrThrow()), hex(on.encode(f, v)))
            }
            for (m in listOf(0, 15, 30, 59)) {
                assertEquals("$name $w", hex(TimeAdjustmentIOFunctional.encode(w, old.isTimeAdjustmentSet, m).getOrThrow()), hex(minutes.encode(f, m)))
            }
            assertNull(minutes.encode(f, 60))
        }
    }

    // ---- Alarms (0x15, 0x16) and the hourly signal ----

    private fun slotOf(a: Alarm) = AlarmSlot(a.hour, a.minute, a.enabled, a.oneTime, a.hasHourlyChime)
    private fun alarmJson(a: Alarm) = JSONObject(Gson().toJson(a))
    private fun oldFirst(a: Alarm) = AlarmsIO.fromJsonAlarmFirstAlarm(alarmJson(a))
    private fun oldRest(all: List<Alarm>) = AlarmsIO.fromJsonAlarmSecondaryAlarms(JSONArray().also { j -> all.forEach { j.put(alarmJson(it)) } })

    @Test fun alarmsDecodeAsTheAlarmDecoder() {
        val r = java.util.Random(1516)
        val random = (0 until 40).map { n ->
            val code = if (n % 2 == 0) 0x15 else 0x16
            ByteArray(if (code == 0x15) 5 else 17) { if (it == 0) code.toByte() else r.nextInt(256).toByte() }
        }
        for (name in names) {
            val spec = Drivers.files.fileFor(name)!!.settings.getValue("alarms")
            val wires = listOf("15 40 40 07 1E", "15 C0 40 17 3B", "15 80 40 06 00", "15 60 40 01 00", "15 00 00 0C 00",
                "16 40 40 08 00 60 40 09 0F 00 40 0A 1E C0 40 0B 2D", "16 00 40 00 00 20 40 17 3B 80 00 0C 00 E0 40 01 02") + random.map { hex(it)!! }
            for (wire in wires) {
                val old = AlarmsIOFunctional.parseReceivedAlarms(wire, info(name)).map(::slotOf)
                assertEquals("$name $wire", old, DataSettingCodec.decodeRecords(spec, bytes(wire))!!.map(DataDriver::slot))
                if (wire.startsWith("15")) assertEquals("$name $wire", old.single().hourlyChime, setting(name, Keys.HOURLY_SIGNAL).decode(bytes(wire)))
            }
        }
    }

    @Test fun alarmsAreWrittenAsTheOldWriterOnItsFrames() = runTest {
        val lists = listOf(
            listOf(Alarm(7, 30, true, hasHourlyChime = true), Alarm(8, 0, true, oneTime = true), Alarm(9, 15, false, oneTime = true), Alarm(10, 30, true), Alarm(23, 59, false)),
            listOf(Alarm(6, 0, false, oneTime = true), Alarm(0, 0, false), Alarm(12, 0, true, hasHourlyChime = true), Alarm(1, 2, true, oneTime = true), Alarm(5, 5, true)),
            listOf(Alarm(12, 0, true), Alarm(12, 0, false), Alarm(12, 0, false), Alarm(12, 0, false), Alarm(12, 0, false)),
        )
        for (name in names) for (from in lists) for (to in lists) {
            val watch = FakeConnection(name, mutableMapOf(0x15 to oldFirst(from[0]), 0x16 to oldRest(from)))
            val bound = Drivers.bind(watch)
            assertEquals(DriverResult.Ok(Unit), bound.set(Keys.ALARMS, to.map(::slotOf)))
            assertEquals("$name $to", hex(oldFirst(to[0])), hex(watch.frames[0x15]))
            assertEquals("$name $to", hex(oldRest(to)), hex(watch.frames[0x16]))
            val old = AlarmsIOFunctional.parseReceivedAlarms(hex(oldFirst(to[0]))!!, info(name)) + AlarmsIOFunctional.parseReceivedAlarms(hex(oldRest(to))!!, info(name))
            assertEquals(DriverResult.Ok(old.map(::slotOf)), bound.get(Keys.ALARMS))
        }
    }

    @Test fun theHourlySignalWritesTheOldFirstAlarm() {
        for (name in names) for (a in listOf(Alarm(7, 30, true), Alarm(7, 30, false, hasHourlyChime = true), Alarm(0, 0, true, hasHourlyChime = true), Alarm(23, 59, false))) {
            val f = oldFirst(a)
            val s = setting(name, Keys.HOURLY_SIGNAL)
            assertEquals("$name $a", a.hasHourlyChime, s.decode(f))
            for (v in listOf(true, false)) assertEquals("$name $a $v", hex(oldFirst(a.copy(hasHourlyChime = v))), hex(s.encode(f, v)))
        }
    }

    // ---- Through the checked write, and the parts that stay on today's code ----

    @Test fun settingsGoThroughTheCheckedWrite() = runTest {
        for (name in names) {
            val s = Settings(timeFormat = "24h", autoLight = true, buttonTone = true, lightDuration = "2s", dateFormat = "DD:MM", language = "French", DnD = true)
            val watch = FakeConnection(name, mutableMapOf(0x13 to oldFrame(name, s)))
            val bound = Drivers.bind(watch)
            assertEquals(DriverResult.Ok(Unit), bound.set(Keys.BUTTON_TONE, false))
            assertArrayEquals(name, oldFrame(name, s.copy(buttonTone = false)), watch.frames[0x13])
            assertEquals(DriverResult.Ok(Unit), bound.set(Keys.LIGHT_DURATION, "long"))
            assertArrayEquals(name, oldFrame(name, s.copy(buttonTone = false, lightDuration = "4s")), watch.frames[0x13])
            assertEquals(DriverResult.Ok("24h"), bound.get(Keys.TIME_FORMAT))
        }
    }

    @Test fun theCodePartsNeedTheLinkAndNothingIsSent() = runTest {
        for (name in names) {
            val watch = NoLink(name)
            val bound = Drivers.bind(watch)
            val keys = buildList<Pair<String, suspend () -> DriverResult<*>>> {
                add("time" to { bound.set(Keys.TIME, TimeSync("Europe/Brussels")) })
                add("button" to { bound.get(Keys.BUTTON) })
                if (has(name, Keys.HOME_TIME)) add("home" to { bound.get(Keys.HOME_TIME) })
                if (has(name, Keys.dstWatchState(0))) add("dst" to { bound.get(Keys.dstWatchState(0)) })
                if (has(name, Keys.worldCity(1))) add("city" to { bound.get(Keys.worldCity(1)) })
                if (has(name, Keys.REMINDERS)) add("reminders" to { bound.get(Keys.REMINDERS) })
                if (has(name, Keys.BATTERY)) add("battery" to { bound.get(Keys.BATTERY) })
                if (has(name, Keys.TEMPERATURE)) add("temperature" to { bound.get(Keys.TEMPERATURE) })
                if (has(name, Keys.STEPS_TODAY)) add("steps" to { bound.get(Keys.STEPS_TODAY) })
            }
            for ((what, call) in keys) {
                val r = call()
                assertTrue("$name $what $r", r is DriverResult.Unsupported && r.reason.contains("link engine"))
            }
            for (k in listOf(Keys.HOME_TIME, Keys.REMINDERS, Keys.BATTERY, Keys.TEMPERATURE, Keys.STEPS_TODAY).filter { !has(name, it) }) {
                val r = bound.get(k)
                assertTrue("$name $k $r", r is DriverResult.Unsupported && !r.reason.contains("link engine"))
            }
            assertEquals(name, 0, watch.asked)
        }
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
