package org.avmedia.gshockGoogleSync.screenshots

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import org.avmedia.gshockGoogleSync.theme.GShockSmartSyncTheme
import org.avmedia.gshockGoogleSync.ui.others.PairedDeviceList
import org.avmedia.gshockGoogleSync.ui.others.PAIRED_DEVICES_TAG
import org.avmedia.gshockGoogleSync.ui.others.PreConnectionViewModel.DeviceItem
import org.junit.Test

/** The watch list of the pre-connection screen: names, the red arrow on the last connected watch, the switch of an always-connected watch. */
class PreConnectionScreenshotTest : ScreenshotTest() {
    private val ga = DeviceItem("GA-B2100", "AA:BB:CC:DD:EE:01", isLastUsed = true)
    private val gw = DeviceItem("GW-B5600", "AA:BB:CC:DD:EE:02")
    private fun dw(allow: Boolean) = DeviceItem("DW-H5600", "AA:BB:CC:DD:EE:03", isLastUsed = false, isAlwaysConnected = true, allowConnection = allow)

    // The list is half the screen wide.
    @Composable
    private fun List(allow: Boolean) =
        PairedDeviceList(listOf(ga, gw, dw(allow)), onDisassociate = {}, onAllowConnection = { _, _ -> }, modifier = Modifier.width(206.dp).height(180.dp))

    @Test fun switchOnLight() = snap("watch_list_simple_switch_on", false) { List(true) }
    @Test fun switchOnDark() = snap("watch_list_simple_switch_on", true) { List(true) }
    @Test fun switchOffLight() = snap("watch_list_simple_switch_off", false) { List(false) }
    @Test fun switchOffDark() = snap("watch_list_simple_switch_off", true) { List(false) }

    @Test
    fun cardKeepsItsHeightWhileTheListScrolls() {
        val devices = (1..10).map { DeviceItem("Watch $it", "AA:BB:CC:DD:EE:%02X".format(it)) }

        composeRule.setContent {
            GShockSmartSyncTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    PairedDeviceList(devices, onDisassociate = {}, onAllowConnection = { _, _ -> }, modifier = Modifier.width(206.dp).height(180.dp))
                }
            }
        }

        composeRule.onNodeWithTag(PAIRED_DEVICES_TAG).assertHeightIsEqualTo(180.dp)
        composeRule.onNodeWithText("Watch 10").performScrollTo()
    }
}
