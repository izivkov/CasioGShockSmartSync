package org.avmedia.gshockapi.driver

import com.google.gson.Gson
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.avmedia.gshockapi.WatchInfo
import org.avmedia.gshockapi.ble.GetSetMode
import org.avmedia.gshockapi.io.AlarmsIO
import org.avmedia.gshockapi.io.AlarmsIOFunctional
import org.avmedia.gshockapi.io.BLEAction
import org.avmedia.gshockapi.io.SafeSettingWrite
import org.avmedia.gshockapi.io.SettingWriteResult
import org.avmedia.gshockapi.io.SettingsIOFunctional
import org.avmedia.gshockapi.io.TimeAdjustmentIOFunctional
import org.avmedia.gshockapi.link.LinkState
import org.avmedia.gshockapi.model.Alarm
import org.avmedia.gshockapi.model.Settings
import org.avmedia.gshockapi.protocols.AnalogueProtocol
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The AnalogueProtocol family driver (mtg.json, [MtgDriver]) against today's code paths for these models, used as the
 * oracle: the frames the old settings, time adjustment and alarm encoders make for each model's own model info, and the
 * values their decoders give, for the same inputs. On a frame the old encoder made itself the driver's
 * read-change-write gives the same bytes.
 */
class MtgDriverTest {
    private val text = File("src/main/resources/" + Drivers.MTG_FILE).readText()
    private val file = DataFile.load(text).getOrThrow()
    private val driver = MtgDriver(file)
    private val names = listOf("CASIO MTG-B1000", "CASIO MTG-B3000", "CASIO MTG-B3100")

    private fun hex(b: ByteArray?) = b?.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
    private fun bytes(s: String) = s.split(" ").map { it.toInt(16).toByte() }.toByteArray()
    private fun setting(key: Key<*>) = driver.frameSetting(key.id)!!

    /** Every model name of the table, from its source. */
    private val tableNames: List<String> by lazy {
        Regex("""put\("([^"]+)", WatchModel\.\w+\)""").findAll(File("src/main/java/org/avmedia/gshockapi/WatchInfo.kt").readText())
            .map { "CASIO " + it.groupValues[1] }.toList()
    }

    // ---- Profile and wiring ----

    @Test fun everyAnalogueModelOfTheTableHasThisFileAndNoOtherModelDoes() {
        val analogue = tableNames.filter { WatchInfo.resolvedFor(it).second === AnalogueProtocol }
        assertEquals(names.toSet(), analogue.toSet())
        assertEquals(names.map(DataFile::modelName), file.models.map { it.name })
        for (name in tableNames) {
            val d = Drivers.driverFor(name)
            assertEquals(name, name in analogue, d is MtgDriver)
            assertTrue(name, d !is ProtocolDriver || d.id != "analogue")
        }
    }

    @Test fun theProfileIsTheModelTables() {
        assertFalse(file.keepsConnection)
        for (name in names) {
            val i = WatchInfo.infoFor(name)
            val bound = Drivers.bind(NoLink(name))
            fun has(k: Key<*>) = bound.has(k)
            assertTrue(name, bound.driver is MtgDriver)
            assertEquals(name, i.alwaysConnected, file.keepsConnection)
            assertEquals(name, 1, i.alarmCount)
            assertEquals(name, i.alarmCount, Drivers.alarmCount(name))
            assertEquals(name, i.hasTimeFormat, has(Keys.TIME_FORMAT))
            assertEquals(name, i.hasDateFormat, has(Keys.DATE_FORMAT))
            assertEquals(name, i.weekLanguageSupported, has(Keys.WEEKDAY_LANGUAGE))
            assertEquals(name, i.hasPowerSavingMode, has(Keys.POWER_SAVING))
            assertEquals(name, i.hasAutoLight, has(Keys.AUTO_LIGHT))
            assertEquals(name, i.hasLight, has(Keys.LIGHT_DURATION))
            assertEquals(name, i.hasOperationTone, has(Keys.BUTTON_TONE))
            assertEquals(name, i.hasTimeAdjustment, has(Keys.TIME_ADJUSTMENT))
            assertEquals(name, i.hasTimeAdjustmentMinutes, has(Keys.TIME_ADJUSTMENT_MINUTES))
            assertEquals(name, i.hasReminders, has(Keys.REMINDERS))
            assertEquals(name, i.hasBatteryLevel, has(Keys.BATTERY))
            assertEquals(name, i.hasTemperature, has(Keys.TEMPERATURE))
            assertEquals(name, i.hasHomeTime, has(Keys.HOME_TIME) && has(Keys.dstWatchState(0)))
            assertEquals(name, i.worldCities, has(Keys.worldCity(0)))
            // No hourly signal (hasHourlyChime false, not in the settings either).
            assertFalse(name, i.hasHourlyChime || i.chimeInSettings)
            assertFalse(name, has(Keys.HOURLY_SIGNAL))
            assertTrue(name, has(Keys.TIME) && has(Keys.ALARMS) && has(Keys.BUTTON))
            // No health and no phone notifications.
            for (k in listOf(Keys.LIFELOG, Keys.STEPS_TODAY, Keys.SLEEP, Keys.WORKOUTS, Keys.NOTIFICATION, Keys.CONDITION)) assertFalse("$name $k", has(k))
        }
        // The task's profile, as the table has it.
        val b1000 = WatchInfo.infoFor("CASIO MTG-B1000")
        assertEquals(listOf(6, 3), listOf(b1000.worldCitiesCount, b1000.dstCount))
        for (n in listOf("CASIO MTG-B3000", "CASIO MTG-B3100")) {
            val i = WatchInfo.infoFor(n)
            assertEquals(listOf(2, 1), listOf(i.worldCitiesCount, i.dstCount))
            assertFalse(i.hasTimeFormat || i.hasDateFormat || i.weekLanguageSupported || i.hasPowerSavingMode)
        }
    }

    /** World cities and DST states only up to the model's count, refused before anything is sent. */
    @Test fun worldCitiesAndDstStatesStopAtTheModelsCount() = runTest {
        for (name in names) {
            val i = WatchInfo.infoFor(name)
            val watch = NoLink(name)
            val bound = Drivers.bind(watch)
            for (c in 0 until 6) {
                val r = bound.get(Keys.worldCity(c))
                assertTrue("$name $c $r", r is DriverResult.Unsupported && (r.reason.contains("link engine") == c < i.worldCitiesCount))
            }
            for (s in listOf(0, 2, 4, 1)) {
                val r = bound.get(Keys.dstWatchState(s))
                val known = s in MtgDriver.DST_STATES.take(i.dstCount)
                assertTrue("$name $s $r", r is DriverResult.Unsupported && (r.reason.contains("link engine") == known))
            }
            assertEquals(0, watch.asked)
        }
    }

    // ---- Settings (0x13): the old encoder's frames, the old decoder's values, per model ----

    private class Field(val key: Key<*>, val values: List<Any>, val get: (Settings) -> Any, val put: (Settings, Any) -> Settings)

    private val languages = listOf("English", "Spanish", "French", "German", "Italian", "Russian")
    private val allFields = listOf(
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

    /** The settings keys [name] has, each a field of the old Settings. */
    private fun fieldsOf(name: String): List<Field> {
        val caps = Drivers.bind(NoLink(name)).capabilities
        return allFields.filter { it.key.id in caps }
    }

    private fun oldFrame(name: String, s: Settings): ByteArray = SettingsIOFunctional.encode(JSONObject(Gson().toJson(s)), WatchInfo.infoFor(name))

    private fun oldRead(name: String, f: ByteArray): Settings? = SettingsIOFunctional.decode(hex(f)!!, WatchInfo.infoFor(name)).getOrNull()

    @Test fun theSettingsKeysAreTheOnesTheOldCodeHas() {
        assertEquals(allFields.map { it.key }, fieldsOf("CASIO MTG-B1000").map { it.key })
        for (n in listOf("CASIO MTG-B3000", "CASIO MTG-B3100")) assertEquals(listOf(Keys.BUTTON_TONE, Keys.LIGHT_DURATION), fieldsOf(n).map { it.key })
    }

    @Test fun everySettingWritesTheOldEncodersFrame() {
        for (name in names) {
            val size = WatchInfo.infoFor(name).settingsSize
            val fields = fieldsOf(name)
            // Every combination of the old Settings, also of the fields the model's encoder ignores or forces.
            for (tf in listOf("12h", "24h")) for (ps in listOf(true, false)) for (al in listOf(true, false)) for (bt in listOf(true, false))
                for (ld in listOf("2s", "4s")) for (df in listOf("MM:DD", "DD:MM")) for (lang in languages) {
                    val s = Settings(timeFormat = tf, powerSavingMode = ps, autoLight = al, buttonTone = bt, lightDuration = ld, dateFormat = df, language = lang)
                    val before = oldFrame(name, s)
                    assertEquals(name, size, before.size)
                    for (f in fields) {
                        val codec = setting(f.key)
                        assertEquals("$name ${f.key} read of ${hex(before)}", f.get(oldRead(name, before)!!), codec.decode(before))
                        assertEquals("$name ${f.key} read of ${hex(before)}", f.get(s), codec.decode(before))
                        for (v in f.values) {
                            assertEquals("$name ${f.key} = $v on ${hex(before)}", hex(oldFrame(name, f.put(s, v))), hex(codec.encode(before, v)))
                        }
                    }
                }
        }
        assertEquals(listOf(17, 12, 12), names.map { WatchInfo.infoFor(it).settingsSize })
    }

    @Test fun everySettingReadsAsTheOldDecoderOnAnyFrame() {
        val r = java.util.Random(1000)
        for (name in names) {
            val fields = fieldsOf(name)
            val b3000 = !WatchInfo.infoFor(name).hasTimeFormat
            for (n in 0 until 500) {
                val size = listOf(3, 5, 6, 12, 13, 17)[n % 6]
                val f = ByteArray(size) { if (it == 0) 0x13 else r.nextInt(256).toByte() }
                if (size > 5 && n % 7 != 0) { f[4] = r.nextInt(2).toByte(); f[5] = r.nextInt(6).toByte() }
                val old = oldRead(name, f)
                for (field in fields) {
                    val got = setting(field.key).decode(f)
                    val unknown = (field.key == Keys.DATE_FORMAT && size > 4 && f[4].toInt() !in 0..1) || (field.key == Keys.WEEKDAY_LANGUAGE && size > 5 && f[5].toInt() !in 0..5)
                    when {
                        old == null -> assertNull("$name ${field.key} ${hex(f)}", got)
                        // The old MTG-B3000 decoder reads bytes 1 and 2 only, so it reads a frame of 3 to 5 bytes (its frame
                        // has 12); the file's settings need 6 bytes, as the MTG-B1000's decoder does. A frame that short is not read.
                        b3000 && size < 6 -> assertNull("$name ${field.key} ${hex(f)}", got)
                        // An unknown date order or language: the old decoder guesses MM:DD and English, the driver does not.
                        unknown -> assertNull("$name ${field.key} ${hex(f)}", got)
                        else -> assertEquals("$name ${field.key} ${hex(f)}", field.get(old), got)
                    }
                }
            }
        }
    }

    // ---- Time adjustment (0x11) ----

    @Test fun theTimeAdjustmentWritesTheOldEncodersFrame() {
        val r = java.util.Random(11)
        val frames = listOf(
            "11 0F 0F 0F 06 00 50 00 04 00 01 00 80 37 D2", "11 0F 0F 0F 06 00 50 00 04 00 01 00 00 37 D2",
            "11 0F 0F 0F 06 00 50 00 04 00 01 00 05 1E D2", "11 0F 0F 0F 06 00 50 00 04 00 01 00 85 00 D2 00",
        ) + (0 until 40).map { n -> hex(ByteArray(14 + n % 3) { if (it == 0) 0x11 else if (it == 13) r.nextInt(60).toByte() else r.nextInt(256).toByte() })!! }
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
    }

    // ---- The one alarm (0x15) ----

    private val spec get() = file.settings.getValue("alarms")
    private fun slotOf(a: Alarm) = AlarmSlot(a.hour, a.minute, a.enabled, a.oneTime, a.hasHourlyChime)
    private fun alarmJson(a: Alarm) = JSONObject(Gson().toJson(a))
    private fun oldFirst(a: Alarm) = AlarmsIO.fromJsonAlarmFirstAlarm(alarmJson(a))

    /** What the old writer sends for an alarm count of 1: only the first alarm's 0x15 frame. */
    private fun oldWrites(all: List<Alarm>): List<String> =
        AlarmsIOFunctional.buildSetCommand(JSONObject().put("value", JSONArray().also { j -> all.forEach { j.put(alarmJson(it)) } }).toString(), 1)
            .getOrThrow().map { (it as BLEAction.Write).also { w -> assertEquals(GetSetMode.SET, w.mode) }.data }.map { hex(it)!! }

    private val alarms: List<Alarm> = buildList {
        for (en in listOf(true, false)) for (chime in listOf(true, false)) for (once in listOf(true, false))
            for ((h, m) in listOf(0 to 0, 7 to 30, 12 to 5, 23 to 59)) add(Alarm(h, m, en, hasHourlyChime = chime, oneTime = once))
    }

    @Test fun theOldCodeReadsAndWritesOnly0x15() {
        assertEquals(listOf("15"), AlarmsIOFunctional.buildFetchCommands(1).map { hex((it as BLEAction.Write).data) })
        assertEquals(listOf(0x15), spec.frames.map { it.code })
        assertEquals(1, oldWrites(alarms.take(3)).size)
    }

    @Test fun theAlarmDecodesAsTheOldDecoderOnAnyFrame() = runTest {
        val r = java.util.Random(15)
        for (name in names) {
            val info = WatchInfo.infoFor(name)
            val frames = listOf("15 40 40 07 1E", "15 C0 40 17 3B", "15 E0 40 06 00", "15 60 40 01 00", "15 00 00 0C 00", "15 FF FF FF FF", "15 C0 40 07") +
                (0 until 200).map { hex(ByteArray(5 + it % 2) { i -> if (i == 0) 0x15 else r.nextInt(256).toByte() })!! }
            for (wire in frames) {
                val old = AlarmsIOFunctional.parseReceivedAlarms(wire, info).map(::slotOf)
                // The hourly chime bit is never read on these models.
                assertTrue(wire, old.none { it.hourlyChime })
                val watch = FakeConnection(name, mutableMapOf(0x15 to bytes(wire)))
                val got = Drivers.bind(watch).get(Keys.ALARMS)
                if (bytes(wire).size < 5) {
                    // A frame too short for its alarm: the old decoder makes an alarm of default values (00:00, off), the driver none.
                    assertEquals(wire, listOf(AlarmSlot(0, 0, false)), old)
                    assertEquals("$name $wire", DriverResult.Ok(emptyList<AlarmSlot>()), got)
                } else {
                    assertEquals("$name $wire", DriverResult.Ok(old), got)
                }
            }
        }
    }

    @Test fun theAlarmIsWrittenAsTheOldWriterOnItsFrames() = runTest {
        for (name in names) for (from in alarms) for (to in alarms) {
            val watch = FakeConnection(name, mutableMapOf(0x15 to oldFirst(from)))
            val bound = Drivers.bind(watch)
            assertEquals(DriverResult.Ok(Unit), bound.set(Keys.ALARMS, listOf(slotOf(to))))
            assertEquals("$name $from -> $to", oldWrites(listOf(to)), listOf(hex(watch.frames[0x15])))
            assertEquals(setOf(0x15), watch.frames.keys)
            // And read back as the old decoder reads what the old writer wrote.
            val old = AlarmsIOFunctional.parseReceivedAlarms(hex(oldFirst(to))!!, WatchInfo.infoFor(name)).map(::slotOf)
            assertEquals(DriverResult.Ok(old), bound.get(Keys.ALARMS))
        }
    }

    // ---- Through the checked write, and the parts that stay on today's code ----

    @Test fun settingsGoThroughTheCheckedWrite() = runTest {
        val s = Settings(timeFormat = "24h", autoLight = true, buttonTone = true, lightDuration = "2s", dateFormat = "DD:MM", language = "German")
        val watch = FakeConnection("CASIO MTG-B1000", mutableMapOf(0x13 to oldFrame("CASIO MTG-B1000", s)))
        val bound = Drivers.bind(watch)
        assertEquals(DriverResult.Ok(true), bound.get(Keys.BUTTON_TONE))
        assertEquals(DriverResult.Ok(Unit), bound.set(Keys.BUTTON_TONE, false))
        assertArrayEquals(oldFrame("CASIO MTG-B1000", s.copy(buttonTone = false)), watch.frames[0x13])
        assertEquals(DriverResult.Ok("german"), bound.get(Keys.WEEKDAY_LANGUAGE))

        val b3 = Settings(buttonTone = true, lightDuration = "4s")
        val w3 = FakeConnection("CASIO MTG-B3000", mutableMapOf(0x13 to oldFrame("CASIO MTG-B3000", b3)))
        val bound3 = Drivers.bind(w3)
        assertEquals(DriverResult.Ok("long"), bound3.get(Keys.LIGHT_DURATION))
        assertEquals(DriverResult.Ok(Unit), bound3.set(Keys.LIGHT_DURATION, "short"))
        assertArrayEquals(oldFrame("CASIO MTG-B3000", b3.copy(lightDuration = "2s")), w3.frames[0x13])
        val writes = w3.writes
        for (k in listOf(Keys.TIME_FORMAT, Keys.DATE_FORMAT, Keys.WEEKDAY_LANGUAGE, Keys.POWER_SAVING, Keys.AUTO_LIGHT, Keys.HOURLY_SIGNAL, Keys.REMINDERS)) {
            assertTrue("$k", bound3.get(k) is DriverResult.Unsupported)
        }
        assertTrue(bound3.set(Keys.TIME_FORMAT, "12h") is DriverResult.Unsupported)
        assertEquals(writes, w3.writes)
        assertTrue(bound.set(Keys.TEMPERATURE, 20) is DriverResult.Unsupported) // read-only
    }

    @Test fun theCodePartsNeedTheLinkAndNothingIsSent() = runTest {
        for (name in names) {
            val watch = NoLink(name)
            val bound = Drivers.bind(watch)
            val results = listOfNotNull(
                bound.set(Keys.TIME, TimeSync("Europe/Brussels")), bound.get(Keys.HOME_TIME), bound.get(Keys.worldCity(1)), bound.get(Keys.dstWatchState(0)),
                bound.get(Keys.BATTERY), bound.get(Keys.TEMPERATURE), bound.get(Keys.BUTTON),
                if (bound.has(Keys.REMINDERS)) bound.get(Keys.REMINDERS) else null,
            )
            for (r in results) assertTrue("$name $r", r is DriverResult.Unsupported && r.reason.contains("link engine"))
            assertNotNull(results.firstOrNull())
            assertEquals(0, watch.asked)
        }
    }

    @Test fun otherModelsKeepTheirDriver() {
        for (n in listOf("CASIO GMW-B5000", "CASIO MRG-B5000", "CASIO GCW-B5000", "CASIO GW-B5600", "CASIO GW-B5600#")) assertEquals(n, "gmw", Drivers.driverFor(n)?.id)
        assertTrue(Drivers.driverFor("CASIO DW-H5600") is H5600Driver)
        assertTrue(Drivers.driverFor("CASIO GBX-H5600") is H5600Driver)
        assertEquals("mip", Drivers.driverFor("CASIO GW-BX5600")?.id)
        assertEquals("gmw", Drivers.driverFor("CASIO GMW-BZ5000")?.id)
        assertTrue(Drivers.driverFor("CASIO GSR-H1000") is ProtocolDriver)
        assertTrue(Drivers.driverFor("CASIO OCW-S400") !is MtgDriver)
        for (n in listOf("CASIO MTG-B1000X", "CASIO MTG-B", "CASIO MTG-B2000")) assertTrue(n, Drivers.driverFor(n) !is MtgDriver)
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
