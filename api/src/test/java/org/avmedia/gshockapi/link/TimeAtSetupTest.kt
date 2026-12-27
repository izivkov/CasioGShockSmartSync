package org.avmedia.gshockapi.link

import kotlinx.coroutines.runBlocking
import org.avmedia.gshockapi.casio.CasioConstants
import org.avmedia.gshockapi.casio.ConnectionSetup
import org.avmedia.gshockapi.casio.WatchLink as SingleWatchLink
import org.avmedia.gshockapi.log.TestLog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** The end of a setup without the `0x39` exchange writes the time only when the app says so, for its watch and kind. */
class TimeAtSetupTest {
    init { TestLog.install() }

    @get:Rule val timeout: Timeout = Timeout.seconds(30)

    private val links = testLinks()

    @After fun tearDown() { org.avmedia.gshockapi.casio.TimeAtSetup.decide = { _, _ -> true } }

    private fun answer(link: WatchLink, hex: String) =
        link.onNotification(CasioConstants.CASIO_ALL_FEATURES_CHARACTERISTIC_UUID, SingleWatchLink.parseHex(hex))

    private val CLEAR_28 = "0x28 05 20 00 00 FA 00 00 00 00"

    private fun kind(k: Int) = "0x10 17 62 07 38 85 CD 7F %02X 03 0F FF FF FF FF 24 00 00 00".format(k)

    private suspend fun setupEnd(key: String, k: Int) {
        val gatt = FakeGatt()
        val link = readyLink(links, key, gatt)
        val setup = link.connection.setup
        setup.reset()
        setup.onKind(kind(k))
        // The setup reads 0x28 first; a clear answer starts it.
        waitUntil("0x28 asked") { "w 28" in gatt.writes() }
        answer(link, CLEAR_28)
        setup.on28(CLEAR_28)
        waitUntil("0x11 asked") { "w 11" in gatt.writes() }
        // The setup's reads are exchanges: each is answered before the next goes out.
        answer(link, "0x11 00 00 00 00 00 00")
        setup.onBle("0x11 00 00 00 00 00 00")
        waitUntil("0x23 asked") { "w 23" in gatt.writes() }
        answer(link, "0x23 41 42")
        setup.on23("0x23 41 42")
    }

    @Test fun theAppDecidesPerWatchAndKind(): Unit = runBlocking {
        val asked = ArrayList<Pair<String, Int?>>()
        org.avmedia.gshockapi.casio.TimeAtSetup.decide = { w, k -> asked += w to k; k == 3 }
        setupEnd("T1", 4)
        assertTrue(TestLog.recentEvents().any { it.endsWith("time not written at the setup (kind 4)") })
        setupEnd("T2", 3)
        assertTrue(TestLog.recentEvents().any { it.endsWith("time and DST write started") })
        assertEquals(listOf("T1" to 4, "T2" to 3), asked)
    }
}
