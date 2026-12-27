package org.avmedia.gshockapi.link

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.avmedia.gshockapi.casio.CasioConstants
import org.avmedia.gshockapi.casio.WatchLink as SingleWatchLink
import org.avmedia.gshockapi.log.TestLog
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * An alarm read keeps the `15` frame (alarm 1) and the `16` frame (the others) each in its own place: a second `15`
 * (a late answer of an earlier read, or one the watch sent by itself) no longer adds a doubled alarm 1 that shifts the
 * list the hourly alarm check compares.
 */
class AlarmFramesTest {
    init { TestLog.install() }

    @get:Rule val timeout: Timeout = Timeout.seconds(15)

    private val links = testLinks()

    private fun answer(link: WatchLink, hex: String) {
        link.onNotification(CasioConstants.CASIO_ALL_FEATURES_CHARACTERISTIC_UUID, SingleWatchLink.parseHex(hex))
        link.dispatcher.onReceived(hex)
    }

    @Test fun aSecond15ReplacesAlarmOneInsteadOfDoublingIt(): Unit = runBlocking {
        val gatt = FakeGatt()
        val a = readyLink(links, "AL", gatt)
        val alarms = async { a.io.alarms.request() }
        waitUntil("15 asked") { gatt.writes() == listOf("w 15") }
        // A stray 15 first (an older value), then the answer.
        a.dispatcher.onReceived("15 40 40 06 00")
        answer(a, "15 40 40 07 1E")
        waitUntil("16 asked") { gatt.writes() == listOf("w 15", "w 16") }
        answer(a, "16 00 40 08 00 00 40 09 00 00 40 0A 00 00 40 0B 00")
        val got = withTimeout(3_000) { alarms.await() }
        assertEquals(listOf(7, 8, 9, 10, 11), got.map { it.hour })
    }

    @Test fun theH5600LayoutOfOnePlusThreeAlarmsKeepsItsOrder(): Unit = runBlocking {
        val gatt = FakeGatt()
        val a = readyLink(links, "AL2", gatt)
        a.watchInfo.setNameAndModel("CASIO DW-H5600")
        assertEquals(4, a.watchInfo.info.alarmCount)
        val alarms = async { a.io.alarms.request() }
        waitUntil("15 asked") { gatt.writes() == listOf("w 15") }
        a.dispatcher.onReceived("15 40 40 05 00")
        answer(a, "15 40 40 06 0F")
        waitUntil("16 asked") { gatt.writes() == listOf("w 15", "w 16") }
        // A second 15 between them (sent by the watch itself) takes alarm 1's place again.
        a.dispatcher.onReceived("15 40 40 06 0F")
        answer(a, "16 00 40 0C 00 00 40 12 1E 00 40 16 2D")
        val got = withTimeout(3_000) { alarms.await() }
        assertEquals(listOf(6, 12, 18, 22), got.map { it.hour })
    }
}
