package org.avmedia.gshockapi.link

import kotlinx.coroutines.runBlocking
import org.avmedia.gshockapi.casio.CasioConstants
import org.avmedia.gshockapi.casio.WatchLink as SingleWatchLink
import org.avmedia.gshockapi.log.TestLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * The end of a link's setup as the app sees it ([org.avmedia.gshockapi.WatchApi.connectionSetup] `ended`): the app's
 * page reads wait for it (emu476b). "Not running" is no end: before the kind, deferred by a transfer or held for a busy
 * watch the setup does not run either.
 */
class SetupEndedTest {
    init { TestLog.install() }

    @get:Rule val timeout: Timeout = Timeout.seconds(20)

    private val links = testLinks()

    private val kind1 = "0x10 17 62 07 38 85 CD 7F 01 03 0F FF FF FF FF 24 00 00 00"
    private val clear28 = "0x28 05 20 00 00 FA 00 00 00 00"

    private fun watchSends(link: WatchLink, hex: String) =
        link.onNotification(CasioConstants.CASIO_ALL_FEATURES_CHARACTERISTIC_UUID, SingleWatchLink.parseHex(hex))

    @Test fun aDeferredSetupIsNotEndedUntilItIsDone(): Unit = runBlocking {
        var transfer = true
        val gatt = FakeGatt()
        val link = readyLink(links, "E1", gatt)
        val setup = link.connection.setup
        setup.busy = { transfer }
        setup.reset()
        assertFalse("no kind yet", link.api.connectionSetup.ended)
        setup.onKind(kind1)
        val deferred = link.api.connectionSetup
        assertEquals("the kind is known", 1, deferred.kind)
        assertFalse("deferred: not running", deferred.running)
        assertFalse("deferred: not ended either", deferred.ended)

        transfer = false
        setup.onTransferEnded()
        waitUntil("0x28 asked") { "w 28" in gatt.writes() }
        assertFalse(link.api.connectionSetup.ended)
        watchSends(link, clear28)
        setup.on28(clear28)
        waitUntil("0x11 asked") { "w 11" in gatt.writes() }
        assertFalse("its steps run", link.api.connectionSetup.ended)
        watchSends(link, "0x11 00 00 00 00 04 00")
        setup.onBle("0x11 00 00 00 00 04 00")
        waitUntil("0x23 asked") { "w 23" in gatt.writes() }
        watchSends(link, "0x23 43 41 53 49 4F")
        setup.on23("0x23 43 41 53 49 4F")
        assertTrue("done", link.api.connectionSetup.ended)

        setup.reset()
        assertFalse("a new link starts over", link.api.connectionSetup.ended)
    }

    @Test fun aSetupEndedByItsWatchdogIsEnded(): Unit = runBlocking {
        val gatt = FakeGatt()
        val link = readyLink(links, "E2", gatt)
        val setup = link.connection.setup
        setup.stepTimeoutMs = 200
        setup.reset()
        setup.onKind(kind1)
        waitUntil("0x28 asked") { "w 28" in gatt.writes() }
        watchSends(link, clear28)
        setup.on28(clear28)
        waitUntil("0x11 asked") { "w 11" in gatt.writes() }
        assertFalse(link.api.connectionSetup.ended)
        waitUntil("ended by the watchdog", 3_000) { link.api.connectionSetup.ended }
        assertFalse(link.api.connectionSetup.running)
    }
}
