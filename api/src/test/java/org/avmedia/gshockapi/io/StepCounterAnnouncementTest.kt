package org.avmedia.gshockapi.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StepCounterAnnouncementTest {
    @Test
    fun readsTheAnnouncedActivityPayloadLength() {
        val response = byteArrayOf(0x00, 0x11, 0x90.toByte(), 0x01, 0x00)

        assertEquals(400, StepCounterIOFunctional.announcedActivityLength(response))
    }

    @Test
    fun ignoresOtherOrIncompleteResponses() {
        assertNull(StepCounterIOFunctional.announcedActivityLength(byteArrayOf(0x00, 0x11, 0x90.toByte())))
        assertNull(StepCounterIOFunctional.announcedActivityLength(byteArrayOf(0x00, 0x2E, 0x90.toByte(), 0x01, 0x00)))
    }
}
