package org.avmedia.gshockapi.io

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The per-activity codecs of the 0x54 wrapper: run measurement (0x40), heart rate (0x41) and training alerts (0x55), on
 * frames in the layouts read from a GBX-H5600.
 */
class ActivityItemCodecsTest {
    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    private fun changed(
        a: ByteArray,
        b: ByteArray,
    ) = a.indices.filter { a[it] != b[it] }.toSet()

    @Test
    fun runMeasurementBitZeroIsAutoLapAndBitTwoTrainingAlerts() {
        // Auto pause + training alerts, auto lap off, lap 1.0 km, lap screen 0.
        val inner = bytes(0x40, 0x06, 0x0A, 0x00, 0x00, 0x00)
        val s = RunMeasurementCodec.parse(inner)!!
        assertFalse(s.autoLap)
        assertTrue(s.autoPause)
        assertTrue(s.trainingAlerts)

        val lap = RunMeasurementCodec.withAutoLap(inner, true)!!
        assertEquals(0x07, lap[1].toInt())
        assertEquals(RunMeasurementCodec.FLAG_BYTES, changed(inner, lap))

        val off = RunMeasurementCodec.withTrainingAlerts(inner, false)!!
        assertFalse(RunMeasurementCodec.parse(off)!!.trainingAlerts)
        assertTrue(RunMeasurementCodec.parse(off)!!.autoPause)
    }

    @Test
    fun autoLapDistanceIsInTenthsOfAKilometre() {
        val inner = bytes(0x40, 0x06, 0x0A, 0x00, 0x00, 0x00)
        assertEquals(10, RunMeasurementCodec.parse(inner)!!.lapDistanceRaw)
        val lap = RunMeasurementCodec.withLapDistance(inner, 100)!!
        assertEquals(100, RunMeasurementCodec.parse(lap)!!.lapDistanceRaw)
        assertTrue(changed(inner, lap).all { it in RunMeasurementCodec.LAP_BYTES })
        assertNull(RunMeasurementCodec.withLapDistance(inner, 0))
        assertNull(RunMeasurementCodec.withLapDistance(inner, 101))
    }

    @Test
    fun heartRateTargetZoneIsWritable() {
        val inner = bytes(0x41, 0x01, 0x03, 0x00, 0x00)
        val zone = HeartRateFlagsCodec.withZone(inner, 5)!!
        assertEquals(5, zone[2].toInt())
        assertEquals(HeartRateFlagsCodec.ZONE_BYTES, changed(inner, zone))
        assertNull(HeartRateFlagsCodec.withZone(inner, 0))
        assertNull(HeartRateFlagsCodec.withZone(inner, 6))
    }

    @Test
    fun trainingAlertRepeatIsACount() {
        val inner = bytes(0x55, 3, 0x1E, 0, 0x3C, 0, 255, 0xE8, 0x03, 0xD0, 0x07, 0, 50, 1, 100)
        val s = TrainingAlertCodec.parse(inner)!!
        assertEquals(TrainingAlertCodec.NO_LIMIT, s.distanceRepeat)
        assertEquals(0, s.caloriesRepeat)
        assertEquals(1, s.altitudeRepeat)

        val calories = TrainingAlertCodec.withCaloriesRepeat(inner, TrainingAlertCodec.MAX_TIMES)!!
        assertEquals(10, TrainingAlertCodec.parse(calories)!!.caloriesRepeat)
        assertEquals(TrainingAlertCodec.CALORIES_BYTES, changed(inner, calories))
        assertEquals(3, TrainingAlertCodec.parse(TrainingAlertCodec.withDistanceRepeat(inner, 3)!!)!!.distanceRepeat)
        assertNull(TrainingAlertCodec.withDistanceRepeat(inner, 11))
        assertNull(TrainingAlertCodec.withDistanceRepeat(inner, 254))
        assertNull(TrainingAlertCodec.parse(bytes(0x55, 0, 0, 0, 0, 0, 77, 0, 0, 0, 0, 0, 0, 0, 0)))
    }

    // Running, class 0x40: auto pause + training alerts, lap 1.0 km, 0xEE unknown, lap screen 1.
    private val running40 = bytes(0x54, 0x01, 0x40, 0x06, 0x0A, 0x00, 0xEE, 0x01)

    @Test
    fun requestIs54ZeroActivityClassZero() {
        assertArrayEquals(bytes(0x54, 0, 0x01, 0x40, 0), ActivityItemCodec.request(ActivityItemCodec.RUNNING, ActivityItemCodec.RUN))
        assertArrayEquals(
            bytes(0x54, 0, 0x0E, 0x55, 0),
            ActivityItemCodec.request(ActivityItemCodec.INTERVAL_TIMER, ActivityItemCodec.TRAINING_ALERT),
        )
    }

    @Test
    fun innerFrameRoundTripsThroughTheWrapper() {
        val item = ActivityItemCodec.parse(running40, 0x01, 0x40)!!
        val inner = ActivityItemCodec.inner(running40, item)
        assertArrayEquals(bytes(0x40, 0x06, 0x0A, 0x00, 0xEE, 0x01), inner)
        assertArrayEquals(running40, ActivityItemCodec.frame(0x01, inner))
    }

    @Test
    fun answerForAnotherActivityOrClassIsNotTaken() {
        assertNull(ActivityItemCodec.parse(running40, 0x02, 0x40))
        assertNull(ActivityItemCodec.parse(running40, 0x01, 0x41))
        assertNull(ActivityItemCodec.parse(bytes(0x53, 0x01, 0x40, 0x06), 0x01, 0x40))
        assertNull(ActivityItemCodec.parse(bytes(0x54, 0x01, 0x40), 0x01, 0x40))
    }

    @Test
    fun runMeasurementLapScreenAndPhoneLocation() {
        val inner = ActivityItemCodec.inner(running40, ActivityItemCodec.parse(running40, 0x01, 0x40)!!)
        assertEquals(RunMeasurementCodec.Setting(true, true, false, 10, 1, false), RunMeasurementCodec.parse(inner))
        val screen = RunMeasurementCodec.withLapScreen(inner, 0)!!
        assertEquals(0, RunMeasurementCodec.parse(screen)!!.lapScreen)
        assertEquals(RunMeasurementCodec.LAP_SCREEN_BYTES, changed(inner, screen))
        assertNull(RunMeasurementCodec.withLapScreen(inner, 2))
        assertTrue(RunMeasurementCodec.parse(RunMeasurementCodec.withPhoneLocation(inner, true)!!)!!.phoneLocation)
    }

    @Test
    fun heartRateZoneAlertIsBitFour() {
        val inner = bytes(0x41, 0x01, 0x03, 0x00, 0x00)
        assertFalse(HeartRateFlagsCodec.parse(inner)!!.zoneAlert)
        val alert = HeartRateFlagsCodec.withZoneAlert(inner, true)!!
        assertEquals(0x11, alert[1].toInt())
        assertEquals(HeartRateFlagsCodec.FLAG_BYTES, changed(inner, alert))
        assertEquals(1..5, HeartRateFlagsCodec.ZONES)
    }

    @Test
    fun trainingAlertLayoutAndTimeRepeat() {
        val inner = bytes(0x55, 3, 0x1E, 0, 0x3C, 0, 255, 0xE8, 0x03, 0xD0, 0x07, 0, 50, 1, 100)
        assertEquals(TrainingAlertCodec.Setting(30, 60, 255, 1000, 2000, 0, 50, 1, 100, 3), TrainingAlertCodec.parse(inner))

        val time = TrainingAlertCodec.withTimeRepeat(inner, 10)!!
        assertEquals(TrainingAlertCodec.TIME_BYTES, changed(inner, time))
        assertEquals(10, TrainingAlertCodec.parse(time)!!.timeRepeat)
        assertEquals(TrainingAlertCodec.DISTANCE_BYTES, changed(inner, TrainingAlertCodec.withDistanceRepeat(inner, 0)!!))
        assertEquals(TrainingAlertCodec.ALTITUDE_BYTES, changed(inner, TrainingAlertCodec.withAltitudeRepeat(inner, 2)!!))
        assertNull(TrainingAlertCodec.withTimeRepeat(inner, 11))
        assertNull(TrainingAlertCodec.withTimeRepeat(inner, 254))
        assertNull(TrainingAlertCodec.parse(inner.copyOf(14)))
    }

    /** A watch that confirms every write but keeps only what [keeps] allows, like the real one. */
    private class FakeWatch(var frame: ByteArray, val keeps: (ByteArray) -> Boolean) {
        val written = mutableListOf<ByteArray>()

        suspend fun read(): ByteArray = frame.copyOf()

        suspend fun write(out: ByteArray) {
            written += out
            if (keeps(out)) frame = out.copyOf()
        }
    }

    private suspend fun update(
        watch: FakeWatch,
        activity: Int,
        cls: Int,
        touched: Set<Int>,
        change: (ByteArray) -> ByteArray?,
    ) = ActivityItemCodec.update(SafeSettingWrite({ null }, watch::write), watch::read, activity, cls, touched, change)

    @Test
    fun updateWritesTheWrappedFrameAndReadsBack() =
        runBlocking {
            val watch = FakeWatch(running40) { true }
            val result = update(watch, 0x01, 0x40, RunMeasurementCodec.FLAG_BYTES) { RunMeasurementCodec.withAutoLap(it, true) }
            assertEquals(SettingWriteResult.Done, result)
            assertArrayEquals(bytes(0x54, 0x01, 0x40, 0x07, 0x0A, 0x00, 0xEE, 0x01), watch.written.single())
        }

    @Test
    fun updateKeepsTheShiftedShapeOfTheAnswer() =
        runBlocking {
            val shifted = bytes(0x54, 0x00, 0x01, 0x40, 0x06, 0x0A, 0x00, 0xEE, 0x01)
            val watch = FakeWatch(shifted) { true }
            val result = update(watch, 0x01, 0x40, RunMeasurementCodec.FLAG_BYTES) { RunMeasurementCodec.withAutoLap(it, true) }
            assertEquals(SettingWriteResult.Done, result)
            assertArrayEquals(bytes(0x54, 0x00, 0x01, 0x40, 0x07, 0x0A, 0x00, 0xEE, 0x01), watch.written.single())
        }

    @Test
    fun aDroppedWriteIsReportedByTheReadBack() =
        runBlocking {
            // Gym workout refuses auto pause: the write is confirmed, the value is not kept.
            val gym = bytes(0x54, 0x06, 0x40, 0x04, 0x0A, 0x00, 0x00, 0x00)
            val watch = FakeWatch(gym) { false }
            val result = update(watch, 0x06, 0x40, RunMeasurementCodec.FLAG_BYTES) { RunMeasurementCodec.withAutoPause(it, true) }
            assertTrue(result is SettingWriteResult.Failed)
        }

    @Test
    fun aChangeOutsideTheTouchedBytesIsRefused() =
        runBlocking {
            val watch = FakeWatch(running40) { true }
            val result = update(watch, 0x01, 0x40, RunMeasurementCodec.FLAG_BYTES) { RunMeasurementCodec.withLapDistance(it, 25) }
            assertTrue(result is SettingWriteResult.Failed)
            assertTrue(watch.written.isEmpty())
        }

    @Test
    fun noAnswerChangesNothing() =
        runBlocking {
            val writer = SafeSettingWrite({ null }, { error("no write") })
            val result =
                ActivityItemCodec.update(writer, { null }, 0x01, 0x40, RunMeasurementCodec.FLAG_BYTES) {
                    RunMeasurementCodec.withAutoLap(it, true)
                }
            assertTrue(result is SettingWriteResult.Failed)
        }
}
