package org.avmedia.gshockGoogleSync.watch

import CachedIO
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.avmedia.gshockGoogleSync.di.GShockRepository
import org.avmedia.gshockGoogleSync.h5600.H5600Feature
import org.avmedia.gshockGoogleSync.plugins.Capabilities
import org.avmedia.gshockGoogleSync.ui.alarms.smartAlarmShown
import org.avmedia.gshockGoogleSync.ui.common.WatchFeatureManager
import org.avmedia.gshockGoogleSync.ui.health.HealthAction
import org.avmedia.gshockGoogleSync.ui.health.HealthViewModel
import org.avmedia.gshockGoogleSync.ui.watchhealth.isH5600Watch
import org.avmedia.gshockapi.WatchInfo
import org.avmedia.gshockapi.model.StepCounterData
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * The build-time switch (`-Ph5600.enabled=false`) lands in `WatchInfoH5600Features.enabled`. With it off, no watch is an H5600
 * for the app, and a connected H5600 is not read as a step counter: that would start a LifeLog transfer of up to three minutes.
 * Other watches, the ABL-100 first, are not touched by the switch.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class H5600SwitchTest {
    private val scheduler = TestCoroutineScheduler()
    private val h5600Models = listOf("DW-H5600", "DW-GH5600", "GM-H5600", "GBX-H5600", "GBD-H2000")

    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
        CachedIO.clearCache()
    }

    @After fun tearDown() {
        WatchInfoH5600Features.enabled = true
        WatchInfo.reset()
        CachedIO.clearCache()
        Dispatchers.resetMain()
    }

    private fun connect(watch: String) = WatchInfo.setNameAndModel("CASIO $watch")

    private fun features() = WatchFeatureManager(mockk(relaxed = true))

    private fun viewModel(api: GShockRepository) = HealthViewModel(
        api = api,
        watchFeatureManager = features(),
        actionContainer = mockk(relaxed = true),
        sessionManager = mockk(relaxed = true),
        appContext = RuntimeEnvironment.getApplication(),
    )

    // ---- the switch is off ---------------------------------------------------------------------------------------------

    @Test fun withTheSwitchOffNoWatchIsAnH5600() {
        WatchInfoH5600Features.enabled = false
        for (watch in h5600Models) {
            connect(watch)
            assertFalse(watch, WatchInfoH5600Features.facts().isH5600)
            assertFalse(watch, isH5600Watch())
            assertFalse(watch, smartAlarmShown())
            assertFalse(watch, WatchInfoH5600Features.isH5600Name("CASIO $watch"))
            assertEquals(watch, emptySet<H5600Feature>(), H5600Feature.values().filter { WatchInfoH5600Features.registry.isAvailable(it) }.toSet())
        }
    }

    @Test fun withTheSwitchOffAConnectedH5600IsUnsupportedAndNoStepCounter() {
        WatchInfoH5600Features.enabled = false
        for (watch in h5600Models) {
            connect(watch)
            assertTrue(watch, WatchInfoH5600Features.isUnsupportedWatch())
            assertFalse(watch, features().isFeatureSupported("time.step_counter"))
            assertFalse(watch, features().isCardSupported("step_counter_card"))
        }
    }

    @Test fun withTheSwitchOffTheH5600IsNotReportedToPluginsEither() {
        WatchInfoH5600Features.enabled = false
        connect("DW-H5600")
        val capabilities = Capabilities.connected(notifications = false)
        assertFalse("no step counter", capabilities.contains(org.avmedia.smartsync.plugin.api.Capability.STEPS))
        assertTrue("no health log", capabilities.intersect(Capabilities.HEALTH_FAMILY).isEmpty())
    }

    @Test fun withTheSwitchOffAnAbl100IsStillAStepCounter() {
        WatchInfoH5600Features.enabled = false
        connect("ABL-100")
        assertFalse(WatchInfoH5600Features.isUnsupportedWatch())
        assertTrue(features().isFeatureSupported("time.step_counter"))
        assertTrue(Capabilities.connected(notifications = false).contains(org.avmedia.smartsync.plugin.api.Capability.STEPS))
    }

    @Test fun withTheSwitchOffTheHealthScreenNeverReadsAnH5600() {
        WatchInfoH5600Features.enabled = false
        connect("DW-H5600")
        val api = mockk<GShockRepository>(relaxed = true)
        coEvery { api.getStepCount(any()) } returns StepCounterData.unavailable().copy(currentDaySteps = 4321)
        val vm = viewModel(api)

        vm.onAction(HealthAction.ScreenOpened)
        vm.onAction(HealthAction.RefreshState)
        vm.onScreenShown()
        scheduler.advanceTimeBy(11 * 60_000L)
        scheduler.runCurrent()
        vm.onScreenHidden()

        coVerify(exactly = 0) { api.getStepCount(any()) }
    }

    @Test fun withTheSwitchOffTheHealthScreenStillReadsAnAbl100() {
        WatchInfoH5600Features.enabled = false
        connect("ABL-100")
        val api = mockk<GShockRepository>(relaxed = true)
        coEvery { api.getStepCount(any()) } returns StepCounterData.unavailable().copy(currentDaySteps = 4321)
        val vm = viewModel(api)

        vm.onAction(HealthAction.RefreshState)

        coVerify(exactly = 1) { api.getStepCount(any()) }
        assertEquals(4321, vm.state.value.stepCounterData.currentDaySteps)
    }

    // ---- the switch is on (the default) ---------------------------------------------------------------------------------

    @Test fun withTheSwitchOnNothingChanges() {
        assertTrue("on by default", WatchInfoH5600Features.enabled)
        connect("DW-H5600")
        assertTrue(isH5600Watch())
        assertFalse(WatchInfoH5600Features.isUnsupportedWatch())
        assertTrue(features().isFeatureSupported("time.step_counter"))
        assertTrue(WatchInfoH5600Features.isH5600Name("CASIO GBD-H2000"))
    }

    // ---- the build setting reaches the switch ---------------------------------------------------------------------------

    @Test fun theApplicationSetsTheSwitchFromTheBuildSetting() {
        val application = File("src/main/java/org/avmedia/gshockGoogleSync/GShockApplication.kt").readText()
        assertTrue(
            "GShockApplication sets the switch from BuildConfig",
            "WatchInfoH5600Features.enabled = org.avmedia.gshockGoogleSync.BuildConfig.H5600_ENABLED" in application,
        )
        val gradle = File("build.gradle").readText()
        assertTrue("the build setting exists, on by default", "\"H5600_ENABLED\"" in gradle && "findProperty('h5600.enabled') ?: 'true'" in gradle)
    }
}
