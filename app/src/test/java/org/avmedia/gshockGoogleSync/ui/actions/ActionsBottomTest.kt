package org.avmedia.gshockGoogleSync.ui.actions

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import io.mockk.every
import io.mockk.mockk
import org.avmedia.gshockGoogleSync.ActionContainer
import org.avmedia.gshockGoogleSync.ui.common.IWatchFeatureManager
import org.avmedia.gshockGoogleSync.ui.common.LocalWatchFeatureManager
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** On a short screen the Actions list scrolls fully: all items are reachable. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h560dp-420dpi")
class ActionsBottomTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val viewModel: ActionsViewModel = mockk(relaxed = true) {
        every { isEnabled<ActionContainer.Action>(any()) } returns true
        every { cameraOrientation() } returns ActionContainer.CameraOrientation.BACK
        every { phoneNumber() } returns "555-123-4567"
    }
    private val features: IWatchFeatureManager = mockk(relaxed = true) { every { isFeatureSupported(any()) } returns true }

    @Test fun allItemsCanBeScrolledTo() {
        rule.setContent {
            CompositionLocalProvider(LocalWatchFeatureManager provides features) {
                ActionsScreen(
                    actionsViewModel = viewModel,
                    pluginRows = { org.avmedia.gshockGoogleSync.plugins.PluginActionCard(org.avmedia.gshockGoogleSync.plugins.FakePlugin(actionLine = "Watch button: Lights"), true, {}, {}) },
                )
            }
        }
        rule.onNodeWithText("Watch button: Lights").performScrollTo()
        rule.onNodeWithText("Watch button: Lights").assertExists()
        repeat(5) { rule.onNode(hasScrollAction()).performTouchInput { swipeUp() } }
        rule.onNodeWithText("555-123-4567").assertExists()
    }
}
