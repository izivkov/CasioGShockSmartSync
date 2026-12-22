package org.avmedia.gshockGoogleSync.ui.health

import CachedIO
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.avmedia.gshockGoogleSync.di.GShockRepository
import org.avmedia.gshockGoogleSync.h5600.H5600Session
import org.avmedia.gshockGoogleSync.ui.common.IWatchFeatureManager
import org.avmedia.gshockapi.WatchInfo
import org.avmedia.gshockapi.model.ExerciseProfile
import org.avmedia.gshockapi.model.H5600HealthData
import org.avmedia.gshockapi.model.StepCounterData
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * What the Health screen's ViewModel does for each kind of watch. The ABL-100 (and the other watches that count steps)
 * reads its steps from the watch and polls; the DW-H5600 never reads the watch from the screen, because its LifeLog comes in
 * the background, and shows what the connection has already delivered.
 *
 * `WatchInfo.setNameAndModel` publishes through `ProgressEvents`, which needs a Main dispatcher: the tests set one that runs
 * eagerly, with a scheduler of its own so that the five-minute poll can be advanced.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class HealthViewModelTest {
    private val scheduler = TestCoroutineScheduler()
    private val api = mockk<GShockRepository>(relaxed = true)
    private var stepCounterSupported = true

    private val features = object : IWatchFeatureManager {
        override fun isFeatureSupported(featureId: String) = stepCounterSupported
        override fun isCardSupported(cardId: String) = true
        override fun getString(featureId: String): String? = null
        override fun getWatchName(): String = ""
        override fun getAlarmCount(): Int = 0
    }

    private fun steps(count: Int, goal: Int? = null) = StepCounterData.unavailable().copy(
        currentDaySteps = count,
        h5600 = goal?.let { H5600HealthData(stepGoal = it) },
    )

    private fun viewModel() = HealthViewModel(
        api = api,
        watchFeatureManager = features,
        actionContainer = mockk(relaxed = true),
        sessionManager = mockk(relaxed = true),
        pluginHub = mockk(relaxed = true),
        appContext = RuntimeEnvironment.getApplication(),
    )

    private fun connect(watch: String) = WatchInfo.setNameAndModel("CASIO $watch")

    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
        CachedIO.clearCache()
        coEvery { api.getStepCount(any()) } returns steps(4321)
        coEvery { api.getExerciseProfile() } returns ExerciseProfile(stepGoal = 9000, height = 180, weight = 80)
    }

    @After fun tearDown() {
        WatchInfo.reset()
        CachedIO.clearCache()
        H5600Session.connectionEnded()
        H5600Session.clear()
        Dispatchers.resetMain()
    }

    // ---- the ABL-100: the watch counts steps itself, the app reads them -------------------------------------------------

    @Test fun anAbl100ReadsItsStepsWhenTheScreenOpens() {
        connect("ABL-100")
        val vm = viewModel()

        vm.onAction(HealthAction.ScreenOpened)

        coVerify(exactly = 1) { api.getStepCount(any()) }
        assertEquals(4321, vm.state.value.stepCounterData.currentDaySteps)
        assertEquals("the exercise profile of the watch is applied", 9000, vm.state.value.stepGoal)
        assertFalse(vm.state.value.updating)
    }

    @Test fun anAbl100ShowsTheStepsOfThisConnectionWithoutReadingAgain() {
        connect("ABL-100")
        StepSession.store(steps(777))
        val vm = viewModel()

        vm.onAction(HealthAction.RefreshState)

        coVerify(exactly = 0) { api.getStepCount(any()) }
        assertEquals(777, vm.state.value.stepCounterData.currentDaySteps)
    }

    @Test fun anAbl100PollsEveryFiveMinutesWhileTheScreenIsShown() {
        connect("ABL-100")
        val vm = viewModel()

        vm.onScreenShown()
        coVerify(exactly = 0) { api.getStepCount(any()) }
        scheduler.advanceTimeBy(5 * 60_000L + 1)
        scheduler.runCurrent()
        coVerify(atLeast = 1) { api.getStepCount(any()) }

        vm.onScreenHidden()
    }

    @Test fun anAbl100DoesNotReadWhenTheStepCounterFeatureIsNotSupported() {
        connect("ABL-100")
        stepCounterSupported = false
        val vm = viewModel()

        vm.onAction(HealthAction.ScreenOpened)
        vm.onAction(HealthAction.RefreshState)

        coVerify(exactly = 0) { api.getStepCount(any()) }
    }

    @Test fun anAbl100ReadsItsExerciseProfileFromTheWatch() = runBlocking {
        connect("ABL-100")
        assertEquals(ExerciseProfile(stepGoal = 9000, height = 180, weight = 80), viewModel().readExerciseProfile())
    }

    // ---- the DW-H5600: its LifeLog comes in the background, the screen never reads the watch ----------------------------

    @Test fun aDwH5600NeverReadsTheWatchFromTheScreen() {
        connect("DW-H5600")
        val vm = viewModel()

        vm.onAction(HealthAction.ScreenOpened)
        vm.onAction(HealthAction.RefreshState)
        vm.onScreenShown()
        scheduler.advanceTimeBy(11 * 60_000L)
        scheduler.runCurrent()
        vm.onScreenHidden()

        coVerify(exactly = 0) { api.getStepCount(any()) }
        coVerify(exactly = 0) { api.getExerciseProfile() }
    }

    @Test fun aDwH5600ShowsWhatThisConnectionHasDelivered() {
        connect("DW-H5600")
        runBlocking { H5600Session.store(steps(5000, goal = 7000)) }
        val vm = viewModel()

        vm.onAction(HealthAction.ScreenOpened)

        assertNotNull(vm.state.value.stepCounterData.h5600)
        assertEquals(5000, vm.state.value.stepCounterData.currentDaySteps)
        assertEquals("the goal comes from the watch", 7000, vm.state.value.stepGoal)
        assertFalse(vm.state.value.lifeLogLoading)
    }

    @Test fun aDwH5600WithNothingDeliveredShowsNothingNew() {
        connect("DW-H5600")
        val vm = viewModel()

        vm.onAction(HealthAction.ScreenOpened)

        assertNull(vm.state.value.stepCounterData.h5600)
    }

    @Test fun aDwH5600HasAFixedProfileThatIsNotSaved() = runBlocking {
        connect("DW-H5600")
        val vm = viewModel()

        assertEquals(ExerciseProfile(stepGoal = 8000, height = 170, weight = 70), vm.readExerciseProfile())
        assertFalse(vm.saveExerciseProfile(ExerciseProfile(stepGoal = 1, height = 1, weight = 1)))
    }
}
