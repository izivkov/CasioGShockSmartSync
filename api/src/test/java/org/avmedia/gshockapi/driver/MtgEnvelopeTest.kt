package org.avmedia.gshockapi.driver

import com.google.gson.Gson
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.avmedia.gshockapi.WatchInfo
import org.avmedia.gshockapi.io.AlarmsIO
import org.avmedia.gshockapi.io.FakeSettingLink
import org.avmedia.gshockapi.io.LinkRawSettings
import org.avmedia.gshockapi.io.RawSettingIO
import org.avmedia.gshockapi.io.SafeSettingWrite
import org.avmedia.gshockapi.io.SettingWriteResult
import org.avmedia.gshockapi.io.SettingsIOFunctional
import org.avmedia.gshockapi.link.LinkState
import org.avmedia.gshockapi.model.Alarm
import org.avmedia.gshockapi.model.Settings
import org.avmedia.gshockapi.protocols.AnalogueProtocol
import org.avmedia.gshockapi.protocols.OceanusProtocol
import org.avmedia.gshockapi.protocols.StandardProtocol
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * An MTG may wrap its answers in a 0x28 envelope, which today's dispatcher takes out by AnalogueProtocol's rule
 * (`28 00 x code ...` skips 3 bytes, `28 01 x y code ...` skips 4). The raw reader the driver uses applies the same rule to
 * 0x13, 0x11 and 0x15; and a read that still gets no answer goes to today's code path instead of failing.
 */
class MtgEnvelopeTest {
    private val file = DataFile.load(File("src/main/resources/" + Drivers.MTG_FILE).readText()).getOrThrow()

    private fun hex(b: ByteArray) = b.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
    private fun ints(b: ByteArray) = b.map { it.toInt() and 0xFF }.toIntArray()

    private val settings13 = SettingsIOFunctional.encode(
        JSONObject(Gson().toJson(Settings(timeFormat = "24h", autoLight = true, buttonTone = false, lightDuration = "4s", dateFormat = "DD:MM", language = "French"))),
        WatchInfo.infoFor("CASIO MTG-B1000"),
    )
    private val frame11 = byteArrayOf(0x11, 0x0F, 0x0F, 0x0F, 0x06, 0x00, 0x50, 0x00, 0x04, 0x00, 0x01, 0x00, 0x80.toByte(), 0x37, 0xD2.toByte())
    private val frame15 = AlarmsIO.fromJsonAlarmFirstAlarm(JSONObject(Gson().toJson(Alarm(6, 45, true, hasHourlyChime = true))))
    private val frames = listOf(settings13, frame11, frame15)

    /** The two envelopes of today's AnalogueProtocol rule around [frame]. */
    private fun wrapped(frame: ByteArray): List<String> =
        listOf("28 00 01 " + hex(frame), "28 01 02 03 " + hex(frame), "0x28 00 01 " + hex(frame))

    @After fun reset() {
        RawSettingIO.link = RawSettingIO.linkWire
        RawSettingIO.settleMs = 1_000L
        WatchInfo.reset()
    }

    @Test fun theOldRuleUnwrapsTheThreeCodes() {
        for (f in frames) {
            val code = f[0].toInt()
            for (w in wrapped(f)) {
                // The dispatcher's own rule, as today's code applies it.
                assertEquals(w, code, AnalogueProtocol.extractKey(w))
                assertArrayEquals(w, ints(f), LinkRawSettings.unwrapEnvelope(AnalogueProtocol, w, code))
            }
            // An unwrapped answer, another protocol, or another code: untouched.
            assertNull(LinkRawSettings.unwrapEnvelope(AnalogueProtocol, hex(f), code))
            for (p in listOf(StandardProtocol, OceanusProtocol)) assertNull(LinkRawSettings.unwrapEnvelope(p, wrapped(f)[0], code))
        }
        assertNull(LinkRawSettings.unwrapEnvelope(AnalogueProtocol, "28 00 01 1D 00 01", 0x1D))
        // A real condition answer is no envelope.
        assertNull(LinkRawSettings.unwrapEnvelope(AnalogueProtocol, "28 13 1B 00 00 00", 0x13))
    }

    @Test fun aWrappedAnswerDecodesAsTheUnwrappedOne() {
        val driver = MtgDriver(file)
        for (f in frames) {
            val code = f[0].toInt()
            for (w in wrapped(f)) {
                val got = LinkRawSettings.unwrapEnvelope(AnalogueProtocol, w, code)!!.map { it.toByte() }.toByteArray()
                if (code == 0x15) {
                    val spec = file.settings.getValue("alarms")
                    assertEquals(w, DataSettingCodec.decodeRecords(spec, f), DataSettingCodec.decodeRecords(spec, got))
                } else {
                    for (k in file.settings.keys.filter { file.settings.getValue(it).code == code } + listOf(Keys.BUTTON_TONE.id).filter { code == 0x13 }) {
                        val s = driver.frameSetting(k)!!
                        assertEquals("$w $k", s.decode(f), s.decode(got))
                        assertTrue("$w $k", s.decode(f) != null)
                    }
                }
            }
        }
    }

    /** Through the link's real raw reader, as an MTG-B1000 connection: the wrapped answer is the read's frame. */
    @Test fun theRawReaderTakesTheWrappedAnswerOfAnMtg() = runBlocking {
        WatchInfo.setModelForTest("CASIO MTG-B1000")
        RawSettingIO.settleMs = 0
        for (f in frames) for (w in wrapped(f)) {
            val link = FakeSettingLink().also { it.onRequest = { _ -> RawSettingIO.offer(w) } }
            RawSettingIO.link = link
            assertArrayEquals(w, f, RawSettingIO.readFrame(f[0].toInt(), fresh = true))
        }
        // Another model's reader takes no envelope (its answer would be a 0x28 frame of its own).
        WatchInfo.setModelForTest("CASIO GMW-B5000")
        RawSettingIO.link = FakeSettingLink().also { it.onRequest = { _ -> RawSettingIO.offer(wrapped(settings13)[0]) } }
        assertNull(RawSettingIO.read(byteArrayOf(0x13), 300).frame)
    }

    // ---- The fallback: no answer to the driver's read, today's code path instead ----

    private class Legacy(private var held: Settings, private var heldAlarms: List<Alarm>) : MtgDriver.Legacy {
        val calls = ArrayList<String>()
        val settings get() = held
        val alarms get() = heldAlarms
        override suspend fun getSettings(): Settings = held.copy().also { calls += "getSettings" }
        override fun setSettings(settings: Settings) { calls += "setSettings"; held = settings }
        override suspend fun getAlarms(): List<Alarm> = heldAlarms.also { calls += "getAlarms" }
        override fun setAlarms(alarms: List<Alarm>) { calls += "setAlarms"; heldAlarms = alarms }
    }

    /** A watch whose frames never come back to the raw reader. */
    private class Silent(override val name: String) : WatchConnection {
        override val state: StateFlow<LinkState> = MutableStateFlow(LinkState.READY)
        var writes = 0
        override suspend fun readFrame(code: Int): ByteArray? = null
        override suspend fun modify(
            code: Int, touched: Set<Int>, expectedBack: (ByteArray, ByteArray) -> ByteArray, matches: (ByteArray, ByteArray) -> Boolean, change: (ByteArray) -> ByteArray?,
        ): SettingWriteResult = SafeSettingWrite(::readFrame, { writes++ }).update(code, touched, expectedBack, matches, change)
    }

    @Test fun aReadWithoutAnswerGoesToTodaysCodePath() = runTest {
        val s = Settings(timeFormat = "12h", autoLight = false, buttonTone = true, lightDuration = "2s", dateFormat = "MM:DD", language = "German",
            powerSavingMode = true, timeAdjustment = true, adjustmentTimeMinutes = 15)
        val legacy = Legacy(s, listOf(Alarm(7, 30, true)))
        val watch = Silent("CASIO MTG-B1000")
        val bound = BoundWatch(watch, MtgDriver(file) { legacy })
        assertEquals(DriverResult.Ok("12h"), bound.get(Keys.TIME_FORMAT))
        assertEquals(DriverResult.Ok("german"), bound.get(Keys.WEEKDAY_LANGUAGE))
        assertEquals(DriverResult.Ok("short"), bound.get(Keys.LIGHT_DURATION))
        assertEquals(DriverResult.Ok(true), bound.get(Keys.BUTTON_TONE))
        assertEquals(DriverResult.Ok(15), bound.get(Keys.TIME_ADJUSTMENT_MINUTES))
        assertEquals(DriverResult.Ok(listOf(AlarmSlot(7, 30, true))), bound.get(Keys.ALARMS))

        assertEquals(DriverResult.Ok(Unit), bound.set(Keys.BUTTON_TONE, false))
        assertEquals(s.copy(buttonTone = false), legacy.settings)
        assertEquals(DriverResult.Ok(Unit), bound.set(Keys.LIGHT_DURATION, "long"))
        assertEquals(DriverResult.Ok(Unit), bound.set(Keys.TIME_ADJUSTMENT, false))
        assertEquals(s.copy(buttonTone = false, lightDuration = "4s", timeAdjustment = false), legacy.settings)
        assertEquals(DriverResult.Ok(Unit), bound.set(Keys.ALARMS, listOf(AlarmSlot(6, 0, true, oneTime = true, hourlyChime = true))))
        assertEquals(listOf(Alarm(6, 0, true, hasHourlyChime = true, oneTime = false)), legacy.alarms)
        // Nothing went out on the driver's own path; values the old code does not have are still refused.
        assertEquals(0, watch.writes)
        assertTrue(bound.set(Keys.WEEKDAY_LANGUAGE, "dutch") is DriverResult.Failed)
        assertTrue(legacy.calls.contains("setSettings") && legacy.calls.contains("setAlarms"))
    }

    @Test fun anAnsweredReadNeverFallsBack() = runTest {
        val legacy = Legacy(Settings(), emptyList())
        // The watch answers with a value the file does not know (weekday language 9): Failed, not today's code.
        val f = settings13.copyOf().also { it[5] = 9 }
        val watch = object : WatchConnection {
            override val name = "CASIO MTG-B1000"
            override val state: StateFlow<LinkState> = MutableStateFlow(LinkState.READY)
            override suspend fun readFrame(code: Int): ByteArray? = f.copyOf()
            override suspend fun modify(
                code: Int, touched: Set<Int>, expectedBack: (ByteArray, ByteArray) -> ByteArray, matches: (ByteArray, ByteArray) -> Boolean, change: (ByteArray) -> ByteArray?,
            ): SettingWriteResult = SettingWriteResult.Failed("no")
        }
        val bound = BoundWatch(watch, MtgDriver(file) { legacy })
        assertTrue(bound.get(Keys.WEEKDAY_LANGUAGE) is DriverResult.Failed)
        assertEquals(DriverResult.Ok(false), bound.get(Keys.BUTTON_TONE))
        assertTrue(legacy.calls.isEmpty())
        // Off the link (no today's code to hand over to), a read without answer fails as before.
        assertTrue(BoundWatch(Silent("CASIO MTG-B1000"), MtgDriver(file)).get(Keys.TIME_FORMAT) is DriverResult.Failed)
    }
}
