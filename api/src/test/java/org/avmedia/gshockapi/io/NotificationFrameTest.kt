package org.avmedia.gshockapi.io

import java.time.LocalDateTime
import org.avmedia.gshockapi.AppNotification
import org.avmedia.gshockapi.NotificationIds
import org.avmedia.gshockapi.NotificationType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The notification frame the watch keeps in its list: every frame has its own non-zero id in bytes 0-3 (low byte first),
 * byte 4 = 0 (add, not delete), byte 5 = 1 (alert); the time is 15 zero-padded characters. Before, every frame had id 0
 * and the watch's list stayed empty.
 */
class NotificationFrameTest {
    private fun n(id: Int = 0) = AppNotification(NotificationType.MESSAGE, "20261123T183005", "Charge watch", "", "Battery 25%", id = id)

    @Test fun theIdIsInTheFirstFourBytesLowByteFirst() {
        val f = AppNotificationIO.encodeNotificationPacket(n(0x01020304))
        assertEquals(listOf(4, 3, 2, 1, 0, 1), f.take(6).map { it.toInt() and 0xFF })
        assertEquals(0x01020304, AppNotificationIO.decodeNotificationPacket(f).id)
    }

    @Test fun everySentNotificationGetsItsOwnNonZeroId() {
        val a = NotificationIds.assign(n())
        val b = NotificationIds.assign(n())
        assertNotEquals(0, a.id)
        assertNotEquals(0, b.id)
        assertNotEquals(a.id, b.id)
        val frame = AppNotificationIO.encodeNotificationPacket(a)
        assertTrue(frame.take(4).any { it.toInt() != 0 })
        assertEquals(42, NotificationIds.assign(n(42)).id)
    }

    @Test fun theFrameTimeIsZeroPadded() {
        val t = NotificationIds.timestamp(LocalDateTime.of(2026, 11, 3, 8, 4, 5))
        assertEquals("20261103T080405", t)
        assertEquals(15, t.length)
    }

    /** The watch gives its sizes in 0x3D 30 (40, 40, 40 and 250 bytes on the GBX-H5600): each field is cut to its size on whole characters. */
    @Test fun eachFieldIsCutToTheWatchSizeOnWholeCharacters() {
        assertEquals("abc", AppNotificationIOFunctional.cut("abc", 40))
        assertEquals("x".repeat(40), AppNotificationIOFunctional.cut("x".repeat(45), 40))
        // "één" is 5 bytes: 38 bytes hold 22 characters (37 bytes), not half an é.
        val cut = AppNotificationIOFunctional.cut("één".repeat(13), 38)
        assertEquals(37, cut.toByteArray(Charsets.UTF_8).size)
        assertEquals("één".repeat(13).take(22), cut)
        assertEquals("één".repeat(8), AppNotificationIOFunctional.cut("één".repeat(13), 40))
        // A character of four bytes (two chars in Kotlin) is kept whole or left out.
        assertEquals("a", AppNotificationIOFunctional.cut("a\uD83D\uDE00", 4))
        assertEquals("a\uD83D\uDE00", AppNotificationIOFunctional.cut("a\uD83D\uDE00", 5))
        val long = AppNotification(NotificationType.MESSAGE, "20261201T100500", "a".repeat(41), "t".repeat(60), "x".repeat(300), "s".repeat(50), id = 7)
        val back = AppNotificationIO.decodeNotificationPacket(AppNotificationIO.encodeNotificationPacket(long))
        assertEquals(listOf(40, 40, 40, 250), listOf(back.app.length, back.title.length, back.shortText.length, back.text.length))
        val d = AppNotificationIOFunctional.describe(AppNotificationIOFunctional.xorEncodeBuffer(AppNotificationIO.encodeNotificationPacket(long), 0xFF))
        assertTrue(d, !d.contains("over the watch's limit"))
    }

    /** One sent again after a new link goes back into the list without a pop-up: byte 5 is 0. */
    @Test fun aSilentFrameHasNoAlertBit() {
        val f = AppNotificationIO.encodeNotificationPacket(n(5).copy(alert = false))
        assertEquals(listOf(5, 0, 0, 0, 0, 0), f.take(6).map { it.toInt() and 0xFF })
        assertTrue(AppNotificationIOFunctional.describe(AppNotificationIOFunctional.xorEncodeBuffer(f, 0xFF)).contains("silent (0)"))
    }

    /** The delete frame: the id, event 2, 25 zero bytes (no alert, type 0, no time, four empty fields). */
    @Test fun theDeleteFrameIsTheIdEventTwoAndZeros() {
        val f = AppNotificationIOFunctional.encodeDeletePacket(0x01020304)
        assertEquals(30, f.size)
        assertEquals(listOf(4, 3, 2, 1, 2), f.take(5).map { it.toInt() and 0xFF })
        assertTrue(f.drop(5).all { it.toInt() == 0 })
        assertEquals("id 16909060, delete", AppNotificationIOFunctional.describe(AppNotificationIOFunctional.xorEncodeBuffer(f, 0xFF)))
    }

}
