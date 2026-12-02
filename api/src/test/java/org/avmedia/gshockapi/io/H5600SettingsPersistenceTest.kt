package org.avmedia.gshockapi.io

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.avmedia.gshockapi.link.FakeGatt
import org.avmedia.gshockapi.link.WatchLink
import org.avmedia.gshockapi.link.readyLink
import org.avmedia.gshockapi.link.testLinks
import org.avmedia.gshockapi.model.Settings
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class H5600SettingsPersistenceTest {
    @Test
    fun settingsReadBackWaitsForWritesAndRawWritesInvalidateTheSettingsCache() = runBlocking {
        val links = testLinks()
        val link = readyLink(links, "settings-persistence", FakeGatt())
        try {
            link.watchInfo.setNameAndModel("CASIO DW-H5600")
            val settingLink = BlockingSettingLink(link)
            link.rawSettings.link = settingLink
            link.rawSettings.settleMs = 0

            val original = link.io.settings.request()
            assertEquals("12h", original.timeFormat)
            assertFalse(original.autoLight)
            assertEquals("2s", original.lightDuration)
            assertFalse(original.powerSavingMode)
            assertTrue(original.buttonTone)
            assertFalse(original.keyVibration)

            val expected = settingLink.basicFrame.copyOf().also {
                it[1] = 0x81.toByte()
                it[2] = 0xA1.toByte()
                it[12] = 0xA8.toByte()
            }
            link.io.settings.set(
                Settings(
                    timeFormat = "24h",
                    buttonTone = false,
                    keyVibration = true,
                    autoLight = true,
                    lightDuration = "4s",
                    powerSavingMode = true,
                ),
            )
            assertArrayEquals(expected, withTimeout(3_000) { settingLink.writeStarted.await() })

            val immediateRead = async { link.io.settings.request() }
            delay(30)
            assertFalse("a read must wait for the pending settings write", immediateRead.isCompleted)
            settingLink.allowWrite.complete(Unit)

            val updated = withTimeout(3_000) { immediateRead.await() }
            assertEquals("24h", updated.timeFormat)
            assertTrue(updated.autoLight)
            assertEquals("4s", updated.lightDuration)
            assertTrue(updated.powerSavingMode)
            assertFalse(updated.buttonTone)
            assertTrue(updated.keyVibration)
            assertArrayEquals(expected, settingLink.basicFrame)

            link.io.h5600Settings.setBasicSettings(H5600BasicSettingsCodec.Change(autoLight = false))
            assertFalse(link.io.settings.request().autoLight)
        } finally {
            links.close("settings-persistence")
        }
    }

    private class BlockingSettingLink(private val link: WatchLink) : SettingLink {
        var basicFrame = ByteArray(18).also {
            it[0] = 0x13
            it[1] = 0x94.toByte()
            it[2] = 0xA0.toByte()
            it[12] = 0xA4.toByte()
        }
        val writeStarted = CompletableDeferred<ByteArray>()
        val allowWrite = CompletableDeferred<Unit>()

        override fun sendRequest(bytes: ByteArray) {
            val response = when (bytes[0].toInt() and 0xFF) {
                0x13 -> basicFrame
                0x42 -> byteArrayOf(0x42, 0x05, 0x3D, 0x11, 0x22, 0x33)
                0x51 -> byteArrayOf(0x51, 0x01, 0x02, 0x02, 0x02, 0x02)
                0x50 -> byteArrayOf(0x50, 0x07, 0x1E, 0x01, 0x0F)
                else -> error("Unexpected settings request: ${bytes[0].toInt() and 0xFF}")
            }
            check(link.rawSettings.offer(response.toHex()))
        }

        override fun sendPacket(packet: IntArray) {
            error("Unexpected unchecked settings write: ${packet.firstOrNull()}")
        }

        override suspend fun sendChecked(bytes: ByteArray): Boolean {
            val frame = bytes.copyOf()
            writeStarted.complete(frame)
            allowWrite.await()
            basicFrame = frame
            return true
        }

        private fun ByteArray.toHex(): String = joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
    }
}
