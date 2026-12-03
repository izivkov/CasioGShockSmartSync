package org.avmedia.gshockapi.io

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class SafeSettingWriteTest {
    @Test
    fun unconfirmedWriteThatReadBackAsAppliedIsSuccessful() =
        runBlocking {
            val before = byteArrayOf(0x13, 0x00)
            val after = byteArrayOf(0x13, 0x01)
            var readCount = 0
            val events = mutableListOf<String>()
            val writer =
                SafeSettingWrite(
                    read = {
                        events += "read"
                        if (readCount++ == 0) before.copyOf() else after.copyOf()
                    },
                    write = {
                        events += "write"
                        throw WriteNotConfirmed("no GATT result")
                    },
                    settle = { events += "settle" },
                )

            val result = writer.update(0x13, setOf(1)) { frame -> frame.copyOf().also { it[1] = 0x01 } }

            assertEquals(SettingWriteResult.Done, result)
            assertEquals(listOf("read", "write", "settle", "read"), events)
        }

    @Test
    fun unconfirmedWriteThatDidNotReadBackAsAppliedStillFails() =
        runBlocking {
            val before = byteArrayOf(0x13, 0x00)
            val writer =
                SafeSettingWrite(
                    read = { before.copyOf() },
                    write = { throw WriteNotConfirmed("no GATT result") },
                    settle = {},
                )

            val result = writer.update(0x13, setOf(1)) { frame -> frame.copyOf().also { it[1] = 0x01 } }

            assertEquals(
                SettingWriteResult.Failed("The watch did not confirm the change. Check the setting on the watch."),
                result,
            )
        }
}
