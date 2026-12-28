package org.avmedia.gshockGoogleSync.h5600

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** The watches whose face is "Auto": it follows what the person is doing. */
object AutoFaceSetting {
    private const val KEY = "addresses"
    private var prefs: SharedPreferences? = null
    private val _enabled = MutableStateFlow<Set<String>>(emptySet())
    val enabled: StateFlow<Set<String>> = _enabled

    fun init(context: Context) {
        val p = context.applicationContext.getSharedPreferences("auto_watch_face", Context.MODE_PRIVATE)
        prefs = p
        _enabled.value = p.getStringSet(KEY, emptySet()).orEmpty().toSet()
    }

    fun isEnabled(address: String): Boolean = address.uppercase() in _enabled.value

    fun set(address: String, on: Boolean) {
        if (address.isBlank()) return
        val next = if (on) _enabled.value + address.uppercase() else _enabled.value - address.uppercase()
        _enabled.value = next
        prefs?.edit()?.putStringSet(KEY, next)?.apply()
    }
}
