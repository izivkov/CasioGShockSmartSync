package org.avmedia.gshockapi.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchConditionTest {
    private fun frame(b7: Int, b8: Int, b9: Int) = byteArrayOf(0x28, 5, 0x20, 0, 0, 0xFA.toByte(), 0, b7.toByte(), b8.toByte(), b9.toByte())

    @Test fun eachFlagIsItsOwnByteAndBit() {
        val f = frame(2, 0x07, 0x01)
        assertEquals(true, WatchCondition.activityWaiting(f))
        assertEquals(true, WatchCondition.lifeLogWaiting(f))
        assertEquals(true, WatchCondition.noChange(f))
        assertEquals(true, WatchCondition.timeChanged(f))
        assertEquals(true, WatchCondition.homeChanged(f))
        val none = frame(3, 0x00, 0xFE)
        assertEquals(false, WatchCondition.activityWaiting(none))
        assertEquals(false, WatchCondition.lifeLogWaiting(none))
        assertEquals(false, WatchCondition.noChange(none))
        assertEquals(false, WatchCondition.noChange(frame(0, 0x03, 0)))
    }

    @Test fun anotherCodeOrAShortFrameIsUnknown() {
        assertNull(WatchCondition.lifeLogWaiting(byteArrayOf(0x10, 0, 0, 0, 0, 0, 0, 0, 0, 1)))
        assertNull(WatchCondition.noChange(byteArrayOf(0x28, 1)))
        assertNull(WatchCondition.activityWaiting(null))
        assertEquals("b7=01 b8=04 b9=--", WatchCondition.bytesLine(byteArrayOf(0x28, 0, 0, 0, 0, 0, 0, 1, 4)))
    }

    @Test fun aConditionWhileAReadWaitsIsItsAnswerElseANotice() {
        var now = 0L
        val n = ConditionNotices({ now })
        assertTrue(n.unasked())
        n.asked()
        now = 1_000
        assertFalse(n.unasked())
        assertTrue(n.unasked())
        n.asked(); n.asked()
        assertFalse(n.unasked())
        now = 1_000 + ConditionNotices.ANSWER_WINDOW_MS + 1
        // The second read got no answer in time: what comes now came unasked.
        assertTrue(n.unasked())
        n.asked(); n.reset()
        assertTrue(n.unasked())
    }
}
