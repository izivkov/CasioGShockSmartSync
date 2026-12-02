package org.avmedia.gshockGoogleSync.ui.others

import AppSwitch
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.avmedia.gshockGoogleSync.R
import org.avmedia.gshockGoogleSync.ui.common.AppCard
import org.avmedia.gshockGoogleSync.ui.common.InfoButton

/** Marks the one card that holds all the watches. */
internal const val PAIRED_DEVICES_TAG = "pairedDevices"

/**
 * The watches of the app in one card, close together: a remove button, the name, and a red arrow on the watch that
 * connected last. The list cannot be tapped to choose a watch: every watch in it connects when it asks to, and the arrow
 * only shows which one did last. A watch that tries to connect all the time (the DW-H5600) has a switch and an info button
 * under its name; it connects only while the switch is on.
 */
@Composable
fun PairedDeviceList(
    devices: List<PreConnectionViewModel.DeviceItem>,
    onDisassociate: (PreConnectionViewModel.DeviceItem) -> Unit,
    onAllowConnection: (PreConnectionViewModel.DeviceItem, Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (devices.isEmpty()) return
    AppCard(modifier = modifier.fillMaxHeight().testTag(PAIRED_DEVICES_TAG), padding = 0.dp) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            devices.forEach { device -> DeviceRow(device, onDisassociate, onAllowConnection) }
        }
    }
}

@Composable
private fun DeviceRow(
    device: PreConnectionViewModel.DeviceItem,
    onDisassociate: (PreConnectionViewModel.DeviceItem) -> Unit,
    onAllowConnection: (PreConnectionViewModel.DeviceItem, Boolean) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            RemoveButton(onClick = { onDisassociate(device) })
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = device.name,
                style = MaterialTheme.typography.bodyLarge,
                // An always-connected watch is dimmed while it may not connect.
                color = if (device.isAlwaysConnected && !device.allowConnection) {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                } else {
                    Color.Unspecified
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                softWrap = false,
                modifier = Modifier.weight(1f),
            )
            if (device.isLastUsed) {
                Icon(
                    imageVector = Icons.Default.PlayArrow,
                    contentDescription = stringResource(R.string.last_connected_watch),
                    tint = Color.Red,
                    modifier = Modifier.size(24.dp).graphicsLayer(scaleX = -1f),
                )
            }
        }

        if (device.isAlwaysConnected) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                // Lines up with the name above (after the 48 dp remove button and the gap).
                Spacer(modifier = Modifier.width(52.dp))
                AppSwitch(
                    checked = device.allowConnection,
                    onCheckedChange = { onAllowConnection(device, it) },
                )
                InfoButton(
                    infoText = stringResource(R.string.allow_connection_info),
                    iconSize = 24.dp,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
        }
    }
}

/** The round minus button that removes a watch from the app. */
@Composable
fun RemoveButton(onClick: () -> Unit) {
    Box(
        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 24.dp).clickable(onClick = onClick, role = Role.Button),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier.size(24.dp).border(0.5.dp, Color.White.copy(alpha = 0.5f), CircleShape).background(Color.Black, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Default.Remove, stringResource(R.string.remove_watch), modifier = Modifier.size(12.dp), tint = Color.White)
        }
    }
}