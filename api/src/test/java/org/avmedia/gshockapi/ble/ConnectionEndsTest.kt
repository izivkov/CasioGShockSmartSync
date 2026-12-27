package org.avmedia.gshockapi.ble

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * After the watch ends a link, every attempt to connect it again was ended by the late end of the attempt before it
 * (released by the app, its end still reported), six times in four seconds: only the end of the attempt now running
 * ends that attempt.
 */
class ConnectionEndsTest {
    @Test fun anAttemptThatFailsEndsItself() {
        val ends = ConnectionEnds()
        ends.connecting()
        assertEquals(ConnectionEnds.End(reportsDrop = true, endsAttempt = true), ends.disconnected())
        assertEquals(true, ends.failedEndsAttempt())
    }

    @Test fun theLateEndOfAnAttemptTheAppLetGoIsNotReported() {
        val ends = ConnectionEnds()
        ends.connecting()
        ends.released()
        assertEquals(ConnectionEnds.End(reportsDrop = false, endsAttempt = false), ends.disconnected())
        assertEquals(false, ends.failedEndsAttempt())
    }

    @Test fun theEndOfALinkThatWasUpIsADropNotTheEndOfTheNextAttempt() {
        val ends = ConnectionEnds()
        ends.connecting()
        ends.ready()
        // The watch ended the link; its end reaches the manager after the next attempt was asked on it.
        assertEquals(ConnectionEnds.End(reportsDrop = true, endsAttempt = false), ends.disconnected())
        ends.connecting()
        assertEquals(ConnectionEnds.End(reportsDrop = true, endsAttempt = true), ends.disconnected())
    }

    @Test fun aLinkThatWasUpIsADropEvenAfterRelease() {
        val ends = ConnectionEnds()
        ends.connecting()
        ends.ready()
        ends.released()
        assertEquals(ConnectionEnds.End(reportsDrop = true, endsAttempt = false), ends.disconnected())
    }
}
