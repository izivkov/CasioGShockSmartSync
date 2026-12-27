package org.avmedia.gshockapi.io

import org.avmedia.gshockapi.casio.singleSetup
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.avmedia.gshockapi.casio.CasioConstants
import org.avmedia.gshockapi.casio.WatchChannel
import org.avmedia.gshockapi.casio.WatchLink
import org.avmedia.gshockapi.casio.WatchQueue
import org.avmedia.gshockapi.casio.WatchTransport
import org.avmedia.gshockapi.log.TestLog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Two real `0x28` answers: no workout waiting, and index 6 = 1 (workout waiting). */
private fun frame(hex: String): ByteArray = hex.split(" ").map { it.toInt(16).toByte() }.toByteArray()
private val NO_WORKOUT = frame("28 06 18 00 00 FA 00 00 00 00")
private val WORKOUT_WAITING = frame("28 06 17 00 00 FA 00 01 00 00")
private val WORKOUT_WAITING_LATER = frame("28 06 17 00 00 FA 00 01 00 00")

/**
 * A watch that answers `0x28` with [condition] and, while it holds an unfetched workout, never answers the LifeLog START or
 * its polls. Once the workouts are fetched it behaves as on every earlier read.
 */
private class WorkoutHoldingWatch(private val condition: ByteArray) : WatchTransport {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val events = CopyOnWriteArrayList<String>()
    @Volatile var workoutsPending = true
    @Volatile private var sixSeen = 0

    private fun later(block: () -> Unit) {
        scope.launch {
            delay(EVENT_MS)
            block()
        }
    }

    private fun status(bytes: ByteArray) {
        val hex = bytes.joinToString(" ") { "%02X".format(it) }
        WatchLink.onNotification(CasioConstants.CASIO_ALL_FEATURES_CHARACTERISTIC_UUID, hex)
        if (H5600HealthIO.isAwaitingSetupReply()) H5600HealthIO.onStatus(hex)
    }

    private fun convoy(vararg b: Int) = H5600HealthIO.onConvoy(b.joinToString(" ") { "%02X".format(it) })

    private fun drsp(vararg b: Int) = H5600HealthIO.onDrsp(b.joinToString(" ") { "%02X".format(it) })

    override suspend fun write(channel: WatchChannel, frame: ByteArray): Boolean {
        delay(EVENT_MS)
        val f = frame.map { it.toInt() and 0xFF }
        when (channel) {
            WatchChannel.READ_REQUEST -> later {
                status(if (f[0] == 0x28) condition else ByteArray(20).also { it[0] = f[0].toByte(); it[1] = 0x40; it[2] = 0x1F })
            }
            WatchChannel.DATA_REQUEST ->
                if (f[0] == 0x00 && f[1] == 0x2E && f[2] == 0xFF) {
                    events += if (workoutsPending) "START (workout pending)" else "START"
                    if (!workoutsPending && sixSeen >= 2) later { drsp(0x04, 0x2E, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF) }
                }
            WatchChannel.CONVOY -> when {
                f.size == 3 && f.all { it == 0 } -> if (!workoutsPending) later { convoy(0, 0, 0) }
                f[0] == 0x04 -> later { convoy(0x04, 0x00) }
                f[0] == 0x06 -> { sixSeen++; later { convoy(0x06, 0xFA, 0, 2, 0, 0, 0, 0, 0) } }
            }
            else -> Unit
        }
        return true
    }

    companion object {
        const val EVENT_MS = 20L
    }
}

/** Workouts flagged in `0x28` are read before the LifeLog START, so the read no longer hangs on such a watch. */
class LifeLogWorkoutsFirstTest {
    init { TestLog.install() }

    private val savedQueue = WatchLink.queue
    private val savedRun = H5600HealthIO.workoutsFirst

    @Before fun install() {
        H5600HealthIO.stepCounterSupported = { true }
        H5600HealthIO.readyWaitMs = 1_500L
        singleSetup.busy = { false }
        singleSetup.reset()
        singleSetup.onWatchSetupDone()
        TestLog.clear()
    }

    @After fun restore() {
        H5600HealthIO.stepCounterSupported = { org.avmedia.gshockapi.WatchInfo.hasStepCounter }
        H5600HealthIO.readyWaitMs = 35_000L
        H5600HealthIO.workoutsFirst = savedRun
        WatchLink.queue = savedQueue
        singleSetup.reset()
    }

    private fun run(condition: ByteArray): Pair<WorkoutHoldingWatch, List<String>> = runBlocking {
        val watch = WorkoutHoldingWatch(condition)
        WatchLink.queue = WatchQueue(transport = watch, readTimeoutMs = 2_000)
        H5600HealthIO.workoutsFirst = {
            watch.events += "workouts read"
            watch.workoutsPending = false
        }
        H5600HealthIO.request(peek = true)
        watch to TestLog.recentEvents()
    }

    @Test fun theFlagIsReadFromTheWatchConditionAnswers() {
        assertEquals(0, WorkoutReadTrigger.flagOf(NO_WORKOUT))
        assertEquals(1, WorkoutReadTrigger.flagOf(WORKOUT_WAITING))
        assertEquals(1, WorkoutReadTrigger.flagOf(WORKOUT_WAITING_LATER))
        assertNull(WorkoutReadTrigger.flagOf(frame("28 06 17")))
    }

    @Test fun aFlaggedWorkoutIsReadBeforeTheLifeLogStartAndTheReadNeedsOneAttempt() {
        val (watch, lines) = run(WORKOUT_WAITING)
        assertEquals("workouts read", watch.events.first())
        assertTrue(watch.events.toString(), watch.events.none { it == "START (workout pending)" })
        assertTrue(lines.toString(), lines.none { it.contains("LifeLog attempt 1 of") })
        assertTrue(lines.toString(), lines.any { it.contains("0x28 index 6 is 1, the waiting workouts are read first") })
    }

    /** A watch in a measurement or exercise screen (b8 bit 04): no workouts, no START, the read is for when it frees. */
    @Test fun aMeasuringWatchGetsNoStart() {
        val (watch, lines) = run(frame("28 06 17 00 00 FA 00 01 04 00"))
        assertTrue(watch.events.toString(), watch.events.none { it.startsWith("START") || it == "workouts read" })
        assertTrue(lines.toString(), lines.any { it.contains("LifeLog read ended before START: the watch is in a measurement or exercise screen") })
    }

    /** Known busy before the read (its last 0x28): not even the setup's reads go out. */
    @Test fun aWatchKnownBusyIsNotAskedAtAll() {
        WatchQuiet.busy = { true }
        try {
            val (watch, lines) = run(NO_WORKOUT)
            assertTrue(watch.events.toString(), watch.events.none { it.startsWith("START") })
            assertTrue(lines.toString(), lines.any { it.contains("LifeLog read not started: the watch is in a measurement or exercise screen") })
        } finally {
            WatchQuiet.busy = { false }
        }
    }

    @Test fun withoutTheFlagNoWorkoutReadRunsBeforeTheLifeLog() {
        val (watch, _) = run(NO_WORKOUT)
        assertTrue(watch.events.toString(), watch.events.none { it == "workouts read" })
    }

    @Test fun aFailingWorkoutReadIsLoggedAndTheLifeLogGoesOn() = runBlocking {
        val watch = WorkoutHoldingWatch(WORKOUT_WAITING)
        WatchLink.queue = WatchQueue(transport = watch, readTimeoutMs = 2_000)
        H5600HealthIO.workoutsFirst = {
            watch.workoutsPending = false
            error("no answer")
        }
        H5600HealthIO.request(peek = true)
        val lines = TestLog.recentEvents()
        assertTrue(lines.toString(), lines.any { it.contains("Workout read before the LifeLog failed") })
        assertTrue(lines.toString(), lines.any { it.contains("LifeLog read goes on after the workouts") })
        assertTrue(watch.events.toString(), watch.events.contains("START"))
    }

    /** The button while a LifeLog read holds the link: before, it waited without a line; now every step is in the log. */
    @Test fun aWorkoutReadLogsTheWaitItsStepsAndWhyItStopped() = runBlocking {
        val savedSink = H5600WorkoutIO.sink
        val savedLink = H5600WorkoutIO.link
        try {
            H5600WorkoutIO.sink = { true }
            H5600WorkoutIO.link = object : WorkoutLink {
                override fun drsp(data: ByteArray) {}
                override fun bulk(data: ByteArray) {}
            }
            val release = holdTheLink()
            val read = async(Dispatchers.IO) { H5600WorkoutIO.download() }
            delay(300)
            release.complete(Unit)
            val result = read.await()
            val lines = TestLog.recentEvents().filter { it.contains("Workout read") }
            assertTrue(lines.toString(), result?.error.orEmpty().contains("did not answer the start"))
            for (want in listOf("Workout read asked", "Workout read waits", "Workout read starts", "session 1C requested", "Workout read stopped: the watch did not answer the start")) {
                assertTrue("$want in $lines", lines.any { it.contains(want) })
            }
        } finally {
            H5600WorkoutIO.sink = savedSink
            H5600WorkoutIO.link = savedLink
        }
    }
}
