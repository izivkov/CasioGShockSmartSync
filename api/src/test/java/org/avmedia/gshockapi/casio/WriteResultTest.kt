package org.avmedia.gshockapi.casio

import kotlinx.coroutines.runBlocking
import org.avmedia.gshockapi.ble.GetSetMode
import org.avmedia.gshockapi.io.RawSettingIO
import org.avmedia.gshockapi.io.SafeSettingWrite
import org.avmedia.gshockapi.io.SettingWriteResult
import org.avmedia.gshockapi.io.WriteNotConfirmed
import org.avmedia.gshockapi.log.LibraryLog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.util.Collections

/** A write the watch refused carries its GATT status to the queue's outcome, its log line and a setting write's result. */
class WriteResultTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(30)

    private val savedSink = LibraryLog.sink

    @After fun restore() {
        LibraryLog.sink = savedSink
    }

    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test fun aRefusedWriteCarriesItsGattStatusIntoTheOutcomeAndTheLog() =
        runBlocking {
            val lines = Collections.synchronizedList(mutableListOf<String>())
            LibraryLog.sink = org.avmedia.gshockapi.log.LibraryLogSink { _, text -> lines += text }
            val refusing =
                WatchQueue(
                    transport =
                        object : WatchTransport {
                            override suspend fun write(
                                channel: WatchChannel,
                                frame: ByteArray,
                            ): Boolean = false

                            override suspend fun writeResult(
                                channel: WatchChannel,
                                frame: ByteArray,
                            ): WriteResult = WriteResult(false, 3)
                        },
                    readTimeoutMs = 400,
                )
            val out = refusing.enqueue(GetSetMode.SET, b(0x25, 0x18, 0x18, 0x17, 0x20, 0x01, 0x01)).await()
            assertFalse(out.ok)
            assertEquals(3, out.status)
            assertEquals("The watch refused the write (GATT status 3).", out.reason)
            assertTrue(lines.toString(), lines.contains("request 25 failed: The watch refused the write (GATT status 3)."))
        }

    @Test fun aWriteWithoutWriteResultKeepsItsWords() =
        runBlocking {
            val out = WatchQueue(transport = { _, _ -> false }, readTimeoutMs = 400).enqueue(GetSetMode.SET, b(0x25, 0x18)).await()
            assertFalse(out.ok)
            assertNull(out.status)
            assertEquals("The write to the watch failed.", out.reason)
        }

    private val original = b(0x4F, 1, 2, 3, 4)

    private fun changeByteOne(frame: ByteArray) = frame.copyOf().also { it[1] = 9 }

    @Test fun aRefusedSettingWriteWithoutReadBackIsRefused() =
        runBlocking {
            var reads = 0
            val w = SafeSettingWrite(read = { if (reads++ == 0) original else null }, write = { throw WriteNotConfirmed("write refused (status 3)", 3) })
            assertEquals(SettingWriteResult.Failed(SafeSettingWrite.REFUSED), w.update(0x4F, setOf(1), change = ::changeByteOne))
        }

    @Test fun aRefusedSettingWriteWhoseReadBackShowsTheOldValueIsRefused() =
        runBlocking {
            val w = SafeSettingWrite(read = { original }, write = { throw WriteNotConfirmed("write refused (status 3)", 3) })
            assertEquals(SettingWriteResult.Failed(SafeSettingWrite.REFUSED), w.update(0x4F, setOf(1), change = ::changeByteOne))
        }

    @Test fun aRefusedSettingWriteWhoseReadBackShowsTheNewValueIsDone() =
        runBlocking {
            var reads = 0
            val w =
                SafeSettingWrite(
                    read = { if (reads++ == 0) original else changeByteOne(original) },
                    write = { throw WriteNotConfirmed("write refused (status 3)", 3) },
                )
            assertEquals(SettingWriteResult.Done, w.update(0x4F, setOf(1), change = ::changeByteOne))
        }

    @Test fun theLogWordsOfAWriteResult() {
        assertEquals("confirmed", RawSettingIO.writeWords(WriteResult(true)))
        assertEquals("write refused (status 3)", RawSettingIO.writeWords(WriteResult(false, 3)))
        assertEquals("no write result", RawSettingIO.writeWords(WriteResult(false)))
    }
}
