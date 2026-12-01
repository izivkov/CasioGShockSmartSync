package org.avmedia.gshockGoogleSync.ui.common

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** Shows the connection progress indicator when [visible]. */
@Composable
fun AppConnectionSpinner(visible: Boolean, modifier: Modifier = Modifier) {
    if (!visible) return
    AppCard(
        modifier = modifier,
        padding = 8.dp,
        containerColor = Color.Transparent,
        elevation = 0.dp
    ) {
        Box(contentAlignment = Alignment.Center) { CircularProgressIndicator() }
    }
}
