package org.avmedia.gshockGoogleSync.services

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.google.android.gms.location.ActivityTransitionResult
import com.google.android.gms.location.DetectedActivity
import com.google.android.gms.location.SleepClassifyEvent
import org.avmedia.gshockGoogleSync.log.AppLog
import org.avmedia.gshockGoogleSync.log.LogSource
import org.avmedia.gshockGoogleSync.session.Movement
import org.avmedia.gshockGoogleSync.session.PhoneActivity

class ActivityUpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (ActivityTransitionResult.hasResult(intent)) {
            ActivityTransitionResult.extractResult(intent)?.transitionEvents?.forEach {
                AppLog.log(LogSource.App, "Activity: entered type ${it.activityType}")
                PhoneActivity.moved(
                    when (it.activityType) {
                        DetectedActivity.WALKING -> Movement.WALKING
                        DetectedActivity.RUNNING -> Movement.RUNNING
                        DetectedActivity.ON_BICYCLE -> Movement.CYCLING
                        else -> Movement.STILL // still, or in a vehicle
                    }
                )
            }
        }
        if (SleepClassifyEvent.hasEvents(intent)) {
            val events = SleepClassifyEvent.extractEvents(intent)
            events.forEach {
                AppLog.log(LogSource.App, "Sleep: confidence ${it.confidence}, light ${it.light}, motion ${it.motion}")
            }
            val confidence = events.lastOrNull()?.confidence ?: return
            // Between the two limits nothing changes, so the face does not flip back and forth.
            if (confidence >= 75) PhoneActivity.asleep(true)
            else if (confidence <= 40) PhoneActivity.asleep(false)
        }
    }
}
