package org.avmedia.gshockGoogleSync.session

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.avmedia.gshockGoogleSync.h5600.H5600Session

/**
 * Tells [H5600Session] when a connection ends, so that a LifeLog transfer of an earlier connection cannot store its result or
 * release the transfer flag in a later one. A connection ends when its session closes (a link drop, the person letting go) or
 * when a new session replaces it. The session manager is the one source of both.
 */
object H5600ConnectionGuard {
    @OptIn(ExperimentalCoroutinesApi::class)
    fun install(scope: CoroutineScope, sessionManager: SessionManager) {
        scope.launch {
            sessionManager.currentSession
                .flatMapLatest { session ->
                    if (session == null) flowOf(null)
                    else session.state.map { state -> session.id to (state.phase is SessionPhase.Closed) }
                }
                .distinctUntilChanged()
                .collect { H5600Session.connectionEnded() }
        }
    }
}
