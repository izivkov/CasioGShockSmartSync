package org.avmedia.gshockapi.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The CRC-16/KERMIT after each 512-byte LifeLog chunk, over the chunk as received (before the inversion). */
class H5600LifeLogChecksumTest {
    private fun recorded(): Pair<List<ByteArray>, LinkedHashMap<Int, Int>> {
        val text = javaClass.getResourceAsStream("/h5600_lifelog_2026-10-28.txt")!!.bufferedReader().readLines()
        val notifications = mutableListOf<ByteArray>()
        val announced = LinkedHashMap<Int, Int>()
        for (line in text) {
            val part = line.trim().split(" ")
            when (part[0]) {
                "A" -> announced[part[1].toInt(16)] = part[2].toInt()
                "N" -> notifications += part[1].chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            }
        }
        return notifications to announced
    }

    /** Made-up blocks as the watch sends them: inverted, each chunk followed by its checksum, low byte first. */
    private fun send(vararg blocks: ByteArray): List<ByteArray> =
        blocks.flatMap { block ->
            block.toList().chunked(512).flatMap { chunk ->
                val wire = chunk.map { (it.toInt() xor 0xFF).toByte() }.toByteArray()
                val crc = WorkoutCodec.crc16Kermit(wire)
                wire.toList() + listOf(crc.toByte(), (crc shr 8).toByte())
            }
        }.chunked(18).map { byteArrayOf(0x05) + it.toByteArray() }

    @Test
    fun everyChunkOfTheRecordedSessionMatches() {
        val (notifications, announced) = recorded()
        assertNull(H5600HealthDecoder.checksumFailure(notifications, announced))
        val data = H5600HealthDecoder.decode(notifications, announced, java.time.ZoneId.of("UTC"))!!
        assertTrue(data.warnings.none { it.contains("checksum") })
    }

    @Test
    fun aChangedByteIsFoundInItsChunk() {
        val header = ByteArray(20) { it.toByte() }
        val block = ByteArray(1200) { (it % 251).toByte() }
        val announced = linkedMapOf(0 to 20, 0x50 to 1200)
        val good = send(header, block)
        assertNull(H5600HealthDecoder.checksumFailure(good, announced))
        // Notification 10 carries bytes of the block's first chunk (chunk 2; chunk 1 is the header).
        val bad = good.mapIndexed { i, n -> if (i == 10) n.copyOf().also { it[5] = (it[5] + 1).toByte() } else n }
        assertEquals("LifeLog chunk 2 checksum mismatch", H5600HealthDecoder.checksumFailure(bad, announced))
    }

    @Test
    fun aCutStreamIsNotAMismatch() {
        val header = ByteArray(20) { it.toByte() }
        val block = ByteArray(1200) { (it % 251).toByte() }
        val cut = send(header, block).take(20)
        assertNull(H5600HealthDecoder.checksumFailure(cut, linkedMapOf(0 to 20, 0x50 to 1200)))
    }
}
