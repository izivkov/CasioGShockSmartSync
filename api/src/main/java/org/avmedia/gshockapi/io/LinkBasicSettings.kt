package org.avmedia.gshockapi.io

import android.os.Build
import androidx.annotation.RequiresApi
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.avmedia.gshockapi.ble.GetSetMode
import org.avmedia.gshockapi.link.WatchLink
import org.avmedia.gshockapi.model.Settings
import org.avmedia.gshockapi.model.SoundMode
import org.avmedia.gshockapi.model.WatchFaceItem
import org.json.JSONObject
import timber.log.Timber

/**
 * One link's basic settings (`13`), encoded for that link's model. On a DW-H5600 the `13` packet is read and written
 * through the link's [LinkH5600Settings] (read, change only the bits the settings model owns, write, read back), with
 * its other packets (sound mode, face). The read is a command job on this link and its answer comes from this link's
 * watch only. Made only by its link's [LinkIO].
 */
@RequiresApi(Build.VERSION_CODES.O)
class LinkBasicSettings internal constructor(private val link: WatchLink, private val h5600: LinkH5600Settings) {
    private val answer = LinkAnswer<Settings>()

    /**
     * DW-H5600: its settings are read and written by several watch exchanges each, in coroutines. They run one at a
     * time, in the order the calls were made (a coroutine started undispatched queues on the lock in call order), so
     * a read sent right after a save cannot reach the watch before the save and bring back the old values.
     * From upstream 3e55450 (Ivo Zivkov), one lock per link.
     */
    private val h5600Gate = Mutex()

    suspend fun request(): Settings = link.cache.request("GET_SETTINGS") { answer.ask("read settings") { sendToWatch() } }

    fun set(settings: Settings) {
        val json = Gson().toJson(settings)
        link.cache.set("GET_SETTINGS") { sendToWatchSet("{action: \"SET_SETTINGS\", value: $json}") }
    }

    fun onReceived(data: String) {
        // DW-H5600: the read takes its own `13` answer through the link's raw settings reader. A `13` that reaches this
        // handler came unasked (the LifeLog setup reads it too) and must not end the settings read with half the fields.
        if (h5600.isSupported()) return
        SettingsIOFunctional.decode(data, link.watchInfo.info).fold(
            onSuccess = { answer.complete(it) },
            onFailure = {
                Timber.e("Failed to decode settings: ${it.message}")
                answer.fail(it)
            },
        )
    }

    /** The watch refused the read (`FF 81 13`): the read ends with empty settings. */
    fun onRunError() {
        if (!h5600.isSupported()) answer.complete(Settings())
    }

    /** The read of this link's settings ("GET_SETTINGS"). */
    fun sendToWatch() {
        if (!h5600.isSupported()) {
            link.command(GetSetMode.GET, SettingsIOFunctional.buildFetchCommand())
            return
        }
        CoroutineScope(Dispatchers.IO).launch(start = CoroutineStart.UNDISPATCHED) {
            h5600Gate.withLock { readH5600() }
        }
    }

    private suspend fun readH5600() {
        // The basic settings (0x13) first: time format, light, tone, vibration, chime... Without them the read fails,
        // so no half-filled settings are cached as the watch's.
        val settings =
            runCatching { h5600.getBasicSettings() }.getOrElse {
                Timber.e(it, "Failed to read the basic settings (0x13)")
                answer.fail(it)
                return
            }
        runCatching { settings.soundMode = h5600.getSoundMode()?.name }.onFailure { Timber.w(it, "Failed to read soundMode") }
        runCatching { settings.watchFaceNumber = h5600.getWatchFaceNumber() }.onFailure { Timber.w(it, "Failed to read watchFaceNumber") }
        runCatching { settings.watchFaceItem = h5600.getWatchFaceItem()?.name }.onFailure { Timber.w(it, "Failed to read watchFaceItem") }
        runCatching { settings.smartAlarm = h5600.getSmartAlarm() }.onFailure { Timber.w(it, "Failed to read smartAlarm") }
        answer.complete(settings)
    }

    /** The write of this link's settings ("SET_SETTINGS", the settings in `value`). */
    fun sendToWatchSet(message: String) {
        val jsonObj = JSONObject(message)
        val value = jsonObj.optJSONObject("value") ?: jsonObj
        if (!h5600.isSupported()) {
            link.command(GetSetMode.SET, SettingsIOFunctional.encode(value, link.watchInfo.info))
            return
        }
        CoroutineScope(Dispatchers.IO).launch(start = CoroutineStart.UNDISPATCHED) {
            h5600Gate.withLock {
                // The basic settings (0x13): only the bits the settings model owns are changed.
                runCatching { h5600.setBasicSettings(value) }.onFailure { Timber.e(it, "Failed to set the basic settings (0x13)") }
                runCatching { setH5600(value) }.onFailure { Timber.e(it, "Failed to set DW-H5600 settings") }
            }
        }
    }

    private suspend fun setH5600(value: JSONObject) {
        value.optString("soundMode", "").takeIf { it.isNotEmpty() }?.let { s ->
            SoundMode.entries.firstOrNull { it.name.equals(s, ignoreCase = true) }?.let { h5600.setSoundMode(it) }
        }
        if (value.has("watchFaceNumber")) h5600.setWatchFaceNumber(value.getInt("watchFaceNumber"))
        value.optString("watchFaceItem", "").takeIf { it.isNotEmpty() }?.let { s ->
            WatchFaceItem.entries.firstOrNull { it.name.equals(s, ignoreCase = true) }?.let { h5600.setWatchFaceItem(it) }
        }
        // The smart alarm (0x50) is never written from here: a Settings object read earlier carries an old copy of it,
        // and writing that back undid the wake-up alarm's smart alarm. It has its own writes.
    }
}
