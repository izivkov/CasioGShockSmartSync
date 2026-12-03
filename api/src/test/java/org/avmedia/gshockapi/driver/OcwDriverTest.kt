package org.avmedia.gshockapi.driver

import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.avmedia.gshockapi.WatchInfo
import org.avmedia.gshockapi.io.SafeSettingWrite
import org.avmedia.gshockapi.io.SettingWriteResult
import org.avmedia.gshockapi.io.TimeAdjustmentIOFunctional
import org.avmedia.gshockapi.link.LinkState
import org.avmedia.gshockapi.protocols.OceanusProtocol
import org.avmedia.gshockapi.protocols.OceanusTimeSync
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The OceanusProtocol family driver (ocw.json, [OcwDriver]) against today's code for these models: the profile of the
 * model table, the automatic time adjustment (0x11) as the old encoder and decoder have it, written only on the
 * connection kind OceanusProtocol writes its BLE settings on, and the time sync, battery and temperature on today's code.
 */
class OcwDriverTest {
    private val text = File("src/main/resources/" + Drivers.OCW_FILE).readText()
    private val file = DataFile.load(text).getOrThrow()
    private val names = listOf("CASIO OCW-S400", "CASIO OCW-S7000")

    private fun hex(b: ByteArray?) = b?.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
    private fun bytes(s: String) = s.split(" ").map { it.toInt(16).toByte() }.toByteArray()
    private val setting get() = OcwDriver(file).frameSetting(Keys.TIME_ADJUSTMENT.id)!!

    private val tableNames: List<String> by lazy {
        Regex("""put\("([^"]+)", WatchModel\.\w+\)""").findAll(File("src/main/java/org/avmedia/gshockapi/WatchInfo.kt").readText())
            .map { "CASIO " + it.groupValues[1] }.toList()
    }

    @Test fun everyOceanusModelOfTheTableHasThisFileAndNoOtherModelDoes() {
        val oceanus = tableNames.filter { WatchInfo.resolvedFor(it).second === OceanusProtocol }
        assertEquals(names.toSet(), oceanus.toSet())
        assertEquals(names.map(DataFile::modelName), file.models.map { it.name })
        for (name in tableNames) {
            val d = Drivers.driverFor(name)
            assertEquals(name, name in oceanus, d is OcwDriver)
            assertTrue(name, d !is ProtocolDriver || d.id != "oceanus")
        }
    }

    @Test fun theProfileIsTheModelTables() {
        assertFalse(file.keepsConnection)
        for (name in names) {
            val i = WatchInfo.infoFor(name)
            val bound = Drivers.bind(NoLink(name))
            fun has(k: Key<*>) = bound.has(k)
            assertTrue(name, bound.driver is OcwDriver)
            assertEquals(name, i.alwaysConnected, file.keepsConnection)
            assertEquals(name, 0, i.alarmCount)
            assertNull(name, Drivers.alarmCount(name))
            assertEquals(name, i.alarmCount > 0, has(Keys.ALARMS))
            assertEquals(name, i.worldCities || i.hasWorldCities, has(Keys.worldCity(0)))
            assertEquals(name, i.hasHomeTime, has(Keys.HOME_TIME) || has(Keys.dstWatchState(0)))
            assertEquals(name, i.hasTimeAdjustment, has(Keys.TIME_ADJUSTMENT))
            assertEquals(name, i.hasTimeAdjustmentMinutes, has(Keys.TIME_ADJUSTMENT_MINUTES))
            assertEquals(name, i.hasBatteryLevel, has(Keys.BATTERY))
            assertEquals(name, i.hasTemperature, has(Keys.TEMPERATURE))
            assertEquals(name, i.hasAppNotifications, has(Keys.NOTIFICATION))
            assertEquals(name, i.hasReminders, has(Keys.REMINDERS))
            assertFalse(name, i.hasTimer || i.hasLight || i.hasOperationTone || i.hasWatchSettings || i.hasHourlyChime)
            assertTrue(name, has(Keys.TIME) && has(Keys.BUTTON))
            assertEquals(name, setOf("time.sync", "time.adjustment", "battery.level", "watch.temperature", "connection.button"), bound.capabilities)
        }
        val facts = com.google.gson.JsonParser.parseString(text).asJsonObject.getAsJsonObject("facts")
        val i = WatchInfo.infoFor("CASIO OCW-S400")
        assertEquals(listOf(i.batteryLevelLowerLimit, i.batteryLevelUpperLimit), listOf("min", "max").map { facts.getAsJsonObject("battery").get(it).asInt })
        assertEquals(OceanusTimeSync.SETTINGS_KIND, facts.get("settings_connection_kind").asInt)
        assertEquals(OceanusTimeSync.TIME_SYNC_KINDS, facts.getAsJsonArray("time_sync_connection_kinds").map { it.asInt }.toSet())
    }

    @Test fun theTimeAdjustmentReadsAndWritesAsTheOldCode() {
        val r = java.util.Random(400)
        val frames = listOf(hex(OceanusTimeSync.PAIRING_BLE_SETTINGS)!!, "11 0F 0F 0F 06 00 50 00 04 00 01 00 80 1E 03", "11 0F 0F 0F 06 00 50 00 04 00 01 00 7F 00 03") +
            (0 until 200).map { n -> hex(ByteArray(14 + n % 3) { if (it == 0) 0x11 else r.nextInt(256).toByte() })!! }
        for (w in frames) {
            val f = bytes(w)
            val old = TimeAdjustmentIOFunctional.decode(w).getOrThrow()
            assertEquals(w, old.isTimeAdjustmentSet, setting.decode(f))
            // These models have no minute setting: the old encoder writes back the minute it is given, here the frame's own
            // byte. (Given the old decoder's value, a byte over 59 would come back as 30; the driver keeps the byte.)
            val minute = f[13].toInt() and 0xFF
            for (v in listOf(true, false)) {
                val wanted = TimeAdjustmentIOFunctional.encode(w, v, minute).getOrThrow()
                assertEquals(w, hex(wanted), hex(setting.encode(f, v)))
            }
        }
        assertNull(setting.decode(bytes("11 0F 0F 0F 06 00 50 00 04 00 01 00 80")))
    }

    @Test fun theTimeAdjustmentIsWrittenOnlyOnTheSettingsConnection() = runTest {
        for (name in names) for (kind in listOf(null, 0, 1, 2, 3, 4)) {
            val watch = FakeConnection(name, mutableMapOf(0x11 to OceanusTimeSync.PAIRING_BLE_SETTINGS.copyOf()))
            val bound = BoundWatch(watch, OcwDriver(Drivers.files.fileFor(name)!!) { kind })
            assertEquals(DriverResult.Ok(true), bound.get(Keys.TIME_ADJUSTMENT))
            val r = bound.set(Keys.TIME_ADJUSTMENT, false)
            if (kind == OceanusTimeSync.SETTINGS_KIND) {
                assertEquals("$name $kind", DriverResult.Ok(Unit), r)
                assertArrayEquals(TimeAdjustmentIOFunctional.encode(hex(OceanusTimeSync.PAIRING_BLE_SETTINGS)!!, false, 0x1E).getOrThrow(), watch.frames[0x11])
                assertEquals(1, watch.writes)
            } else {
                assertTrue("$name $kind $r", r is DriverResult.Unsupported)
                assertEquals("$name $kind", 0, watch.writes)
                assertArrayEquals(OceanusTimeSync.PAIRING_BLE_SETTINGS, watch.frames[0x11])
            }
        }
        // The library's own driver: on a connection that is not the link the kind is unknown, so nothing is written.
        val watch = FakeConnection("CASIO OCW-S400", mutableMapOf(0x11 to OceanusTimeSync.PAIRING_BLE_SETTINGS.copyOf()))
        assertTrue(Drivers.bind(watch).set(Keys.TIME_ADJUSTMENT, false) is DriverResult.Unsupported)
        assertEquals(0, watch.writes)
    }

    @Test fun nothingElseIsReadOrWritten() = runTest {
        for (name in names) {
            val watch = NoLink(name)
            val bound = Drivers.bind(watch)
            for (k in listOf(Keys.ALARMS, Keys.HOME_TIME, Keys.worldCity(0), Keys.dstWatchState(0), Keys.TIME_FORMAT, Keys.LIGHT_DURATION, Keys.BUTTON_TONE,
                Keys.AUTO_LIGHT, Keys.POWER_SAVING, Keys.TIME_ADJUSTMENT_MINUTES, Keys.HOURLY_SIGNAL, Keys.REMINDERS, Keys.STEPS_TODAY)) {
                val r = bound.get(k)
                assertTrue("$name $k $r", r is DriverResult.Unsupported && !r.reason.contains("link engine"))
            }
            assertTrue(bound.set(Keys.ALARMS, listOf(AlarmSlot(7, 0, true))) is DriverResult.Unsupported)
            assertTrue(bound.set(Keys.NOTIFICATION, org.avmedia.gshockapi.AppNotification(org.avmedia.gshockapi.NotificationType.GENERIC, "20261201T080000", "App", "T", "X"))
                is DriverResult.Unsupported)
            for (r in listOf(bound.set(Keys.TIME, TimeSync("Europe/Brussels")), bound.get(Keys.BATTERY), bound.get(Keys.TEMPERATURE), bound.get(Keys.BUTTON))) {
                assertTrue("$name $r", r is DriverResult.Unsupported && r.reason.contains("link engine"))
            }
            assertEquals(0, watch.asked)
        }
    }

    @Test fun otherModelsKeepTheirDriver() {
        for (n in listOf("CASIO GMW-B5000", "CASIO GW-B5600")) assertEquals(n, "gmw", Drivers.driverFor(n)?.id)
        for (n in listOf("CASIO MTG-B1000", "CASIO MTG-B3000", "CASIO MTG-B3100")) assertEquals(n, "mtg", Drivers.driverFor(n)?.id)
        assertTrue(Drivers.driverFor("CASIO DW-H5600") is H5600Driver)
        assertEquals("gmw", Drivers.driverFor("CASIO GMW-BZ5000")?.id)
        assertTrue(Drivers.driverFor("CASIO GSR-H1000") is ProtocolDriver)
        // Other Oceanus names of the table are GENERIC models on StandardProtocol, not this file.
        for (n in listOf("CASIO OCW-S5000", "CASIO OCW-T200", "CASIO OCW-S400X")) assertFalse(n, Drivers.driverFor(n) is OcwDriver)
    }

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
