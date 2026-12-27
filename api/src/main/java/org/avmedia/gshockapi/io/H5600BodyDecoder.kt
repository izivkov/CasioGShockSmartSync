package org.avmedia.gshockapi.io

import org.avmedia.gshockapi.model.BodyReadings
import org.avmedia.gshockapi.model.BreathingSession
import org.avmedia.gshockapi.model.CardioStatus
import org.avmedia.gshockapi.model.Spo2Reading
import org.avmedia.gshockapi.model.StairsRecord
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Decodes the LifeLog sections for blood oxygen (0x59), breathing exercises (0x58), cardio status (0x5B)
 * and stairs (0x57). Pure.
 *
 * Times: the watch keeps the times of the blood oxygen, breathing and stairs records in UTC, like the sleep records. Each
 * is turned into the wall clock of the zone given to [decode], with that zone's offset at the instant. The zone byte after
 * each time is not used: the times read right without it.
 *
 * Breathing record (15 bytes): 0..4 start (BCD year, month, day, hour, minute), 5 zone byte, 6/7 total time, 8/9 time in
 * the "optimal" zone, 10/11 in the "very good" zone, 12/13 in the "good" zone (each BCD minutes and seconds), 14 not used.
 *
 * Stairs record (12 bytes): 0..5 BCD time with seconds, 6 zone byte, 7 not used, u16 at 8 and u16 at 10. The two
 * counts are read as up and down by the order of the day values, unconfirmed.
 */
object H5600BodyDecoder {
    private const val SPO2_BYTES = 10
    private const val BREATHING_BYTES = 15
    private const val CARDIO_BYTES = 14
    private const val STAIRS_BYTES = 12
    private const val MAX_LOAD_RATIO = 9.99f
    private const val MAX_CARDIO_VALUE = 999
    private const val CARDIO_BLOCK_BYTES = 9

    fun decode(
        spo2: ByteArray?,
        breathing: ByteArray?,
        cardio: ByteArray?,
        stairs: ByteArray?,
        zone: ZoneId = ZoneOffset.UTC,
    ): BodyReadings =
        BodyReadings(
            spo2 = records(spo2, SPO2_BYTES).mapNotNull { spo2Reading(it, zone) }.sortedBy { it.time },
            breathingSessions = records(breathing, BREATHING_BYTES).mapNotNull { breathingSession(it, zone) }.sortedBy { it.time },
            cardio = records(cardio, CARDIO_BYTES).mapNotNull { cardioStatus(it) }.maxByOrNull { it.date },
            stairs = records(stairs, STAIRS_BYTES).mapNotNull { stairsRecord(it, zone) }.sortedBy { it.time },
        )

    /**
     * One log line per decoded blood oxygen, breathing and stairs record (local times, values, never the raw bytes), as in
     * "Breathing: 2026-12-16 23:54, 3:00 total, optimal 1:10, very good 0:50, good 0:40". Pure.
     */
    fun logLines(body: BodyReadings): List<String> {
        fun at(t: java.time.LocalDateTime) = t.toLocalDate().toString() + " " + String.format(java.util.Locale.ROOT, "%02d:%02d", t.hour, t.minute)
        fun ms(seconds: Int?) = seconds?.let { String.format(java.util.Locale.ROOT, "%d:%02d", it / 60, it % 60) } ?: "?"
        return body.spo2.map { "Blood oxygen: ${at(it.time)}, ${it.percent} %" } +
            body.breathingSessions.map {
                "Breathing: ${at(it.time)}, ${ms(it.totalSeconds)} total, optimal ${ms(it.optimalSeconds)}, " +
                    "very good ${ms(it.veryGoodSeconds)}, good ${ms(it.goodSeconds)}"
            } +
            body.stairs.map {
                "Stairs: ${at(it.time)}:${String.format(java.util.Locale.ROOT, "%02d", it.time.second)}, up ${it.up}, down ${it.down} (up and down likely, unconfirmed)"
            }
    }

    private fun records(
        body: ByteArray?,
        size: Int,
    ): List<ByteArray> = if (body == null) emptyList() else (0 until body.size / size).map { body.copyOfRange(it * size, (it + 1) * size) }

    private fun spo2Reading(record: ByteArray, zone: ZoneId): Spo2Reading? {
        val time = Bcd.dateTime(record, 0) ?: return null
        val percent = Bcd.validU8(record[6])?.takeIf { it in 50..100 } ?: return null
        return Spo2Reading(H5600SleepDecoder.local(time, zone), percent)
    }

    private fun breathingSession(record: ByteArray, zone: ZoneId): BreathingSession? {
        val time = Bcd.dateTime(record, 0) ?: return null
        return BreathingSession(
            time = H5600SleepDecoder.local(time, zone),
            totalSeconds = minutesSeconds(record, 6),
            optimalSeconds = minutesSeconds(record, 8),
            veryGoodSeconds = minutesSeconds(record, 10),
            goodSeconds = minutesSeconds(record, 12),
        )
    }

    /** BCD minutes and seconds at [at] as seconds; null when a byte is not BCD or the seconds are above 59. */
    private fun minutesSeconds(record: ByteArray, at: Int): Int? {
        val minutes = Bcd.byte(record[at]) ?: return null
        val seconds = Bcd.byte(record[at + 1])?.takeIf { it < 60 } ?: return null
        return minutes * 60 + seconds
    }

    private fun cardioStatus(record: ByteArray): CardioStatus? {
        val date = Bcd.date(record, 0) ?: return null
        return cardioBlock(record, 4, date)
    }

    /**
     * The 9-byte cardio block at [at]: float load ratio (0 to 9.99), u8 feedback (1 to 4), u16 strain and u16
     * tolerance (each up to 999). Shared by the cardio status section 0x5B and the current values 0x65. Null when every value
     * is "no data" or the block does not fit.
     */
    internal fun cardioBlock(bytes: ByteArray, at: Int, date: java.time.LocalDate): CardioStatus? {
        if (at < 0 || bytes.size < at + CARDIO_BLOCK_BYTES) return null
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        fun u16(pos: Int) = (buffer.getShort(at + pos).toInt() and 0xFFFF).takeIf { it <= MAX_CARDIO_VALUE }
        val ratio = buffer.getFloat(at).takeIf { it.isFinite() && it >= 0f && it <= MAX_LOAD_RATIO }
        val feedback = Bcd.validU8(bytes[at + 4])?.takeIf { it in 1..4 }
        val status = CardioStatus(date, ratio, feedback, u16(5), u16(7))
        val empty = ratio == null && feedback == null && status.strain == null && status.tolerance == null
        return if (empty) null else status
    }

    private fun stairsRecord(record: ByteArray, zone: ZoneId): StairsRecord? {
        val time = Bcd.dateTime(record, 0, withSeconds = true)?.let { H5600SleepDecoder.local(it, zone) } ?: return null
        val buffer = ByteBuffer.wrap(record).order(ByteOrder.LITTLE_ENDIAN)
        val up = (buffer.getShort(8).toInt() and 0xFFFF).takeIf { it < 0xFFFE } ?: return null
        val down = (buffer.getShort(10).toInt() and 0xFFFF).takeIf { it < 0xFFFE } ?: return null
        return StairsRecord(time, up, down)
    }
}
