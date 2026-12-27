package org.avmedia.gshockapi.casio

import org.avmedia.gshockapi.protocols.H5600Protocol
import org.avmedia.gshockapi.log.TestLog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private class FakeWriter : WatchWriter {
    val all = ArrayList<List<Int>>()
    val requests = ArrayList<Int>()
    val linkLoss = ArrayList<Int>()

    /** Every read and write in order: "r 28", "w 25 18 18 17 20 01 01" (and "time" from the test's time writer). */
    val events = ArrayList<String>()
    override fun writeAllFeatures(bytes: ByteArray) {
        all += bytes.map { it.toInt() and 0xFF }
        events += "w " + bytes.joinToString(" ") { "%02X".format(it) }
    }
    override fun request(code: Int) {
        requests += code
        events += "r %02X".format(code)
    }
    override fun writeLinkLoss(level: Int) { linkLoss += level }
}

class ConnectionKeepAliveTest {
    init { TestLog.install() }

    private val fake = FakeWriter()

    @Before fun install() {
        singleKeepAlive.writer = fake
        singleKeepAlive.clock = { 1_700_000_000_000L }
        TestLog.clear()
        singleSetup.busy = { false }
        // The time step (read 1D, DST, 09) as one event; its end runs the setup's next step, as the link's writer does.
        singleSetup.timeWriter = { then ->
            timeWrites++
            fake.events += "time"
            then()
        }
    }

    private var timeWrites = 0

    @After fun restore() {
        singleKeepAlive.writer = singleKeepAlive.linkWriter
        singleKeepAlive.clock = System::currentTimeMillis
        singleSetup.busy = { org.avmedia.gshockapi.io.H5600HealthIO.isActive }
    }

    private fun receive(data: String) = MessageDispatcher.onReceived(data, H5600Protocol)

    /** A `0x10` answer, then the link's first `0x28` read answered clear ([answerFirst28]). */
    private fun kind(data: String) {
        receive(data)
        answerFirst28()
    }

    /**
     * The setup reads `0x28` before any write of its own; a clear answer starts it. That first read is checked here and
     * taken out of [FakeWriter.requests] and [FakeWriter.events], so each test sees the setup's steps as before.
     */
    private fun answerFirst28() {
        if (!(singleSetup.isHeld() && singleSetup.isRunning())) return
        assertEquals(0x28, fake.requests.removeAt(fake.requests.size - 1))
        assertEquals("r 28", fake.events.removeAt(fake.events.size - 1))
        receive("0x28 06 17 00 00 FA 00 00 00 00")
    }

    @Test fun aConnectionCheckGetsExactlyOneAnswer() {
        receive("0x49 00")
        assertEquals(listOf(listOf(0x49, 0x01)), fake.all)
        assertTrue(fake.linkLoss.isEmpty())
    }

    @Test fun eachCheckIsAnsweredOnceAndLoggedWithATime() {
        receive("49 00")
        receive("49 00")
        assertEquals(2, fake.all.size)
        val log = TestLog.recentEvents()
        assertEquals(2, log.size)
        assertTrue(log[0], log[0].startsWith("2023-11-14 ") && log[0].endsWith("49 00 received, 49 01 written"))
    }

    @Test fun anotherCheckValueIsNotAnswered() {
        receive("0x49 05")
        assertTrue(fake.all.isEmpty())
        assertEquals(1, TestLog.recentEvents().size)
    }

    @Test fun setupValueTwoWritesLinkLossLevelOne() {
        receive("0x47 02")
        assertEquals(listOf(1), fake.linkLoss)
        assertTrue(fake.all.isEmpty())
    }

    @Test fun setupValueOneIsOnlyLogged() {
        receive("0x47 01")
        assertTrue(fake.linkLoss.isEmpty() && fake.all.isEmpty())
        assertTrue(TestLog.recentEvents().single().endsWith("47 01 received: the watch's setup is done"))
    }

    @Test fun reconnectKindTenRunsTheWholeSetup() {
        singleSetup.reset()
        kind("0x10 00 00 00 00 00 00 00 0A 00")
        assertEquals(listOf(0x11), fake.requests)
        receive("0x11 01 02 03 04 0F 06 07 08 09 0A 0B 0C")
        assertEquals(listOf(0x11, 0x01, 0x02, 0x03, 0x04, 0x0B, 0x06, 0x07, 0x08, 0x09, 0x0A, 0x0B, 0x0C), fake.all[0])
        assertEquals(listOf(0x11, 0x3B), fake.requests)
        receive("0x3B 01 02 03")
        assertEquals(listOf(0x3B, 0x01, 0x02, 0x03), fake.all[1])
        assertEquals(listOf(0x11, 0x3B, 0x3A), fake.requests)
        receive("0x3A 00 01 02 03 04 05 06 07 08 09 10 11")
        assertEquals(listOf(0x3A, 0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0xDC, 0x05, 0x09, 0x10, 0x11), fake.all[2])
        finishWithName()
    }

    private fun finishWithName() {
        assertEquals(0x23, fake.requests.last())
        receive("0x23 41 42 43")
        assertTrue(fake.all.contains(listOf(0x23, 0x41, 0x42, 0x43)))
        assertEquals(0x28, fake.requests.last())
        assertEquals("the time write runs on every connection", 1, timeWrites)
    }

    /**
     * Kind 10 (the link right after pairing): the watch's own app reads 0x26 and 0x28, then writes the leap seconds
     * (0x25), the time step (read 0x1D, DST, 0x09) and reads 0x28 again. Without it the watch sent no 47 01 and ended the
     * link after about 45 s.
     */
    @Test fun kindTenEndsWithTheLeapSecondsTheTimeAndAnother28() {
        singleSetup.reset()
        kind("0x10 00 00 00 00 00 00 00 0A 00")
        receive("0x11 01 02 03 04 0F 06 07 08 09 0A 0B 0C")
        receive("0x3B 01 02 03")
        receive("0x3A 00 01 02 03 04 05 06 07 08 09 10 11")
        fake.events.clear()
        receive("0x23 41 42 43")
        assertEquals(listOf("w 23 41 42 43", "r 26", "r 28", "w 25 18 18 17 20 01 01", "time", "r 28"), fake.events)
        val log = TestLog.recentEvents()
        assertTrue(log.toString(), log.any { it.endsWith("0x25 leap seconds written: 25 18 18 17 20 01 01") })
        assertTrue(log.toString(), log.any { it.endsWith("0x28 watch condition requested after the time write") })
    }

    /** The connect press (kind 1): no 0x26, the same time step in the same order. */
    @Test fun kindOneEndsWithTheSameTimeStep() {
        singleSetup.reset()
        kind("0x10 00 00 00 00 00 00 00 01 00")
        receive("0x11 01 02 03 04 04 06 07 08")
        fake.events.clear()
        receive("0x23 41 42 43")
        assertEquals(listOf("w 23 41 42 43", "r 28", "w 25 18 18 17 20 01 01", "time", "r 28"), fake.events)
    }

    /** The watch asks for the time (39 02, the daily update): leap seconds, the time step, then 0x28, like the watch's own app. */
    @Test fun thirtyNineTwoWritesTheLeapSecondsBeforeTheTimeAndReads28After() {
        kindFourteenUpTo39()
        receive("0x28 00 00 00 00 00 00 00 00 00")
        receive("0x39 00")
        fake.events.clear()
        receive("0x39 02")
        assertEquals(listOf("w 25 18 18 17 20 01 01", "time", "r 28"), fake.events)
        assertTrue(TestLog.recentEvents().none { it.contains("leap-second write") && it.contains("skipped") })
    }

    /** The app hears whether the watch asked by itself on a set up link, or in the setup's own read. */
    @Test fun thirtyNineTwoSaysWhetherItCameByItself() {
        val live = mutableListOf<Boolean>()
        singleSetup.timeWhenAsked = { live += it; true }
        try {
            kindFourteenUpTo39()
            receive("0x28 00 00 00 00 00 00 00 00 00")
            receive("0x39 02")
            receive("0x39 02")
            assertEquals(listOf(false, true), live)
        } finally { singleSetup.timeWhenAsked = { true } }
    }

    private fun kindFourteenUpTo39() {
        singleSetup.reset()
        kind("0x10 00 00 00 00 00 00 00 0E 00")
        assertEquals(listOf(0x23), fake.requests)
        receive("0x23 41 42 43")
        assertEquals(listOf(0x23, 0x41, 0x42, 0x43), fake.all.single())
        assertEquals(listOf(0x23, 0x26, 0x28, 0x20, 0x28, 0x39), fake.requests)
    }

    @Test fun kindFourteenNeverWrites0x11Or3A3B() {
        kindFourteenUpTo39()
        assertTrue(fake.requests.none { it == 0x11 || it == 0x3A || it == 0x3B })
        receive("0x11 01 02 03 04 04 06 07 08") // a stray answer is not echoed either
        assertEquals(1, fake.all.size)
    }

    @Test fun thirtyNineZeroAllowedAnswersThreeAndWaitsForTwo() {
        kindFourteenUpTo39()
        receive("0x28 00 00 00 00 00 00 00 00 00") // bit 2 of index 7 clear
        receive("0x39 00")
        assertEquals(listOf(0x39, 0x03), fake.all.last())
        assertEquals(0, timeWrites)
        receive("0x39 02")
        assertEquals(1, timeWrites)
    }

    @Test fun thirtyNineZeroNotPermittedAnswersFive() {
        kindFourteenUpTo39()
        receive("0x28 00 00 00 00 00 00 00 04 00")
        receive("0x39 00")
        assertEquals(listOf(0x39, 0x05), fake.all.last())
        assertEquals(0, timeWrites)
    }

    @Test fun thirtyNineFourIsAnsweredWithFourAndNoTimeWrite() {
        kindFourteenUpTo39()
        receive("0x39 04")
        assertEquals(listOf(0x39, 0x04), fake.all.last())
        assertEquals(0, timeWrites)
    }

    @Test fun thirtyNineFiveFromTheWatchIsOnlyLogged() {
        kindFourteenUpTo39()
        val before = fake.all.size
        receive("0x39 05")
        assertEquals(before, fake.all.size)
        assertTrue(TestLog.recentEvents().last().endsWith("39 05: the watch aborted (ignored)"))
    }

    @Test fun otherKindsSkipThe3AAnd3BSteps() {
        singleSetup.reset()
        kind("0x10 00 00 00 00 00 00 00 01 00")
        receive("0x11 01 02 03 04 04 06 07 08")
        assertEquals(1, fake.all.size)
        assertEquals(listOf(0x11, 0x23), fake.requests)
        assertEquals(0x00, fake.all[0][5])
    }

    @Test fun noSetupRunsWhileATransferIsActiveOrAfterItIsDone() {
        singleSetup.reset()
        singleSetup.busy = { true }
        kind("0x10 00 00 00 00 00 00 00 0A 00")
        assertTrue(fake.requests.isEmpty())
        singleSetup.busy = { false }
        singleSetup.reset()
        kind("0x10 00 00 00 00 00 00 00 01 00")
        receive("0x11 01 02 03 04 04 06 07 08")
        receive("0x23 41")
        receive("0x11 01 02 03 04 04 06 07 08")
        // 0x11, the name and the leap seconds (0x25) of the time step.
        assertEquals("a finished setup does not answer a second 0x11", 3, fake.all.size)
    }

    @Test fun aReconnectWithoutConnectStartsTheSetupAgain() {
        kindFourteenUpTo39()
        receive("0x39 04")
        val before = fake.requests.size
        kind("0x10 00 00 00 00 00 00 00 0E 00") // same link, setup done: skipped and logged
        assertEquals(before, fake.requests.size)
        assertTrue(TestLog.recentEvents().last().contains("setup skipped"))
        singleSetup.onLinkLost() // the watch drops the link and reconnects by itself, no connect() call
        kind("0x10 00 00 00 00 00 00 00 0E 00")
        assertEquals(0x23, fake.requests.last())
        receive("0x23 41 42 43")
        receive("0x39 04")
        assertEquals(listOf(0x39, 0x04), fake.all.last())
    }

    @Test fun aKindAnswerDuringATransferIsDeferredAndRunsWhenItEnds() {
        singleSetup.reset()
        singleSetup.busy = { true }
        kind("0x10 00 00 00 00 00 00 00 0E 00")
        assertTrue(fake.requests.isEmpty())
        assertTrue(TestLog.recentEvents().last().contains("setup deferred"))
        singleSetup.busy = { false }
        singleSetup.onTransferEnded(); answerFirst28()
        assertEquals(listOf(0x23), fake.requests)
        singleSetup.onTransferEnded(); answerFirst28() // nothing left to run
        assertEquals(listOf(0x23), fake.requests)
    }

    @Test fun aLostLinkDropsADeferredSetup() {
        singleSetup.reset()
        singleSetup.busy = { true }
        kind("0x10 00 00 00 00 00 00 00 0E 00")
        singleSetup.onLinkLost()
        singleSetup.busy = { false }
        singleSetup.onTransferEnded(); answerFirst28()
        assertTrue(fake.requests.isEmpty())
    }

    @Test fun aTimeRequestDuringATransferIsAnsweredWhenItEnds() {
        kindFourteenUpTo39()
        receive("0x28 00 00 00 00 00 00 00 00 00")
        receive("0x39 04")
        val before = fake.all.size
        singleSetup.busy = { true }
        receive("0x39 04")
        receive("0x39 00") // the last value is the one answered
        assertEquals("nothing is written during the transfer", before, fake.all.size)
        assertTrue(TestLog.recentEvents().last().endsWith("39 00 received during a transfer: answered when it ends"))
        singleSetup.onTransferEnded(); answerFirst28() // an attempt ended, the next transfer already runs: still held
        assertEquals(before, fake.all.size)
        singleSetup.busy = { false }
        singleSetup.onTransferEnded(); answerFirst28()
        assertEquals(listOf(0x39, 0x03), fake.all.last())
        assertEquals(before + 1, fake.all.size)
        singleSetup.onTransferEnded(); answerFirst28() // answered once
        assertEquals(before + 1, fake.all.size)
        receive("0x39 02")
        assertEquals(1, timeWrites)
    }

    @Test fun aLostLinkDropsAHeldTimeRequest() {
        kindFourteenUpTo39()
        receive("0x39 04")
        val before = fake.all.size
        singleSetup.busy = { true }
        receive("0x39 00")
        singleSetup.onLinkLost()
        singleSetup.busy = { false }
        singleSetup.onTransferEnded(); answerFirst28()
        assertEquals(before, fake.all.size)
    }

    @Test fun aDeferredSetupReadsTheTimeValueItselfSoAHeldOneIsNotAnsweredTwice() {
        singleSetup.reset()
        singleSetup.busy = { true }
        kind("0x10 00 00 00 00 00 00 00 0E 00")
        receive("0x39 00") // before the setup ran: not ours to answer yet
        singleSetup.busy = { false }
        singleSetup.onTransferEnded(); answerFirst28()
        assertEquals(listOf(0x23), fake.requests)
        assertTrue(fake.all.isEmpty())
    }
}
