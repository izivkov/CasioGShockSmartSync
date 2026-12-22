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
import org.avmedia.smartsync.plugin.api.Capability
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
 * The build-time switch (`-Ph5600.health.enabled=false`) lands in `WatchInfoH5600Features.healthEnabled`. With it off the
 * DW-H5600 is still an H5600: it connects, and everything but its health works as before (time, alarms, the smart alarm, the
 * watch face, tide and notification settings, the device information). Only the health is gone, and a connected H5600 is not
 * read as a step counter: that would start a LifeLog transfer of up to three minutes. Other watches are not touched at all.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class H5600SwitchTest {
    private val scheduler = TestCoroutineScheduler()
    private val h5600Models = listOf("DW-H5600", "DW-GH5600", "GM-H5600", "GBX-H5600", "GBD-H2000")
    private val healthEntries = setOf(H5600Feature.HEALTH, H5600Feature.WATCH_HEALTH_SETTINGS, H5600Feature.WORKOUT_SETTINGS)

    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
        CachedIO.clearCache()
    }

    @After fun tearDown() {
        WatchInfoH5600Features.healthEnabled = true
        WatchInfo.reset()
        CachedIO.clearCache()
        Dispatchers.resetMain()
    }

    private fun connect(watch: String) = WatchInfo.setNameAndModel("CASIO $watch")

    private fun features() = WatchFeatureManager(mockk(relaxed = true))

    private fun entries() = H5600Feature.values().filter { WatchInfoH5600Features.registry.isAvailable(it) }.toSet()

    private fun viewModel(api: GShockRepository) = HealthViewModel(
        api = api,
        watchFeatureManager = features(),
        actionContainer = mockk(relaxed = true),
        sessionManager = mockk(relaxed = true),
        pluginHub = mockk(relaxed = true),
        appContext = RuntimeEnvironment.getApplication(),
    )

    /** Every feature and card id the feature manager knows, read from its source: the test must not miss a new one. */
    private fun featureIds(): List<String> {
        val source = File("src/main/java/org/avmedia/gshockGoogleSync/ui/common/WatchFeatureManager.kt").readText()
        return Regex(""""([a-z_.]+)" to \{""").findAll(source).map { it.groupValues[1] }.toList()
    }

    private fun cardIds(): List<String> {
        val source = File("src/main/java/org/avmedia/gshockGoogleSync/ui/common/WatchFeatureManager.kt").readText()
        return Regex(""""([a-z_]+_card)" to listOf""").findAll(source).map { it.groupValues[1] }.toList()
    }

    // ---- the switch is off: the DW-H5600 is still an H5600, without its health -----------------------------------------

    @Test fun withHealthOffTheDwH5600IsStillAnH5600WithItsOtherEntries() {
        WatchInfoH5600Features.healthEnabled = false
        for (watch in h5600Models) {
            connect(watch)
            assertTrue(watch, isH5600Watch())
            assertTrue(watch, smartAlarmShown())
            assertEquals(watch, H5600Feature.values().toSet() - healthEntries, entries())
        }
    }

    @Test fun withHealthOffOnlyTheStepCounterOfAConnectedH5600DiffersFromWithHealthOn() {
        for (watch in h5600Models) {
            connect(watch)
            WatchInfoH5600Features.healthEnabled = true
            val on = featureIds().associateWith { features().isFeatureSupported(it) } + cardIds().associateWith { features().isCardSupported(it) }
            WatchInfoH5600Features.healthEnabled = false
            val off = featureIds().associateWith { features().isFeatureSupported(it) } + cardIds().associateWith { features().isCardSupported(it) }

            val changed = on.keys.filter { on[it] != off[it] }.toSet()
            assertEquals(watch, setOf("time.step_counter", "step_counter_card"), changed)
            assertTrue("it was a step counter before", on.getValue("time.step_counter"))
            assertFalse("and is not now", off.getValue("time.step_counter"))
        }
    }

    @Test fun withHealthOffTheBackgroundReadDoesNotStartButTheNameIsStillAnH5600() {
        WatchInfoH5600Features.healthEnabled = false
        for (watch in h5600Models) {
            assertTrue(watch, WatchInfoH5600Features.isH5600Name("CASIO $watch"))
            assertFalse(watch, WatchInfoH5600Features.isHealthReadName("CASIO $watch"))
        }
    }

    @Test fun withHealthOffThePluginsGetNoHealthButStillTheDeviceInformation() {
        WatchInfoH5600Features.healthEnabled = false
        connect("DW-H5600")
        val capabilities = Capabilities.connected(notifications = false)

        assertFalse("no steps", capabilities.contains(Capability.STEPS))
        assertTrue("no health capability", (capabilities intersect Capabilities.HEALTH_FAMILY) == setOf(Capability.FIRMWARE_INFO))
        assertTrue("the firmware stays: it is the watch, not health", capabilities.contains(Capability.FIRMWARE_INFO))
        assertTrue("alarms stay", capabilities.contains(Capability.ALARMS))
    }

    @Test fun withHealthOffTheHealthScreenNeverReadsAnH5600() {
        WatchInfoH5600Features.healthEnabled = false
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

    @Test fun withHealthOffAnAbl100IsNotTouchedAtAll() {
        WatchInfoH5600Features.healthEnabled = false
        connect("ABL-100")
        assertFalse(WatchInfoH5600Features.isHealthDisabledH5600())
        assertEquals(emptySet<H5600Feature>(), entries())
        assertTrue(features().isFeatureSupported("time.step_counter"))
        assertTrue(Capabilities.connected(notifications = false).contains(Capability.STEPS))

        val api = mockk<GShockRepository>(relaxed = true)
        coEvery { api.getStepCount(any()) } returns StepCounterData.unavailable().copy(currentDaySteps = 4321)
        val vm = viewModel(api)
        vm.onAction(HealthAction.RefreshState)

        coVerify(exactly = 1) { api.getStepCount(any()) }
        assertEquals(4321, vm.state.value.stepCounterData.currentDaySteps)
    }

    // ---- the switch is on (the default) ---------------------------------------------------------------------------------

    @Test fun withHealthOnNothingChanges() {
        assertTrue("on by default", WatchInfoH5600Features.healthEnabled)
        connect("DW-H5600")
        assertEquals(H5600Feature.values().toSet(), entries())
        assertFalse(WatchInfoH5600Features.isHealthDisabledH5600())
        assertTrue(features().isFeatureSupported("time.step_counter"))
        assertTrue(WatchInfoH5600Features.isHealthReadName("CASIO GBD-H2000"))
    }

    // ---- the build setting reaches the switch ---------------------------------------------------------------------------

    @Test fun theApplicationSetsTheSwitchFromTheBuildSetting() {
        val application = File("src/main/java/org/avmedia/gshockGoogleSync/GShockApplication.kt").readText()
        assertTrue(
            "GShockApplication sets the switch from BuildConfig",
            "WatchInfoH5600Features.healthEnabled = org.avmedia.gshockGoogleSync.BuildConfig.H5600_HEALTH_ENABLED" in application,
        )
        val gradle = File("build.gradle").readText()
        assertTrue(
            "the build setting exists, on by default",
            "\"H5600_HEALTH_ENABLED\"" in gradle && "findProperty('h5600.health.enabled') ?: 'true'" in gradle,
        )
    }
}
