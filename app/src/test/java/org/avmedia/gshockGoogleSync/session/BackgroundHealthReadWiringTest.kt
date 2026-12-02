package org.avmedia.gshockGoogleSync.session

import android.bluetooth.BluetoothDevice
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.avmedia.gshockGoogleSync.AppScreen
import org.avmedia.gshockGoogleSync.AppScreenState
import org.avmedia.gshockGoogleSync.di.GShockRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The background read of the DW-H5600's health data stays off the screen: the app stays on the pre-connection screen, the
 * watch is not remembered as the last connected one, and the Health screen never starts a transfer.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BackgroundHealthReadWiringTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val watch = mockk<BluetoothDevice> { every { address } returns "AA:BB:CC:DD:EE:03" }

    @Before fun setUp() = Dispatchers.setMain(dispatcher)

    @After fun tearDown() = Dispatchers.resetMain()

    private fun screen(state: SessionState, inForeground: Boolean = true) =
        AppScreenState.navigationFor(state, appInForeground = inForeground).screen

    private fun ready(cause: ConnectionCause) = SessionState(phase = SessionPhase.Ready(EntryReason.NORMAL), cause = cause)

    private fun src(path: String) = File("src/main/java/org/avmedia/gshockGoogleSync/$path").readText()

    @Test fun aBackgroundReadStaysOnThePreConnectionScreen() {
        assertEquals(AppScreen.PRE_CONNECTION, screen(ready(ConnectionCause.BACKGROUND_READ)))
        assertEquals(AppScreen.PRE_CONNECTION, screen(ready(ConnectionCause.BACKGROUND_READ), inForeground = false))
        assertEquals(AppScreen.MAIN_NAVIGATION, screen(ready(ConnectionCause.USER)))
    }

    @Test fun aBackgroundReadNeverOpensTheWatchScreens() {
        assertFalse(OpenOnConnect.shouldOpen(ready(ConnectionCause.BACKGROUND_READ), inFront = true, onFirstPage = true, waitingFor = null))
        assertTrue(OpenOnConnect.shouldOpen(ready(ConnectionCause.USER), inFront = true, onFirstPage = true, waitingFor = null))
    }

    @Test fun whenThePersonAllowsTheConnectionTheSessionBecomesTheirs() {
        val manager = SessionManager(mockk<GShockRepository>(relaxed = true))
        val session = manager.onConnecting(watch)
        session.setReady(button = ConnectionButton.ALWAYS_CONNECTED, cause = ConnectionCause.BACKGROUND_READ)
        assertEquals(AppScreen.PRE_CONNECTION, screen(manager.sessionState.value))

        session.promoteToUser()

        assertEquals(ConnectionCause.USER, manager.sessionState.value.cause)
        assertEquals(AppScreen.MAIN_NAVIGATION, screen(manager.sessionState.value))
    }

    @Test fun aSessionThatIsNotReadyIsNotPromoted() {
        val manager = SessionManager(mockk<GShockRepository>(relaxed = true))
        val session = manager.onConnecting(watch)
        session.promoteToUser()
        assertTrue(manager.sessionState.value.phase is SessionPhase.Connecting)
    }

    @Test fun anAdvertisingWatchWithItsSwitchOffConnectsOnlyForABackgroundRead() {
        val coordinator = src("pairing/CompanionDeviceCoordinator.kt")
        val branch = coordinator.substringAfter("!org.avmedia.gshockGoogleSync.session.AlwaysConnectedAllow.isEnabled(normalizedAddress)")
            .substringBefore("} else {\n")
        assertTrue("backgroundHealthRead.mayStart(normalizedAddress, name)" in branch)
        assertTrue("connectWithRetries(normalizedAddress, background = true)" in branch)
    }

    @Test fun theBackgroundReadLeavesNoTraceOfALastConnectedWatch() {
        val coordinator = src("pairing/CompanionDeviceCoordinator.kt")
        val connected = coordinator.substringAfter("repository.waitForConnection(normalizedAddress)")
        assertTrue(connected.indexOf("readAndDisconnect(normalizedAddress)") in 0 until connected.indexOf("\"LastDeviceName\""))
        val vm = src("ui/others/PreConnectionViewModel.kt")
        assertEquals(2, Regex("!org\\.avmedia\\.gshockGoogleSync\\.session\\.BackgroundConnection\\.active").findAll(vm).count())
        assertTrue("BackgroundConnection.active" in src("AppScreenState.kt"))
        assertTrue("visible = state.showConnectionSpinner" in src("AppNavigationHost.kt"))
    }

    @Test fun theHealthScreenNeverReadsTheDwH5600() {
        val vm = src("ui/health/HealthViewModel.kt")
        val opened = vm.substringAfter("private fun onOpened()").substringBefore("private fun showSessionData")
        val h5600 = opened.substringAfter("if (isDwH5600()) {").substringBefore("}\n")
        assertFalse("tryStart" in h5600 || "requestStepRefresh" in h5600)
        assertTrue("return" in opened.substringAfter("if (isDwH5600()) {").substringBefore("StepSession"))
        val refresh = vm.substringAfter("private fun requestStepRefresh").substringBefore("_state.update { it.copy(updating = true) }")
        assertTrue("if (isDwH5600())" in refresh && "return" in refresh)
        val fetch = vm.substringAfter("private suspend fun fetchStepCounter").substringBefore("private suspend fun readSteps")
        assertFalse("getStepCount" in fetch)
    }
}
