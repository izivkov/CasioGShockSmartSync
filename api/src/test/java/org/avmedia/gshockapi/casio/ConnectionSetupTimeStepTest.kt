package org.avmedia.gshockapi.casio

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** The time step at the end of the setup and on `39 02`: leap seconds, the time, then `0x28` once the time write ended. */
class ConnectionSetupTimeStepTest {
    private val sent = mutableListOf<String>()
    private var then: (() -> Unit)? = null
    private val savedWriter = ConnectionKeepAlive.writer
    private val savedTime = ConnectionSetup.timeWriter
    private val savedBusy = ConnectionSetup.busy
    private val savedAfter = ConnectionSetup.afterSetup

    private fun hex(b: ByteArray) = b.joinToString(" ") { "%02X".format(it) }

    @Before fun install() {
        ConnectionKeepAlive.writer =
            object : WatchWriter {
                override fun writeAllFeatures(bytes: ByteArray) {
                    sent += "write " + hex(bytes)
                }

                override fun request(code: Int) {
                    sent += "read %02X".format(code)
                }

                override fun writeLinkLoss(level: Int) {
                    sent += "link loss $level"
                }
            }
        ConnectionSetup.timeWriter = { done ->
            sent += "time"
            then = done
        }
        ConnectionSetup.busy = { false }
        ConnectionSetup.afterSetup = {}
        ConnectionSetup.reset()
    }

    @After fun restore() {
        ConnectionKeepAlive.writer = savedWriter
        ConnectionSetup.timeWriter = savedTime
        ConnectionSetup.busy = savedBusy
        ConnectionSetup.afterSetup = savedAfter
        ConnectionSetup.reset()
    }

    /** A `0x10` answer of [kind]: the kind is value byte 8. */
    private fun kind(kind: Int) = (listOf(0x10) + List(7) { 0 } + listOf(kind) + List(3) { 0 }).joinToString(" ") { "%02X".format(it) }

    private val name = "23 41 42 43 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00"

    @Test fun kindOneEndsWithTheLeapSecondsTheTimeAndAnother28() {
        ConnectionSetup.onKind(kind(1))
        ConnectionSetup.onBle("11 00 00 00 04 04 00")
        ConnectionSetup.on23(name)
        assertEquals(
            listOf("read 11", "write 11 00 00 00 04 00 00", "read 23", "write $name", "read 28", "write 25 18 18 17 20 01 01", "time"),
            sent,
        )
        sent.clear()
        then!!()
        assertEquals("0x28 is read again once the time write ended", listOf("read 28"), sent)
    }

    @Test fun kindTenReads26BeforeTheFirst28() {
        ConnectionSetup.onKind(kind(10))
        ConnectionSetup.onBle("11 00 00 00 04 04 00")
        ConnectionSetup.on3b("3B 01 02")
        ConnectionSetup.on3a("3A 00 00 00 00 00 00 00 00 00")
        sent.clear()
        ConnectionSetup.on23(name)
        assertEquals(listOf("write $name", "read 26", "read 28", "write 25 18 18 17 20 01 01", "time"), sent)
    }

    @Test fun thirtyNineTwoWritesTheLeapSecondsBeforeTheTimeAndReads28After() {
        ConnectionSetup.onKind(kind(14))
        ConnectionSetup.on23(name)
        sent.clear()
        ConnectionSetup.on39("39 02")
        assertEquals(listOf("write 25 18 18 17 20 01 01", "time"), sent)
        sent.clear()
        then!!()
        assertEquals(listOf("read 28"), sent)
    }
}
