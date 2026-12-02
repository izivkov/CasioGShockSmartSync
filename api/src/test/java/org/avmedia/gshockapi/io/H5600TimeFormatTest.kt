package org.avmedia.gshockapi.io

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.avmedia.gshockapi.link.FakeGatt
import org.avmedia.gshockapi.link.readyLink
import org.avmedia.gshockapi.link.testLinks
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class H5600TimeFormatTest {
    @Test
    fun settingsReadAndWriteTheTimeFormatWhilePreservingOtherFlags() = runBlocking {
        val links = testLinks()
        val link = readyLink(links, "time-format", FakeGatt())
        try {
            link.watchInfo.setNameAndModel("CASIO DW-H5600")
            var basicFrame = byteArrayOf(0x13, 0x04, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10)
            val writeSeen = CompletableDeferred<ByteArray>()
            val settingLink = FakeSettingLink()
            settingLink.onRequest = { request ->
                val frame = when (request[0].toInt() and 0xFF) {
                    0x13 -> basicFrame
                    0x42 -> byteArrayOf(0x42, 0, 0, 0, 0, 0)
                    0x51 -> byteArrayOf(0x51, 1, 2, 2, 2, 2)
                    0x50 -> byteArrayOf(0x50, 7, 30, 1, 15)
                    else -> error("Unexpected settings request: ${request[0].toInt() and 0xFF}")
                }
                assertTrue(link.rawSettings.offer(frame.toHex()))
            }
            settingLink.onChecked = {
                basicFrame = it.copyOf()
                writeSeen.complete(it.copyOf())
            }
            link.rawSettings.link = settingLink
            link.rawSettings.settleMs = 0

            assertEquals("12h", link.io.settings.request().timeFormat)

            link.io.settings.sendToWatchSet(JSONObject().put("timeFormat", "24h").toString())
            val writtenFrame = withTimeout(3_000) { writeSeen.await() }

            val expectedFrame = byteArrayOf(0x13, 0x05, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10)
            assertArrayEquals(expectedFrame, writtenFrame)
            link.io.h5600Settings.setTimeFormat("24h")
            assertEquals(1, settingLink.checked.size)
            assertEquals("24h", link.io.h5600Settings.getTimeFormat())
        } finally {
            links.close("time-format")
        }
    }

    private fun ByteArray.toHex(): String = joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
}
