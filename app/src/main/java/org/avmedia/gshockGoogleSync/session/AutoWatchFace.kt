package org.avmedia.gshockGoogleSync.session

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.google.android.gms.location.ActivityRecognition
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionRequest
import com.google.android.gms.location.DetectedActivity
import com.google.android.gms.location.SleepSegmentRequest
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.avmedia.gshockGoogleSync.h5600.AutoFaceSetting
import org.avmedia.gshockGoogleSync.log.AppLog
import org.avmedia.gshockGoogleSync.log.LogSource
import org.avmedia.gshockGoogleSync.services.ActivityUpdateReceiver
import org.avmedia.gshockGoogleSync.ui.watchhealth.WatchSettingsAccess
import org.avmedia.gshockapi.WatchInfo
import org.avmedia.gshockapi.io.SettingWriteResult
import org.avmedia.gshockapi.io.WatchFaceCodec

/** Changes the face of the watches set to "Auto" when what the person is doing changes. */
@Singleton
class AutoWatchFace @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val sessionManager: SessionManager,
    private val delivery: NotificationDelivery,
    private val access: WatchSettingsAccess,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** By address: what was last written, so that an unchanged look does not connect again. */
    private val applied = java.util.concurrent.ConcurrentHashMap<String, FaceLook>()

    fun start() {
        AutoFaceSetting.init(context)
        PhoneActivity.init(context)

        scope.launch {
            AutoFaceSetting.enabled.map { it.isNotEmpty() }.distinctUntilChanged().collect { listen(it) }
        }
        scope.launch {
            var before = emptySet<String>()
            combine(PhoneActivity.look, AutoFaceSetting.enabled) { look, watches -> look to watches }
                .collectLatest { (look, watches) ->
                    val added = watches - before
                    added.forEach { applied.remove(it) }
                    // Wait out short stops (a traffic light) before changing the face.
                    if (added.isEmpty()) delay(if (look == FaceLook.INACTIVE) 3 * 60_000L else 30_000L)
                    before = watches
                    // Not a child of collectLatest: a newer activity must not cancel a write under way.
                    watches.forEach { address -> scope.launch { apply(address) } }
                }
        }
        // A watch the person connects gets the current face, also after a change that could not reach it.
        scope.launch {
            sessionManager.sessionState
                .map { it.phase is SessionPhase.Ready && it.cause != ConnectionCause.BACKGROUND_READ }
                .distinctUntilChanged()
                .collect { ready ->
                    val address = runCatching { WatchInfo.getAddress() }.getOrDefault("").uppercase()
                    if (ready && AutoFaceSetting.isEnabled(address)) {
                        applied.remove(address)
                        apply(address)
                    }
                }
        }
    }

    private suspend fun apply(address: String) {
        if (applied[address] == PhoneActivity.look.value) return
        try {
            val reached = delivery.withWatch(address) {
                // Read again: it may have changed while waiting for the link.
                val look = PhoneActivity.look.value
                if (AutoFaceSetting.isEnabled(address) && write(look)) applied[address] = look
                true
            }
            if (!reached) AppLog.log(LogSource.App, "Auto watch face: the watch was not reachable")
        } catch (error: Exception) {
            AppLog.failure(LogSource.App, "Auto watch face failed", error)
        }
    }

    private suspend fun write(look: FaceLook): Boolean {
        val faceCount = WatchInfo.faceCountFor(WatchInfo.name)
        val item = look.item
        val touched = if (item == null) WatchFaceCodec.FACE_BYTES
        else WatchFaceCodec.FACE_BYTES + WatchFaceCodec.TOP_RIGHT_BYTES
        val result = access.update(WatchFaceCodec.CODE, touched, { frame ->
            val faced = WatchFaceCodec.withFace(frame, look.face, faceCount)
            if (faced == null || item == null) faced else WatchFaceCodec.withTopRight(faced, item)
        })
        val ok = result == SettingWriteResult.Done || result == SettingWriteResult.Written
        AppLog.log(LogSource.App, "Auto watch face: ${look.name.lowercase()}, ${if (ok) "set" else "not set"}")
        return ok
    }

    @SuppressLint("MissingPermission")
    private fun listen(on: Boolean) {
        val allowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACTIVITY_RECOGNITION) ==
            PackageManager.PERMISSION_GRANTED
        if (!allowed) {
            AppLog.log(LogSource.App, "Auto watch face: no physical activity permission, not listening")
            return
        }

        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
        // One PendingIntent each: the request code makes them different.
        fun receiver(requestCode: Int) = PendingIntent.getBroadcast(
            context, requestCode, Intent(context, ActivityUpdateReceiver::class.java), flags
        )
        val intent = receiver(0)
        val sleepIntent = receiver(1)
        val client = ActivityRecognition.getClient(context)

        if (!on) {
            client.removeActivityTransitionUpdates(intent)
            client.removeSleepSegmentUpdates(sleepIntent)
            return
        }
        val transitions = listOf(
            DetectedActivity.STILL,
            DetectedActivity.WALKING,
            DetectedActivity.RUNNING,
            DetectedActivity.ON_BICYCLE,
            DetectedActivity.IN_VEHICLE,
        ).map {
            ActivityTransition.Builder()
                .setActivityType(it)
                .setActivityTransition(ActivityTransition.ACTIVITY_TRANSITION_ENTER)
                .build()
        }
        client.requestActivityTransitionUpdates(ActivityTransitionRequest(transitions), intent)
            .addOnFailureListener { AppLog.failure(LogSource.App, "Activity updates not available", it) }
        client.requestSleepSegmentUpdates(sleepIntent, SleepSegmentRequest(SleepSegmentRequest.CLASSIFY_EVENTS_ONLY))
            .addOnSuccessListener { AppLog.log(LogSource.App, "Auto watch face: listening for sleep") }
            .addOnFailureListener { AppLog.failure(LogSource.App, "Sleep updates not available", it) }
    }
}
