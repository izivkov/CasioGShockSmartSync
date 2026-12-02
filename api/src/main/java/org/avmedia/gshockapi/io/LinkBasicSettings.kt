package org.avmedia.gshockapi.io

import android.os.Build
import androidx.annotation.RequiresApi
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.avmedia.gshockapi.ble.GetSetMode
import org.avmedia.gshockapi.link.WatchLink
import org.avmedia.gshockapi.model.Settings
import org.avmedia.gshockapi.model.SoundMode
import org.avmedia.gshockapi.model.WatchFaceItem
import org.json.JSONObject
import timber.log.Timber

/**
 * One link's basic settings (`13`), encoded for that link's model. A DW-H5600 reads and writes its time format in
 * `13`; its other settings use the link's [LinkH5600Settings] packets. The read is a command job on this link and its
 * answer comes from this link's watch only. Made only by its link's [LinkIO].
 */
@RequiresApi(Build.VERSION_CODES.O)
class LinkBasicSettings internal constructor(private val link: WatchLink, private val h5600: LinkH5600Settings) {
    private val answer = LinkAnswer<Settings>()
    private val pendingWriteLock = Any()
    private var pendingH5600Write: CompletableDeferred<Unit>? = null

    suspend fun request(): Settings {
        awaitH5600Write()
        return link.cache.request("GET_SETTINGS") { answer.ask("read settings") { sendToWatch() } }
    }

    fun set(settings: Settings) {
        val json = Gson().toJson(settings)
        link.cache.set("GET_SETTINGS") { sendToWatchSet("{action: \"SET_SETTINGS\", value: $json}") }
    }

    fun onReceived(data: String) {
        SettingsIOFunctional.decode(data, link.watchInfo.info).fold(
            onSuccess = { answer.complete(it) },
            onFailure = {
                Timber.e("Failed to decode settings: ${it.message}")
                answer.fail(it)
            },
        )
    }

    /** The watch refused the read (`FF 81 13`): the read ends with empty settings. */
    fun onRunError() = answer.complete(Settings())

    /** The read of this link's settings ("GET_SETTINGS"). */
    fun sendToWatch() {
        if (!h5600.isSupported()) {
            link.command(GetSetMode.GET, SettingsIOFunctional.buildFetchCommand())
            return
        }
        CoroutineScope(Dispatchers.IO).launch {
            val settings = Settings()
            runCatching { settings.soundMode = h5600.getSoundMode()?.name }.onFailure { Timber.w(it, "Failed to read soundMode") }
            runCatching {
                val basic = h5600.getBasicSettings()
                settings.timeFormat = basic.timeFormat
                settings.buttonTone = basic.buttonTone
                settings.keyVibration = basic.keyVibration
                settings.autoLight = basic.autoLight
                settings.lightDuration = basic.lightDuration
                settings.powerSavingMode = basic.powerSavingMode
                settings.hourlyChime = basic.hourlyChime
            }.onFailure { Timber.w(it, "Failed to read 0x13 basic settings") }
            runCatching { settings.watchFaceNumber = h5600.getWatchFaceNumber() }.onFailure { Timber.w(it, "Failed to read watchFaceNumber") }
            runCatching { settings.watchFaceItem = h5600.getWatchFaceItem()?.name }.onFailure { Timber.w(it, "Failed to read watchFaceItem") }
            runCatching { settings.smartAlarm = h5600.getSmartAlarm() }.onFailure { Timber.w(it, "Failed to read smartAlarm") }
            answer.complete(settings)
        }
    }

    /** The write of this link's settings ("SET_SETTINGS", the settings in `value`). */
    fun sendToWatchSet(message: String) {
        val jsonObj = JSONObject(message)
        val value = jsonObj.optJSONObject("value") ?: jsonObj
        if (!h5600.isSupported()) {
            link.command(GetSetMode.SET, SettingsIOFunctional.encode(value, link.watchInfo.info))
            return
        }
        scheduleH5600Write(value)
    }

    private fun scheduleH5600Write(value: JSONObject) {
        val completion = CompletableDeferred<Unit>()
        val previous = synchronized(pendingWriteLock) {
            pendingH5600Write.also { pendingH5600Write = completion }
        }
        link.cache.remove(SETTINGS_CACHE_KEY)
        CoroutineScope(Dispatchers.IO).launch {
            var failure: Throwable? = null
            try {
                previous?.join()
                setH5600(value)
            } catch (e: CancellationException) {
                failure = e
                throw e
            } catch (e: Exception) {
                failure = e
                Timber.e(e, "Failed to set DW-H5600 settings")
            } finally {
                link.cache.remove(SETTINGS_CACHE_KEY)
                synchronized(pendingWriteLock) {
                    if (pendingH5600Write === completion) pendingH5600Write = null
                }
                if (failure == null) completion.complete(Unit) else completion.completeExceptionally(failure)
            }
        }
    }

    private suspend fun awaitH5600Write() {
        synchronized(pendingWriteLock) { pendingH5600Write }?.await()
    }

    private suspend fun setH5600(value: JSONObject) {
        val basicChange = H5600BasicSettingsCodec.Change(
            timeFormat = value.optString("timeFormat", "").takeIf { it.isNotEmpty() },
            buttonTone = value.booleanOrNull("buttonTone"),
            keyVibration = value.booleanOrNull("keyVibration"),
            autoLight = value.booleanOrNull("autoLight"),
            lightDuration = value.optString("lightDuration", "").takeIf { it.isNotEmpty() },
            powerSavingMode = value.booleanOrNull("powerSavingMode"),
        )
        h5600.setBasicSettings(basicChange)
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

    private companion object {
        const val SETTINGS_CACHE_KEY = "GET_SETTINGS"
    }
}

private fun JSONObject.booleanOrNull(key: String): Boolean? =
    if (has(key) && !isNull(key)) getBoolean(key) else null
