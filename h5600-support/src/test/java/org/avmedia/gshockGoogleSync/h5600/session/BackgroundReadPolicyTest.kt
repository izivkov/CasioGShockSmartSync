package org.avmedia.gshockGoogleSync.h5600.session

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A background read of the DW-H5600's health data starts only when its switch is off, nothing is connected, and no watch has
 * connected (or tried to) for ten minutes: nothing for ten minutes means the app is not in use.
 */
class BackgroundReadPolicyTest {
    private class Store(override var lastMs: Long = 0L) : ActivityStore

    private val tenMinutes = BackgroundReadPolicy.QUIET_MS
    private var now = 100 * 60_000L
    private val store = Store()
    private val policy = BackgroundReadPolicy(store, { now })

    private fun due(
        h5600: Boolean = true,
        switchOn: Boolean = false,
        active: Boolean = false,
        busy: Boolean = false,
        initialReadPending: Boolean = false,
    ) = policy.mayStart(h5600, switchOn, active, busy, initialReadPending)

    @Test fun theQuietPeriodIsTenMinutes() {
        assertTrue(tenMinutes == 10 * 60_000L)
    }

    @Test fun aWatchThatWasNeverConnectedIsReadAtOnce() {
        assertTrue(due())
    }

    @Test fun itStartsAfterTenQuietMinutes() {
        store.lastMs = now - tenMinutes
        assertTrue(due())
    }

    @Test fun itDoesNotStartBeforeTenQuietMinutes() {
        store.lastMs = now - (tenMinutes - 1)
        assertFalse(due())
    }

    @Test fun anUninitializedWatchGetsItsFirstReadImmediately() {
        policy.touch()
        assertTrue(due(initialReadPending = true))
    }

    @Test fun anUninitializedFirstReadStillHonorsConnectionAndTransferGuards() {
        assertFalse(due(initialReadPending = true, active = true))
        assertFalse(due(initialReadPending = true, busy = true))
        assertFalse(due(initialReadPending = true, switchOn = true))
    }

    @Test fun anyConnectionStartsTheQuietPeriodAgain() {
        policy.touch() // a watch connected, or ended its connection
        assertFalse(due())
        now += tenMinutes - 1
        assertFalse(due())
        now += 1
        assertTrue(due())
    }

    @Test fun aReadIsDueEveryTenMinutesWhileTheWatchKeepsAdvertising() {
        assertTrue(due())
        policy.noteRead()
        now += 5 * 60_000L
        assertFalse(due())
        now += 5 * 60_000L
        assertTrue(due())
    }

    @Test fun neverWithTheSwitchOn() {
        assertFalse(due(switchOn = true))
    }

    @Test fun neverForAWatchThatIsNotAnH5600() {
        assertFalse(due(h5600 = false))
    }

    @Test fun neverWhileAWatchIsConnectedOrConnecting() {
        assertFalse(due(active = true))
    }

    @Test fun neverWhileATransferRuns() {
        assertFalse(due(busy = true))
    }

    @Test fun aClockSetBackDoesNotBlockTheRead() {
        store.lastMs = now + 3 * 60 * 60_000L
        assertTrue(due())
    }

    private fun BackgroundReadPolicy.noteRead() = touch()
}
