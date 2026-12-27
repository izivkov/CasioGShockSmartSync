package org.avmedia.gshockapi.io

import org.avmedia.gshockapi.AppNotification
import org.avmedia.gshockapi.NotificationType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class NotificationDescribeTest {
    private fun frame(n: AppNotification) =
        AppNotificationIOFunctional.xorEncodeBuffer(AppNotificationIOFunctional.encodeNotificationPacket(n), 0xFF)

    @Test
    fun sizesAndNoWords() {
        val n = AppNotification(NotificationType.CALENDAR, "20261201T100500", "Calendar", "Standup", "10:15 · Microsoft Teams Meeting", id = 258)
        val d = AppNotificationIOFunctional.describe(frame(n))
        assertEquals("id 258, add, alert, CALENDAR, time 20261201T100500, app 8 B, title 7 B, short 0 B, text 32 B", d)
        assertFalse(d.contains("Standup"))
    }

    @Test
    fun saysWhatIsOverTheWatchLimit() {
        // The encoder cuts each field, so a frame over the limit is built by hand here: a title of 45 bytes.
        val n = AppNotification(NotificationType.MESSAGE, "20261201T100500", "A", "x".repeat(40), "y", id = 1)
        val plain = AppNotificationIOFunctional.encodeNotificationPacket(n)
        val at = 22 + 2 + 1
        val long = plain.copyOfRange(0, at) + byteArrayOf(45, 0) + ByteArray(45) { 'x'.code.toByte() } + plain.copyOfRange(at + 2 + 40, plain.size)
        assertEquals(true, AppNotificationIOFunctional.describe(AppNotificationIOFunctional.xorEncodeBuffer(long, 0xFF)).endsWith("; over the watch's limit: title"))
    }
}
