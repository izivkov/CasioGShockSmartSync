package org.avmedia.gshockapi.io

import kotlinx.coroutines.sync.Mutex
import org.avmedia.gshockapi.casio.ConnectionKeepAlive

/**
 * Several watches connected at once: at most one long transfer (LifeLog, workouts, tide) runs over all links, so two
 * transfers never share the phone's radio. Commands and notification texts are never held by it: they are not
 * transfers, and each link has its own queue. Off ([active] false, one watch): every transfer starts as before.
 */
object TransferGate {
    /** Whether the gate holds transfers back now: the connection says so while a second watch has a link. */
    @Volatile var active: () -> Boolean = { false }

    private val mutex = Mutex()

    @Volatile private var holder: String? = null

    /** What runs now ("LifeLog of AA:BB:..."), null when none; for the log and the state. */
    fun holder(): String? = holder

    /** Runs [block] as the one transfer over all links; waits (logged once) while another watch's transfer runs. */
    suspend fun <T> run(what: String, block: suspend () -> T): T {
        if (!mutex.tryLock()) {
            ConnectionKeepAlive.log("Transfer gate: $what waits for ${holder ?: "another watch's transfer"}")
            mutex.lock()
            ConnectionKeepAlive.log("Transfer gate: $what starts")
        }
        holder = what
        try {
            return block()
        } finally {
            holder = null
            mutex.unlock()
        }
    }
}
