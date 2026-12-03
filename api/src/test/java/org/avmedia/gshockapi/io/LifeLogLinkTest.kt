package org.avmedia.gshockapi.io

import org.avmedia.gshockapi.casio.singleSetup
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.avmedia.gshockapi.log.TestLog
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Every background and Health screen read is a peek read and ends like every other read. A read that was
 * still running when the link dropped ran its setup on the next link and took the init's 0x10 answer
 * (b, 15:42:33 to 15:42:35: "Timed out waiting for button info").
 */
class LifeLogLinkTest {
    init { TestLog.install() }

    private val end = byteArrayOf(0x04, 0x2E, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())

    private fun endWrites(sync: H5600LifeLogSync): List<H5600Write> {
        sync.start()
        sync.onMessage(H5600Channel.CONVOY, byteArrayOf(0, 0, 0))
        sync.onMessage(H5600Channel.CONVOY, byteArrayOf(4, 0))
        sync.onMessage(H5600Channel.CONVOY, byteArrayOf(4, 0))
        sync.onMessage(H5600Channel.CONVOY, ByteArray(9) { 0x06.toByte() })
        sync.onMessage(H5600Channel.CONVOY, ByteArray(9) { 0x06.toByte() })
        return sync.onMessage(H5600Channel.DRSP, end)
    }

    @Before fun install() {
        H5600HealthIO.stepCounterSupported = { true }
        singleSetup.reset()
        singleSetup.onWatchSetupDone()
    }

    @After fun restore() {
        H5600HealthIO.stepCounterSupported = { org.avmedia.gshockapi.WatchInfo.hasStepCounter }
    }

    /** Every read ends the same way, peek or not: from 0.1.213 with the END echo again (0.1.210 to 0.1.212: the close sequence). */
    @Test fun aPeekReadEndsLikeEveryRead() {
        for (peek in listOf(true, false)) {
            val sync = H5600HealthIO.syncFor(peek)
            val writes = endWrites(sync)
            assertTrue("peek=$peek: $writes", writes.any { it.data.contentEquals(end) })
            assertTrue("peek=$peek", sync.isFinished)
        }
    }

    @Test fun aReadEndsWhenTheLinkDropsAndTriesNoMore() = runBlocking {
        val read = async { H5600HealthIO.request(peek = true) }
        while (!H5600HealthIO.isActive) delay(10)
        H5600HealthIO.onLinkLost()
        val data = withTimeout(3_000) { read.await() }
        assertNull(data.h5600)
        assertFalse(H5600HealthIO.isActive)
        val lines = TestLog.recentEvents()
        assertTrue(lines.toString(), lines.none { it.contains("LifeLog attempt 1 of") })
        assertTrue(lines.toString(), lines.any { it.contains("LifeLog read stopped: the link dropped") })
    }
}
