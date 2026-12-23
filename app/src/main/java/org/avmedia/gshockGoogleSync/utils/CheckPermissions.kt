package org.avmedia.gshockGoogleSync.utils

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import org.avmedia.gshockGoogleSync.R
import org.avmedia.gshockGoogleSync.ui.common.AppButton
import org.avmedia.gshockGoogleSync.ui.common.AppSnackbar
import java.util.Timer
import kotlin.concurrent.schedule
import kotlinx.coroutines.launch

@Composable
fun CheckPermissions(onPermissionsGranted: @Composable () -> Unit) {
    val context = LocalContext.current
    val activity = context as Activity
    val scope = rememberCoroutineScope()

    fun getRequiredPermissions(): Array<String> {
        return mutableListOf<String>().apply {
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.R) {
                add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                addAll(
                    listOf(
                        Manifest.permission.BLUETOOTH_SCAN,
                        Manifest.permission.BLUETOOTH_CONNECT,
                    )
                )
                add(Manifest.permission.REQUEST_COMPANION_PROFILE_WATCH)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()
    }

    // The app cannot run without these.
    val requiredPermissions = getRequiredPermissions()
    // Only voice commands need this one: a refusal disables them and nothing else.
    val voicePermission = Manifest.permission.RECORD_AUDIO

    fun isGranted(permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    // State to track if permissions are granted
    var permissionsGranted by remember { mutableStateOf(false) }
    var showRationaleDialog by remember { mutableStateOf(false) }
    var permanentlyDenied by remember { mutableStateOf(false) }

    // The microphone is asked for on its own, so a refusal is reported the moment it is given.
    val voiceLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
        onResult = { granted ->
            if (!granted) {
                // A Toast, because the app's snackbar is not on screen yet.
                Toast.makeText(context, R.string.voice_commands_disabled, Toast.LENGTH_LONG).show()
                scope.launch { LocalDataStorage.setVoicePermissionDeclined(context, true) }
            }
            permissionsGranted = true
        }
    )

    // Once the required permissions are in place: ask for the microphone if needed, then start the app.
    fun onRequiredGranted() {
        // Do not ask again at every start once the user has refused it.
        if (!isGranted(voicePermission) && !LocalDataStorage.getVoicePermissionDeclined(context)) {
            voiceLauncher.launch(voicePermission)
        } else {
            permissionsGranted = true
        }
    }

    // Launcher for requesting permissions
    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
        onResult = { permissions ->
            val granted = requiredPermissions.all(::isGranted)
            showRationaleDialog = !granted &&
                activity.shouldShowRequestPermissionRationale(requiredPermissions[0])
            permanentlyDenied = !granted && !showRationaleDialog
            if (granted) onRequiredGranted()
        }
    )

    // Check permissions before launching the request
    LaunchedEffect(Unit) {
        if (requiredPermissions.all(::isGranted)) {
            onRequiredGranted()
        } else {
            launcher.launch(requiredPermissions)
        }
    }

    // Trigger callbacks based on permission status
    if (permissionsGranted) {
        onPermissionsGranted()
    }

    // Show rationale dialog if needed
    if (showRationaleDialog) {
        AlertDialog(
            onDismissRequest = { /* Do nothing */ },
            title = { Text(text = "Permissions Required") },
            text = { Text("This app needs location and Bluetooth permissions to function properly.") },
            confirmButton = {
                AppButton(
                    "Retry",
                    onClick = {
                        launcher.launch(requiredPermissions)
                    })
            },
            dismissButton = {
                AppButton("Exit", onClick = {
                    activity.finish()  // Exit if user doesn't want to grant permissions
                })
            }
        )
    }

    if (permanentlyDenied) {

        AppSnackbar(
            stringResource(
                R.string.permissions_are_permanently_denied_please_enable_them_in_the_app_settings
            )
        )
        Timer("SettingUp", false).schedule(6000) { activity.finish() }
    }
}

