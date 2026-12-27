package org.avmedia.gshockapi.driver

import com.google.gson.Gson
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
import org.avmedia.gshockapi.protocols.MipProtocol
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
 * The GW-B5600 and GW-B5600# on the GMW-B5000 family driver (two model entries in gmw.json). The model table gives them
 * the values of the GW and GCW_B5000 entries, which are those of the GMW-B5000, and StandardProtocol, so today's code
 * sends them the same frames. The oracle here is today's code with the GW-B5600's own model info.
 */
class GwB5600DriverTest {
    private val names = listOf("CASIO GW-B5600", "CASIO GW-B5600#")

    private fun hex(b: ByteArray?) = b?.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
    private fun bytes(s: String) = s.split(" ").map { it.toInt(16).toByte() }.toByteArray()
    private fun driver(name: String) = Drivers.driverFor(name) as GmwDriver
    private fun setting(name: String, key: Key<*>) = driver(name).frameSetting(key.id)!!

    // ---- The model table: the same facts and protocol as the GMW-B5000 ----

    @Test fun theModelTableGivesTheGmwValuesAndProtocol() {
        val gmw = WatchInfo.infoFor("CASIO GMW-B5000")
        assertEquals(WatchInfo.WatchModel.GW, WatchInfo.resolvedFor("CASIO GW-B5600").first)
        assertEquals(WatchInfo.WatchModel.GCW_B5000, WatchInfo.resolvedFor("CASIO GW-B5600#").first)
        for (name in names) {
            val info = WatchInfo.infoFor(name)
            assertEquals(name, gmw, info.copy(model = gmw.model))
            assertTrue(name, info.protocol === StandardProtocol)
        }
        // The GW-BX5600 is another model on another protocol and keeps it.
        assertTrue(WatchInfo.resolvedFor("CASIO GW-BX5600").second === MipProtocol)
        assertEquals("mip", Drivers.driverFor("CASIO GW-BX5600")?.id)
    }

    @Test fun theDriverIsTheGmwFamilysByExactName() {
        for (name in names) {
            assertEquals(name, "gmw", Drivers.driverFor(name)?.id)
            assertTrue(name, Drivers.driverFor(name) is GmwDriver)
        }
        for (name in listOf("CASIO GW-B5600X", "CASIO GW-B560", "CASIO GW-B5600##")) assertNull(name, Drivers.driverFor(name))
    }

    @Test fun theProfileIsTheModelTables() {
        for (name in names) {
            val i = WatchInfo.infoFor(name)
            val bound = Drivers.bind(NoLink(name))
            fun has(k: Key<*>) = bound.has(k)
            assertFalse(name, Drivers.files.fileFor(name)!!.keepsConnection)
            assertEquals(name, i.alwaysConnected, Drivers.files.fileFor(name)!!.keepsConnection)
            assertEquals(name, 5, Drivers.alarmCount(name))
            assertEquals(name, i.alarmCount, Drivers.alarmCount(name))
            assertEquals(name, listOf(6, 3), listOf(i.worldCitiesCount, i.dstCount))
            assertEquals(name, listOf("2s", "4s"), listOf(i.shortLightDuration, i.longLightDuration))
            assertEquals(name, i.hasAutoLight, has(Keys.AUTO_LIGHT))
            assertEquals(name, i.hasReminders, has(Keys.REMINDERS))
            assertEquals(name, i.hasBatteryLevel, has(Keys.BATTERY))
            assertEquals(name, i.hasTemperature, has(Keys.TEMPERATURE))
            assertEquals(name, i.worldCities, has(Keys.worldCity(5)))
            assertEquals(name, i.hasHomeTime, has(Keys.HOME_TIME) && has(Keys.dstWatchState(4)))
            assertEquals(name, i.hasTimeAdjustment, has(Keys.TIME_ADJUSTMENT))
            assertEquals(name, i.hasOperationTone, has(Keys.BUTTON_TONE))
            assertTrue(name, has(Keys.TIME) && has(Keys.HOURLY_SIGNAL) && has(Keys.ALARMS) && has(Keys.LIGHT_DURATION) && has(Keys.BUTTON))
            // No health and no notifications, as the GMW-B5000.
            for (k in listOf(Keys.LIFELOG, Keys.STEPS_TODAY, Keys.SLEEP, Keys.WORKOUTS, Keys.NOTIFICATION, Keys.CONDITION)) assertFalse("$name $k", has(k))
            // The same capabilities and settings as the GMW-B5000.
            assertEquals(name, Drivers.capabilities("CASIO GMW-B5000"), Drivers.capabilities(name))
            assertEquals(name, Drivers.files.fileFor("CASIO GMW-B5000")!!.settings, Drivers.files.fileFor(name)!!.settings)
        }
    }

    @Test fun theGmwModelsAreUnchanged() {
        val own = DataFile.load(File("src/main/resources/" + Drivers.GMW_FILE).readText()).getOrThrow()
        for (name in listOf("CASIO GMW-B5000", "CASIO MRG-B5000", "CASIO GCW-B5000")) {
            val f = Drivers.files.fileFor(name)!!
            assertEquals(name, "gmw", f.id)
            assertEquals(name, own.capabilities, f.capabilities)
            assertEquals(name, own.settings, f.settings)
            assertFalse(name, f.keepsConnection)
        }
    }

    // ---- Settings (0x13) ----

    private val languages = listOf("English", "Spanish", "French", "German", "Italian", "Russian")

    private class Field(val key: Key<*>, val values: List<Any>, val get: (Settings) -> Any, val put: (Settings, Any) -> Settings)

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

    private fun oldFrame(name: String, s: Settings): ByteArray = SettingsIOFunctional.encode(JSONObject(Gson().toJson(s)), WatchInfo.infoFor(name))

    @Test fun everySettingWritesTheOldEncodersFrame() {
        for (name in names) {
            for (tf in listOf("12h", "24h")) for (ps in listOf(true, false)) for (al in listOf(true, false)) for (bt in listOf(true, false))
                for (ld in listOf("2s", "4s")) for (df in listOf("MM:DD", "DD:MM")) for (lang in languages) {
                    val s = Settings(timeFormat = tf, powerSavingMode = ps, autoLight = al, buttonTone = bt, lightDuration = ld, dateFormat = df, language = lang)
                    val before = oldFrame(name, s)
                    for (f in fields) {
                        val codec = setting(name, f.key)
                        assertEquals("$name ${f.key} read of ${hex(before)}", f.get(s), codec.decode(before))
                        for (v in f.values) assertEquals("$name ${f.key} = $v on ${hex(before)}", hex(oldFrame(name, f.put(s, v))), hex(codec.encode(before, v)))
                    }
                }
        }
    }

    @Test fun everySettingReadsAsTheOldDecoderOnAnyFrame() {
        val r = java.util.Random(5600)
        for (name in names) {
            for (n in 0 until 400) {
                val size = listOf(5, 6, 12, 13, 17)[n % 5]
                val f = ByteArray(size) { if (it == 0) 0x13 else r.nextInt(256).toByte() }
                if (size > 5 && n % 7 != 0) { f[4] = r.nextInt(2).toByte(); f[5] = r.nextInt(6).toByte() }
                val old = SettingsIOFunctional.decode(hex(f)!!, WatchInfo.infoFor(name)).getOrNull()
                for (field in fields) {
                    val got = setting(name, field.key).decode(f)
                    val unknown = (field.key == Keys.DATE_FORMAT && f.size > 4 && f[4].toInt() !in 0..1) ||
                        (field.key == Keys.WEEKDAY_LANGUAGE && f.size > 5 && f[5].toInt() !in 0..5)
                    when {
                        old == null || unknown -> assertNull("$name ${field.key} ${hex(f)}", got)
                        else -> assertEquals("$name ${field.key} ${hex(f)}", field.get(old), got)
                    }
                }
            }
        }
    }

    // ---- Time adjustment (0x11) ----

    @Test fun theTimeAdjustmentWritesTheOldEncodersFrame() {
        for (name in names) for (w in listOf("11 0F 0F 0F 06 00 50 00 04 00 01 00 80 37 D2", "11 0F 0F 0F 06 00 50 00 04 00 01 00 05 1E D2")) {
            val f = bytes(w)
            val old = TimeAdjustmentIOFunctional.decode(w).getOrThrow()
            assertEquals(w, old.isTimeAdjustmentSet, setting(name, Keys.TIME_ADJUSTMENT).decode(f))
            assertEquals(w, old.adjustmentTimeMinutes, setting(name, Keys.TIME_ADJUSTMENT_MINUTES).decode(f))
            for (v in listOf(true, false)) {
                assertEquals(w, hex(TimeAdjustmentIOFunctional.encode(w, v, old.adjustmentTimeMinutes).getOrThrow()), hex(setting(name, Keys.TIME_ADJUSTMENT).encode(f, v)))
            }
            for (m in listOf(0, 30, 59)) {
                assertEquals(w, hex(TimeAdjustmentIOFunctional.encode(w, old.isTimeAdjustmentSet, m).getOrThrow()), hex(setting(name, Keys.TIME_ADJUSTMENT_MINUTES).encode(f, m)))
            }
        }
    }

    // ---- Alarms (0x15, 0x16) and the hourly signal ----

    private fun slotOf(a: Alarm) = AlarmSlot(a.hour, a.minute, a.enabled, a.oneTime, a.hasHourlyChime)
    private fun alarmJson(a: Alarm) = JSONObject(Gson().toJson(a))
    private fun oldFirst(a: Alarm) = AlarmsIO.fromJsonAlarmFirstAlarm(alarmJson(a))
    private fun oldRest(all: List<Alarm>) = AlarmsIO.fromJsonAlarmSecondaryAlarms(JSONArray().also { j -> all.forEach { j.put(alarmJson(it)) } })

    @Test fun alarmsDecodeAsTheAlarmDecoder() {
        for (name in names) {
            val spec = Drivers.files.fileFor(name)!!.settings.getValue("alarms")
            for (wire in listOf("15 40 40 07 1E", "15 C0 40 17 3B", "15 60 40 01 00", "16 40 40 08 00 60 40 09 0F 00 40 0A 1E C0 40 0B 2D")) {
                val old = AlarmsIOFunctional.parseReceivedAlarms(wire, WatchInfo.infoFor(name)).map(::slotOf)
                assertEquals("$name $wire", old, DataSettingCodec.decodeRecords(spec, bytes(wire))!!.map(DataDriver::slot))
                if (wire.startsWith("15")) assertEquals(wire, old.single().hourlyChime, setting(name, Keys.HOURLY_SIGNAL).decode(bytes(wire)))
            }
        }
    }

    @Test fun alarmsAreWrittenAsTheOldWriterOnItsFrames() = runTest {
        val lists = listOf(
            listOf(Alarm(7, 30, true, hasHourlyChime = true), Alarm(8, 0, true, oneTime = true), Alarm(9, 15, false, oneTime = true), Alarm(10, 30, true), Alarm(23, 59, false)),
            listOf(Alarm(6, 0, false, oneTime = true), Alarm(0, 0, false), Alarm(12, 0, true, hasHourlyChime = true), Alarm(1, 2, true, oneTime = true), Alarm(5, 5, true)),
        )
        for (name in names) for (from in lists) for (to in lists) {
            val watch = FakeConnection(name, mutableMapOf(0x15 to oldFirst(from[0]), 0x16 to oldRest(from)))
            val bound = Drivers.bind(watch)
            assertEquals(DriverResult.Ok(Unit), bound.set(Keys.ALARMS, to.map(::slotOf)))
            assertEquals("$name $to", hex(oldFirst(to[0])), hex(watch.frames[0x15]))
            assertEquals("$name $to", hex(oldRest(to)), hex(watch.frames[0x16]))
            val info = WatchInfo.infoFor(name)
            val old = AlarmsIOFunctional.parseReceivedAlarms(hex(oldFirst(to[0]))!!, info) + AlarmsIOFunctional.parseReceivedAlarms(hex(oldRest(to))!!, info)
            assertEquals(DriverResult.Ok(old.map(::slotOf)), bound.get(Keys.ALARMS))
        }
    }

    @Test fun theHourlySignalWritesTheOldFirstAlarm() {
        for (name in names) for (a in listOf(Alarm(7, 30, true), Alarm(0, 0, true, hasHourlyChime = true))) {
            val f = oldFirst(a)
            for (v in listOf(true, false)) assertEquals("$name $a $v", hex(oldFirst(a.copy(hasHourlyChime = v))), hex(setting(name, Keys.HOURLY_SIGNAL).encode(f, v)))
        }
    }

    // ---- Through the checked write, and the parts that stay on today's code ----

    @Test fun settingsGoThroughTheCheckedWrite() = runTest {
        for (name in names) {
            val s = Settings(timeFormat = "24h", autoLight = true, buttonTone = true, lightDuration = "2s", dateFormat = "DD:MM", language = "French")
            val watch = FakeConnection(name, mutableMapOf(0x13 to oldFrame(name, s)))
            val bound = Drivers.bind(watch)
            assertEquals(DriverResult.Ok(Unit), bound.set(Keys.BUTTON_TONE, false))
            assertArrayEquals(oldFrame(name, s.copy(buttonTone = false)), watch.frames[0x13])
            assertEquals(DriverResult.Ok(Unit), bound.set(Keys.AUTO_LIGHT, false))
            assertArrayEquals(oldFrame(name, s.copy(buttonTone = false, autoLight = false)), watch.frames[0x13])
            assertEquals(DriverResult.Ok("french"), bound.get(Keys.WEEKDAY_LANGUAGE))
        }
    }

    @Test fun theCodePartsNeedTheLinkAndNothingIsSent() = runTest {
        for (name in names) {
            val watch = NoLink(name)
            val bound = Drivers.bind(watch)
            for (r in listOf(
                bound.set(Keys.TIME, TimeSync("Europe/Brussels")), bound.get(Keys.HOME_TIME), bound.get(Keys.worldCity(5)), bound.get(Keys.dstWatchState(4)),
                bound.get(Keys.REMINDERS), bound.get(Keys.BATTERY), bound.get(Keys.TEMPERATURE), bound.get(Keys.BUTTON),
            )) assertTrue("$name $r", r is DriverResult.Unsupported && r.reason.contains("link engine"))
            assertEquals(0, watch.asked)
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
