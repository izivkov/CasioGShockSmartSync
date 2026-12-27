package org.avmedia.gshockapi.io

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The read-modify-write rule: untouched bytes stay identical, a write is read back, a mismatch is never retried. */
class SafeSettingWriteTest {
    private class FakeWatch(var value: ByteArray, val keeps: Boolean = true, val answers: Boolean = true) {
        val writes = mutableListOf<ByteArray>()
        var reads = 0

        suspend fun read(code: Int): ByteArray? {
            reads++
            return if (answers) value.copyOf() else null
        }

        suspend fun write(frame: ByteArray) {
            writes += frame.copyOf()
            if (keeps) value = frame.copyOf()
        }
    }

    private val original = byteArrayOf(0x4F, 3, 23, 15, 6, 45, 1, 0x7B, 60, 45)

    private fun writer(w: FakeWatch) = SafeSettingWrite(w::read, w::write)

    @Test
    fun writesTheChangeAndReadsItBack() = runBlocking {
        val watch = FakeWatch(original)
        val result = writer(watch).update(0x4F, PhysicalSettingsCodec.BEDTIME_BYTES) { PhysicalSettingsCodec.withBedtime(it, 22, 0) }
        assertEquals(SettingWriteResult.Done, result)
        assertEquals(1, watch.writes.size)
        assertEquals(2, watch.reads)
        // every byte outside the bedtime is the one the watch had
        for (i in original.indices) if (i !in PhysicalSettingsCodec.BEDTIME_BYTES) assertEquals(original[i], watch.value[i])
    }

    @Test
    fun anUnchangedValueIsNotWritten() = runBlocking {
        val watch = FakeWatch(original)
        val result = writer(watch).update(0x4F, PhysicalSettingsCodec.BEDTIME_BYTES) { PhysicalSettingsCodec.withBedtime(it, 23, 15) }
        assertEquals(SettingWriteResult.Unchanged, result)
        assertTrue(watch.writes.isEmpty())
    }

    @Test
    fun aWatchThatDoesNotKeepTheValueIsReportedOnceWithoutARetry() = runBlocking {
        val watch = FakeWatch(original, keeps = false)
        val result = writer(watch).update(0x4F, PhysicalSettingsCodec.BEDTIME_BYTES) { PhysicalSettingsCodec.withBedtime(it, 22, 0) }
        assertTrue(result is SettingWriteResult.Failed)
        assertEquals(1, watch.writes.size)
        assertEquals(2, watch.reads)
        assertArrayEquals(original, watch.value)
    }

    @Test
    fun aChangeThatTouchesAnotherByteIsStoppedBeforeTheWrite() = runBlocking {
        val watch = FakeWatch(original)
        val result = writer(watch).update(0x4F, PhysicalSettingsCodec.BEDTIME_BYTES) { frame ->
            PhysicalSettingsCodec.withBedtime(frame, 22, 0)!!.also { it[8] = 0 }
        }
        assertTrue(result is SettingWriteResult.Failed)
        assertTrue(watch.writes.isEmpty())
    }

    @Test
    fun aSilentWatchIsAPlainErrorAndNothingIsWritten() = runBlocking {
        val watch = FakeWatch(original, answers = false)
        val result = writer(watch).update(0x4F, PhysicalSettingsCodec.BEDTIME_BYTES) { PhysicalSettingsCodec.withBedtime(it, 22, 0) }
        assertTrue(result is SettingWriteResult.Failed)
        assertTrue(watch.writes.isEmpty())
    }

    @Test
    fun aFrameTheCodecDoesNotKnowIsNeverWritten() = runBlocking {
        val watch = FakeWatch(byteArrayOf(0x45, 1, 2))
        val result = writer(watch).update(0x45, ProfileCodec.BYTES) { ProfileCodec.withHeightAndWeight(it, 180, 79) }
        assertTrue(result is SettingWriteResult.Failed)
        assertTrue(watch.writes.isEmpty())
    }

    @Test
    fun anAnswerForAnotherCodeIsNotTrusted() = runBlocking {
        val watch = FakeWatch(byteArrayOf(0x13, 1, 2, 3))
        val result = writer(watch).update(0x4F, PhysicalSettingsCodec.BEDTIME_BYTES) { PhysicalSettingsCodec.withBedtime(it, 22, 0) }
        assertTrue(result is SettingWriteResult.Failed)
        assertTrue(watch.writes.isEmpty())
    }

    @Test
    fun aWatchThatIsSlowToAnswerTheReadBackIsNotAFailureOfAConfirmedWrite() = runBlocking {
        var reads = 0
        val written = mutableListOf<ByteArray>()
        val w = SafeSettingWrite(read = { if (reads++ == 0) original else null }, write = { written += it })
        val result = w.update(0x4F, PhysicalSettingsCodec.BEDTIME_BYTES) { PhysicalSettingsCodec.withBedtime(it, 22, 0) }
        assertEquals(SettingWriteResult.Written, result)
        assertEquals(1, written.size)
    }

    @Test
    fun aWriteWithoutWriteResultThatTheWatchKeptIsDone() = runBlocking {
        var onWatch = original
        val w = SafeSettingWrite(read = { onWatch }, write = { onWatch = it; throw WriteNotConfirmed("no write result") })
        val result = w.update(0x4F, PhysicalSettingsCodec.BEDTIME_BYTES) { PhysicalSettingsCodec.withBedtime(it, 22, 0) }
        assertEquals(SettingWriteResult.Done, result)
    }

    @Test
    fun aWriteWithoutWriteResultThatTheWatchDidNotKeepIsReported() = runBlocking {
        val w = SafeSettingWrite(read = { original }, write = { throw WriteNotConfirmed("no write result") })
        val result = w.update(0x4F, PhysicalSettingsCodec.BEDTIME_BYTES) { PhysicalSettingsCodec.withBedtime(it, 22, 0) }
        assertTrue(result is SettingWriteResult.Failed)
    }

    @Test
    fun aWriteWithoutWriteResultOrReadBackIsUnconfirmedNotRefused() = runBlocking {
        var reads = 0
        val w = SafeSettingWrite(read = { if (reads++ == 0) original else null }, write = { throw WriteNotConfirmed("no write result") })
        val result = w.update(0x4F, PhysicalSettingsCodec.BEDTIME_BYTES) { PhysicalSettingsCodec.withBedtime(it, 22, 0) }
        assertEquals(SettingWriteResult.Unconfirmed, result)
    }

    @Test
    fun aRefusedWriteWithoutReadBackIsRefusedNotUnconfirmed() = runBlocking {
        var reads = 0
        val w = SafeSettingWrite(read = { if (reads++ == 0) original else null }, write = { throw WriteNotConfirmed("write refused (status 3)", 3) })
        val result = w.update(0x4F, PhysicalSettingsCodec.BEDTIME_BYTES) { PhysicalSettingsCodec.withBedtime(it, 22, 0) }
        assertEquals(SettingWriteResult.Failed(SafeSettingWrite.REFUSED), result)
    }

    @Test
    fun aRefusedWriteWhoseReadBackShowsTheOldValueIsRefused() = runBlocking {
        val w = SafeSettingWrite(read = { original }, write = { throw WriteNotConfirmed("write refused (status 3)", 3) })
        val result = w.update(0x4F, PhysicalSettingsCodec.BEDTIME_BYTES) { PhysicalSettingsCodec.withBedtime(it, 22, 0) }
        assertEquals(SettingWriteResult.Failed(SafeSettingWrite.REFUSED), result)
    }

    @Test
    fun theLogWordsOfAWriteResult() {
        assertEquals("confirmed", LinkRawSettings.writeWords(org.avmedia.gshockapi.casio.WriteResult(true)))
        assertEquals("write refused (status 3)", LinkRawSettings.writeWords(org.avmedia.gshockapi.casio.WriteResult(false, 3)))
        assertEquals("no write result", LinkRawSettings.writeWords(org.avmedia.gshockapi.casio.WriteResult(false)))
    }
}
