package org.avmedia.gshockGoogleSync

import org.avmedia.gshockGoogleSync.session.BackgroundConnection
import org.avmedia.gshockGoogleSync.session.ConnectionCause
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.avmedia.gshockGoogleSync.utils.AppForeground
import org.avmedia.gshockGoogleSync.session.EntryReason
import org.avmedia.gshockGoogleSync.session.SessionManager
import org.avmedia.gshockGoogleSync.session.SessionPhase
import org.avmedia.gshockGoogleSync.session.SessionState
import org.avmedia.gshockGoogleSync.plugins.PluginScreenState
import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import org.avmedia.gshockGoogleSync.session.OpenOnConnect
import org.avmedia.gshockGoogleSync.session.WatchList
import javax.inject.Inject
import javax.inject.Singleton

enum class AppScreen {
    INITIAL,
    PRE_CONNECTION,
    CONTENT_SELECTOR,
    MAIN_NAVIGATION,
    RUN_ACTIONS,
    ERROR,

    /** The Home Assistant screen: shown whatever the watch connection does. */
    PLUGIN,

    /** The watch list opened from the connected screens: shown whatever the watch connection does, until left. */
    WATCH_LIST
}

data class AppNavigationState(
    val screen: AppScreen = AppScreen.INITIAL,
    val errorMessage: String? = null,
    val showConnectionSpinner: Boolean = false
)

/**
 * The screen to show, derived entirely from the watch [SessionState]. Nothing navigates imperatively:
 * the Session decides where the app is, and this maps it to a screen.
 */
@Singleton
class AppScreenState @Inject constructor(
    sessionManager: SessionManager,
    pluginScreenState: PluginScreenState,
    @ApplicationContext appContext: Context
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val state: StateFlow<AppNavigationState> =
        combine(
            sessionManager.sessionState, pluginScreenState.open, AppForeground.inFront, WatchList.open
        ) { session, plugin, inFront, listOpen ->
            navigationFor(session, plugin != null, inFront, listOpen)
        }
            .distinctUntilChanged()
            .stateIn(
                scope,
                SharingStarted.Eagerly,
                navigationFor(
                    sessionManager.sessionState.value, pluginScreenState.open.value != null, AppForeground.inFront.value,
                    WatchList.open.value
                )
            )

    init {
        // An always-connected watch that connects, or is connected, while the app is in front on the first
        // page opens the main screen when its "Open when the watch connects" switch is on, or when the
        // person tapped its name. Otherwise the app stays where it is (sync and HA run unchanged).
        scope.launch {
            combine(
                sessionManager.sessionState, AppForeground.inFront, pluginScreenState.open, OpenOnConnect.waiting,
                WatchList.open
            ) { session, inFront, plugin, waiting, listOpen ->
                OpenOnConnect.shouldOpen(session, inFront, plugin == null && !listOpen, waiting)
            }.collect { latch ->
                if (latch) sessionManager.activeSession?.let {
                    OpenOnConnect.consumed(it.state.value.watch.address)
                    it.enterMainNavigation()
                }
            }
        }
    }

    init {
        scope.launch {
            combine(sessionManager.sessionState, OpenOnConnect.waiting) { session, waiting -> session to waiting }
                .collect { (session, waiting) ->
                    val phase = session.phase
                    if (phase is SessionPhase.Ready && phase.entryReason != EntryReason.BACKGROUND &&
                        OpenOnConnect.sameAddress(waiting, session.watch.address)
                    ) OpenOnConnect.consumed(session.watch.address)
                }
        }
    }

    companion object {
        internal fun navigationFor(
            session: SessionState,
            pluginOpen: Boolean = false,
            appInForeground: Boolean = false,
            watchListOpen: Boolean = false
        ): AppNavigationState =
            if (watchListOpen) AppNavigationState(AppScreen.WATCH_LIST)
            else if (pluginOpen) AppNavigationState(AppScreen.PLUGIN)
            else when (val phase = session.phase) {
                SessionPhase.Disconnected -> AppNavigationState(AppScreen.INITIAL)

                // The pre-connection screen shows the connection progress.
                SessionPhase.Connecting -> AppNavigationState(
                    screen = if (BackgroundConnection.active) AppScreen.INITIAL else AppScreen.PRE_CONNECTION,
                    showConnectionSpinner = !BackgroundConnection.active
                )

                is SessionPhase.Ready -> AppNavigationState(
                    when {
                        // A background read of the health data stays off the screen: the app stays where it is.
                        session.cause == ConnectionCause.BACKGROUND_READ -> AppScreen.PRE_CONNECTION
                        session.isRunningActions -> AppScreen.RUN_ACTIONS
                        else -> when (phase.entryReason) {
                            EntryReason.NORMAL, EntryReason.BACKGROUND -> AppScreen.MAIN_NAVIGATION
                            EntryReason.CONTENT_SELECTOR -> AppScreen.CONTENT_SELECTOR
                            EntryReason.RUN_ACTIONS -> AppScreen.RUN_ACTIONS
                        }
                    }
                )

                // A connection that ended returns to the pre-connection screen.
                is SessionPhase.Closed -> AppNavigationState(
                    screen = AppScreen.PRE_CONNECTION,
                    errorMessage = phase.reason.takeIf { phase.isError && it.isNotBlank() }
                )
            }
    }
}