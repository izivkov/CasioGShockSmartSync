package org.avmedia.gshockapi.io

import org.avmedia.gshockapi.model.WorkoutSession
import org.avmedia.gshockapi.model.WorkoutSports
import org.avmedia.gshockapi.model.WorkoutSummary
import org.avmedia.gshockapi.model.WorkoutUnits

/** Puts the decoded parts of one workout together. Pure. */
object WorkoutSessionBuilder {
    /** [minuteLapBlocks]: the one-minute lap chain (header offset 55); decoded for the walking family only. */
    fun build(
        slot: Int,
        header: WorkoutHeader,
        dataBlocks: List<ByteArray>,
        lapBlocks: List<ByteArray>,
        minuteLapBlocks: List<ByteArray> = emptyList(),
    ): WorkoutSession {
        val warnings = ArrayList<String>()
        val sport = header.sport
        if (WorkoutSportFamily.of(sport) == null) warnings += "unknown sport code $sport"
        if (WorkoutSportFamily.isInferred(sport)) warnings += "sport $sport is decoded like its running or walking kind (unconfirmed)"
        val summary = WorkoutSummaryDecoder.decode(header.raw, sport, header.formatVersion)
        if (summary == null) warnings += "summary not decoded"
        val dataPayload = cut(WorkoutRecords.join(dataBlocks), header.dataBytes, "data", warnings)
        val lapPayload = cut(WorkoutRecords.join(lapBlocks), header.lapBytes, "laps", warnings)
        val samples = WorkoutRecords.samples(sport, dataPayload)
        val laps = WorkoutRecords.laps(sport, lapPayload)
        val minuteLaps =
            if (WorkoutSportFamily.of(sport) == WorkoutSportFamily.WALKING && minuteLapBlocks.isNotEmpty()) {
                WorkoutRecords.minuteLaps(cut(WorkoutRecords.join(minuteLapBlocks), header.minuteLapBytes, "minute laps", warnings))
            } else {
                emptyList()
            }
        WorkoutRecords.sampleRecordSize(sport)?.let { if (dataPayload.size % it != 0) warnings += "data ends in a cut record" }
        WorkoutRecords.lapRecordSize(sport)?.let { if (lapPayload.size % it != 0) warnings += "laps end in a cut record" }
        return WorkoutSession(
            slot = slot,
            sport = sport,
            sportName = WorkoutSports.name(sport),
            startUtcMillis = header.startUtcMillis,
            endUtcMillis = header.endUtcMillis,
            utcOffsetRaw = header.utcOffsetRaw,
            hasGps = header.hasGps,
            formatVersion = header.formatVersion,
            summary = summary ?: WorkoutSummary(),
            laps = laps,
            samples = samples,
            unconfirmed = WorkoutUnits.UNCONFIRMED,
            warnings = warnings,
            minuteLaps = minuteLaps,
        )
    }

    /**
     * The log line for a workout whose layout is a guess (sport 2, 3, 6 or 7), with its raw header so a real one is
     * noticed; null for any other sport.
     */
    fun inferredLine(slot: Int, header: WorkoutHeader): String? =
        if (!WorkoutSportFamily.isInferred(header.sport)) {
            null
        } else {
            "Workout read: slot $slot sport ${header.sport} has no known layout, decoded as its running or walking kind; header " +
                header.raw.joinToString(" ") { "%02X".format(it) }
        }

    /** The log line with the byte count of the one-minute lap chain and the records cut from it (not the bytes). */
    fun minuteLapLine(slot: Int, header: WorkoutHeader, minuteLapBlocks: List<ByteArray>, session: WorkoutSession): String {
        val bytes = WorkoutRecords.join(minuteLapBlocks).size.toLong().coerceAtMost(header.minuteLapBytes.coerceAtLeast(0))
        return "Workout read: slot $slot minute laps ${header.minuteLapBytes} bytes announced, $bytes read, ${session.minuteLaps.size} records"
    }

    /** Cuts the joined payload to the byte count the header announces; a shorter payload is kept and noted. */
    private fun cut(joined: ByteArray, announced: Long, what: String, warnings: MutableList<String>): ByteArray {
        if (announced in 0..joined.size.toLong()) return joined.copyOf(announced.toInt())
        warnings += "$what: header announces $announced bytes, chain holds ${joined.size}"
        return joined
    }
}
