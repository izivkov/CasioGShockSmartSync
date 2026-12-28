package org.avmedia.gshockGoogleSync.session

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.avmedia.gshockapi.io.WatchFaceCodec

/** What the person is doing, and the face for it. [item] is the top-right item of the custom face. */
enum class FaceLook(val face: Int, val item: Int?) {
    INACTIVE(1, null),                         // Time only
    WALKING(WatchFaceCodec.CUSTOM_FACE, 0),    // Steps
    RUNNING(WatchFaceCodec.CUSTOM_FACE, 3),    // Monthly run distance
    CYCLING(WatchFaceCodec.CUSTOM_FACE, 10),   // Heart rate: the watch offers no bike distance
    WORKOUT(WatchFaceCodec.CUSTOM_FACE, 10),   // Heart rate
    SLEEPING(WatchFaceCodec.CUSTOM_FACE, 14),  // Sleep rating
}

enum class Movement { STILL, WALKING, RUNNING, CYCLING }

object PhoneActivity {
    private var prefs: SharedPreferences? = null
    private var movement = Movement.STILL
    private var sleeping = false
    private val workouts = HashSet<String>()

    private val _look = MutableStateFlow(FaceLook.INACTIVE)
    val look: StateFlow<FaceLook> = _look

    @Synchronized
    fun init(context: Context) {
        val p = context.applicationContext.getSharedPreferences("phone_activity", Context.MODE_PRIVATE)
        prefs = p
        movement = Movement.entries.firstOrNull { it.name == p.getString("movement", null) } ?: Movement.STILL
        sleeping = p.getBoolean("sleeping", false)
        publish()
    }

    @Synchronized
    fun moved(to: Movement) {
        movement = to
        if (to != Movement.STILL) sleeping = false
        publish()
    }

    @Synchronized
    fun asleep(value: Boolean) {
        sleeping = value
        publish()
    }

    /** A fitness app shows its ongoing workout notification ([key]), or removed it. */
    @Synchronized
    fun workout(key: String, running: Boolean) {
        val changed = if (running) workouts.add(key) else workouts.remove(key)
        if (changed) publish()
    }

    private fun publish() {
        prefs?.edit()?.putString("movement", movement.name)?.putBoolean("sleeping", sleeping)?.apply()
        _look.value = when {
            movement == Movement.RUNNING -> FaceLook.RUNNING
            movement == Movement.CYCLING -> FaceLook.CYCLING
            workouts.isNotEmpty() -> FaceLook.WORKOUT
            movement == Movement.WALKING -> FaceLook.WALKING
            sleeping -> FaceLook.SLEEPING
            else -> FaceLook.INACTIVE
        }
    }
}
