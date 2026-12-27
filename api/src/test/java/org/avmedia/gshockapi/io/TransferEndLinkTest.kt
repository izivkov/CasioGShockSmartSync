package org.avmedia.gshockapi.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Test

/** The end-of-transfer link shape: the default frame unchanged, the BLE limits, the fallback and its log line. */
class TransferEndLinkTest {
    private fun hex(b: ByteArray) = b.joinToString(" ") { "%02X".format(it) }

    @After fun back() {
        TransferEndLink.shape = { LinkIdleShape.DEFAULT }
    }

    @Test fun theDefaultIsTheFrameSentBefore() {
        assertEquals("04 01 30 01 40 01 04 00 DC 05", hex(LinkIdleShape.DEFAULT.frame()))
        assertEquals("380 to 400 ms, latency 4, timeout 15 s", LinkIdleShape.DEFAULT.text())
        assertNull(LinkIdleShape.DEFAULT.problem())
        val lines = mutableListOf<String>()
        assertEquals("04 01 30 01 40 01 04 00 DC 05", hex(TransferEndLink.frame("LifeLog transfer", lines::add)))
        assertEquals(listOf("Link: idle shape asked after the LifeLog transfer: 380 to 400 ms, latency 4, timeout 15 s (default)"), lines)
    }

    @Test fun msBecomeUnits() {
        val s = LinkIdleShape.ofMs(300.0, 300.0, 0, 15_000.0)
        assertEquals(LinkIdleShape(240, 240, 0, 1500), s)
        assertEquals("04 01 F0 00 F0 00 00 00 DC 05", hex(s.frame()))
        assertEquals("300 ms, latency 0, timeout 15 s", s.text())
        assertEquals("7.5 to 4000 ms, latency 0, timeout 32 s", LinkIdleShape(6, 3200, 0, 3200).text())
    }

    @Test fun theBleLimits() {
        assertNull(LinkIdleShape(6, 6, 0, 10).problem())
        assertNull(LinkIdleShape(3200, 3200, 0, 3200).problem())
        assertTrue(LinkIdleShape(5, 6, 0, 100).problem()!!.contains("interval"))
        assertTrue(LinkIdleShape(6, 3201, 0, 3200).problem()!!.contains("interval"))
        assertTrue(LinkIdleShape(300, 200, 0, 1500).problem()!!.contains("min interval over"))
        assertTrue(LinkIdleShape(240, 240, 500, 3200).problem()!!.contains("latency"))
        assertTrue(LinkIdleShape(240, 240, -1, 3200).problem()!!.contains("latency"))
        assertTrue(LinkIdleShape(6, 6, 0, 9).problem()!!.contains("timeout outside"))
        assertTrue(LinkIdleShape(6, 6, 0, 3201).problem()!!.contains("timeout outside"))
        // 400 ms with latency 4: (1 + 4) x 400 x 2 = 4 s; the timeout must be over it.
        assertTrue(LinkIdleShape(320, 320, 4, 400).problem()!!.contains("(1 + latency)"))
        assertNull(LinkIdleShape(320, 320, 4, 401).problem())
    }

    @Test fun aShapeOutsideTheLimitsFallsBackToTheDefaultAndSaysSo() {
        TransferEndLink.shape = { LinkIdleShape(320, 320, 4, 400) }
        val lines = mutableListOf<String>()
        assertEquals(LinkIdleShape.DEFAULT, TransferEndLink.resolve("workout transfer", lines::add))
        assertEquals(listOf("Link: idle shape asked after the workout transfer: 380 to 400 ms, latency 4, timeout 15 s " +
            "(default; 400 ms, latency 4, timeout 4 s refused: timeout not over (1 + latency) x max interval x 2)"), lines)
    }

    @Test fun aSetShapeIsAskedAndLogged() {
        TransferEndLink.shape = { LinkIdleShape.ofMs(280.0, 300.0, 0, 15_000.0) }
        val lines = mutableListOf<String>()
        assertEquals("04 01 E0 00 F0 00 00 00 DC 05", hex(TransferEndLink.frame("LifeLog transfer", lines::add)))
        assertEquals(listOf("Link: idle shape asked after the LifeLog transfer: 280 to 300 ms, latency 0, timeout 15 s (set)"), lines)
    }

    @Test fun aFailingSourceGivesTheDefault() {
        TransferEndLink.shape = { error("no settings") }
        assertEquals(LinkIdleShape.DEFAULT, TransferEndLink.resolve("LifeLog transfer", {}))
    }

    @Test fun setShapeIsNullAndSilentWithTheDefault() {
        TransferEndLink.shape = { LinkIdleShape.DEFAULT }
        val lines = mutableListOf<String>()
        assertNull(TransferEndLink.setShape("LifeLog read", lines::add))
        assertEquals(emptyList<String>(), lines)
    }

    @Test fun setShapeGivesTheSetShapeWithItsLine() {
        TransferEndLink.shape = { LinkIdleShape.ofMs(300.0, 300.0, 0, 15_000.0) }
        val lines = mutableListOf<String>()
        assertEquals("04 01 F0 00 F0 00 00 00 DC 05", hex(TransferEndLink.setShape("settings read", lines::add)!!.frame()))
        assertEquals(listOf("Link: idle shape asked after the settings read: 300 ms, latency 0, timeout 15 s (set)"), lines)
    }

    @Test fun setShapeRefusesAShapeOutsideTheLimits() {
        TransferEndLink.shape = { LinkIdleShape(320, 320, 4, 400) }
        val lines = mutableListOf<String>()
        assertNull(TransferEndLink.setShape("settings read", lines::add))
        assertEquals(1, lines.size)
        assertTrue(lines[0], lines[0].startsWith("Link: idle shape not asked after the settings read: "))
    }

    @Test fun frameTellsWhatWasAsked() {
        TransferEndLink.shape = { LinkIdleShape.ofMs(300.0, 300.0, 0, 15_000.0) }
        var heard: Pair<LinkIdleShape, String>? = null
        TransferEndLink.frame("workout transfer", {}) { shape, source -> heard = shape to source }
        assertEquals(LinkIdleShape.ofMs(300.0, 300.0, 0, 15_000.0) to "set", heard)
    }
}
