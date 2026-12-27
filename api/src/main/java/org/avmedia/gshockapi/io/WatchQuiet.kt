package org.avmedia.gshockapi.io

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * A watch in a measurement or exercise screen (its `0x28` has b8 bit 04 set, [WatchCondition.NO_CHANGE]) is left
 * alone: traffic on the link then disturbed its measurement (the watch showed ERROR during a breathing exercise's
 * preparation while the app read it). The link's owner says which watch is busy ([busy], by the link's key, its
 * address); while so, a settings read of any code but `0x28` is not sent ([LinkRawSettings.read]) and a LifeLog read
 * ends before START ([H5600LifeLogReader]). Work the person asked for, or a ringing wake-up alarm, runs inside
 * [Through] and is sent anyway.
 */
object WatchQuiet {
    /** Whether the watch of the link with key [address] is in a measurement or exercise screen now; set by the app. */
    @Volatile var busy: (address: String) -> Boolean = { false }

    /**
     * Whether the connection setup of [address] holds its writes for a clear `0x28` ([org.avmedia.gshockapi.casio.ConnectionSetup]):
     * [busy], or busy in another way the app knows (a LifeLog poll answered busy, reason 4). Set by the app.
     */
    @Volatile var setupHeld: (address: String) -> Boolean = { busy(it) }

    /**
     * The verdict on an `0x28` [frame] of [address] received at [at] (a LifeLog read's own): whether the watch is busy
     * now. The app's, so its safety net (a bit that stays set too long is let go) counts, and a frame older than one it
     * already has does not undo it; without the app the bit itself.
     */
    @Volatile var verdict: (address: String, frame: ByteArray?, at: Long) -> Boolean = { _, f, _ -> WatchCondition.noChange(f) == true }

    /**
     * The clock of the times an `0x28` came ([verdict]'s `at`, [WatchDataTap.Read.at]): monotonic milliseconds, so a
     * step of the phone's clock changes no order. The app may set its own and must compare with the same one.
     */
    @Volatile var clock: () -> Long = { System.nanoTime() / 1_000_000 }

    /** [clock] now. */
    fun now(): Long = runCatching(clock).getOrElse { System.nanoTime() / 1_000_000 }

    /** Work of [address] left out while busy ([LIFELOG], [WORKOUTS]): the app runs it when the watch is free. */
    @Volatile var left: (address: String, what: String) -> Unit = { _, _ -> }

    const val LIFELOG = "the LifeLog read"
    const val WORKOUTS = "the workout read"

    /** The words of a read or transfer left out while the watch is busy. */
    const val BUSY = "the watch is in a measurement or exercise screen (0x28 b8 bit 04)"

    /** Work that goes to a busy watch anyway, and why (the person's tap, a ringing wake-up alarm). */
    class Through(val why: String) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Through>
    }

    /** Whether a read of [code] of the watch [address] waits now: busy, not `0x28`, not [through]. Pure. */
    fun holds(address: String, code: Int, through: Through?): Boolean =
        code != WatchCondition.CODE && through == null && runCatching { busy(address) }.getOrDefault(false)

    /** [holds] for the running coroutine. */
    suspend fun holdsNow(address: String, code: Int): Boolean = holds(address, code, coroutineContext[Through])

    /** [verdict] safely: an app hook that fails counts as not busy. */
    fun busyAfter(address: String, frame: ByteArray?, at: Long = now()): Boolean =
        runCatching { verdict(address, frame, at) }.getOrDefault(false)

    /** [left] safely. */
    fun leftOut(address: String, what: String) { runCatching { left(address, what) } }

    /** The connection setup of each link, by its key: [holdEnded] reaches it. Weak, so a closed link is not kept. */
    private val setups = java.util.concurrent.ConcurrentHashMap<String, java.lang.ref.WeakReference<org.avmedia.gshockapi.casio.ConnectionSetup>>()

    /** The link of [address] has [setup] (a later link of the same key takes its place). */
    internal fun register(address: String, setup: org.avmedia.gshockapi.casio.ConnectionSetup) {
        setups.values.removeIf { it.get() == null }
        setups[address.uppercase()] = java.lang.ref.WeakReference(setup)
    }

    /**
     * The app ended its hold of the watch [address] (a clear `0x28`, or its safety net let the bit go): a connection
     * setup held for it starts now ([org.avmedia.gshockapi.casio.ConnectionSetup.onHoldEnded]).
     */
    fun holdEnded(address: String) {
        runCatching { setups[address.uppercase()]?.get()?.onHoldEnded() }
    }

    /** Whether the running coroutine goes through a busy watch ([Through]). */
    suspend fun through(): Boolean = coroutineContext[Through] != null
}
