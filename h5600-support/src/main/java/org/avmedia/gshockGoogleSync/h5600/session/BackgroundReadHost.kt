package org.avmedia.gshockGoogleSync.h5600.session

import kotlinx.coroutines.flow.Flow
import org.avmedia.gshockapi.model.StepCounterData

/**
 * What the background read of a DW-H5600 needs from the app: the watch session, the library read, the person's switches and
 * the log. The app implements it (session manager, repository, stores); the module never sees those classes.
 */
interface BackgroundReadHost {
    /** True while the app has a watch session that has not closed. */
    val sessionActive: Boolean

    /** The addresses whose switch in the watch list is on (the person allows the connection). */
    val switchedOn: Flow<Set<String>>

    /** Waits until the connected watch is ready; false when it is not ready within [timeoutMs]. */
    suspend fun awaitReady(timeoutMs: Long): Boolean

    /** The LifeLog transfer of the connected watch. Slow: it may take minutes. */
    suspend fun readLifeLog(): StepCounterData

    /** The person allowed the connection while the read ran: the session is theirs now, the watch stays connected. */
    fun handOverToUser()

    suspend fun disconnect()

    /** A LifeLog of the watch at [address] is stored. */
    fun hasStoredRead(address: String): Boolean

    /** The first background read of the watch at [address] was attempted (it is not retried on every advertisement). */
    fun firstAttemptMade(address: String): Boolean

    fun markFirstAttempt(address: String)

    fun isSwitchOn(address: String): Boolean

    fun info(message: String)

    fun failure(message: String, error: Throwable? = null)
}
