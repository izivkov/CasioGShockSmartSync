package org.avmedia.gshockapi.link

import java.util.concurrent.CopyOnWriteArrayList
import org.avmedia.gshockapi.casio.WatchChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The link at the points of a transfer: the high priority asked (never the power-saving one), and logged. */
class TransferLinkSpeedTest {
    private class Radio(val interval: Double?, val latency: Int?, val canAsk: Boolean = true) : LinkGatt {
        val asked = CopyOnWriteArrayList<Boolean>()

        override suspend fun write(channel: WatchChannel, frame: ByteArray): Boolean = true

        override fun requestConnectionSpeed(fast: Boolean): Boolean {
            asked += fast
            return canAsk
        }

        override fun connectionIntervalMs(): Double? = interval

        override fun connectionLatency(): Int? = latency
    }

    private val lines = CopyOnWriteArrayList<String>()

    @Test fun theLinkIsLoggedWithItsLatency() {
        TransferLinkSpeed({ Radio(390.0, 4) }, log = { lines += it }).note("LifeLog transfer")
        assertEquals(listOf("Link at the LifeLog transfer: 390 ms, latency 4"), lines.toList())
    }

    @Test fun aLinkWithoutAReportSaysSo() {
        TransferLinkSpeed({ Radio(null, null) }, log = { lines += it }).note("LifeLog transfer")
        assertEquals(listOf("Link at the LifeLog transfer: interval unknown"), lines.toList())
    }

    @Test fun askRequestsTheHighPriorityOnly() {
        val radio = Radio(390.0, 4)
        val speed = TransferLinkSpeed({ radio }, log = { lines += it })
        assertTrue(speed.ask("LifeLog read"))
        assertTrue(speed.ask("LifeLog transfer"))
        assertEquals(listOf(true, true), radio.asked.toList())
        assertEquals("Link: short interval asked for the LifeLog read (now 390 ms, latency 4)", lines.first())
    }

    @Test fun aRefusedAskIsLogged() {
        val radio = Radio(null, null, canAsk = false)
        assertFalse(TransferLinkSpeed({ radio }, log = { lines += it }).ask("LifeLog read"))
        assertEquals(listOf("Link: the short interval could not be asked for the LifeLog read (now interval unknown)"), lines.toList())
    }
}
