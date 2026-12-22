package org.avmedia.gshockGoogleSync.ui.health

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import org.avmedia.gshockGoogleSync.watch.AppStores
import org.avmedia.gshockapi.model.StepCounterData
import java.time.LocalDate

/**
 * Stores up to 5 days of step data per watch using WatchStore.
 */
internal object StepHistoryStore {
    private const val KEY_STEP_HISTORY = "step_history_5d"
    private val gson = Gson()

    data class DailySteps(val date: String, val steps: Int)

    fun save(context: Context, watchKey: String, stepData: StepCounterData) {
        if (watchKey.isBlank()) return
        val currentSteps = stepData.currentDaySteps ?: return
        val today = LocalDate.now().toString()

        val store = AppStores.watchStore(context)
        val raw = store.get(watchKey, KEY_STEP_HISTORY)?.value
        val history = runCatching {
            val type = object : TypeToken<List<DailySteps>>() {}.type
            gson.fromJson<List<DailySteps>>(raw, type) ?: emptyList()
        }.getOrElse { emptyList() }.toMutableList()

        history.removeAll { it.date == today }
        history.add(DailySteps(today, currentSteps))

        val sorted = history.sortedBy { it.date }.takeLast(5)
        store.put(watchKey, KEY_STEP_HISTORY, gson.toJson(sorted))
    }

    fun getLatest(context: Context, watchKey: String): StepCounterData? {
        if (watchKey.isBlank()) return null
        val store = AppStores.watchStore(context)
        val raw = store.get(watchKey, KEY_STEP_HISTORY)?.value ?: return null
        val history = runCatching {
            val type = object : TypeToken<List<DailySteps>>() {}.type
            gson.fromJson<List<DailySteps>>(raw, type) ?: emptyList()
        }.getOrElse { emptyList() }

        // Only today's count: an older day must not show as today's.
        val latest = history.firstOrNull { it.date == LocalDate.now().toString() } ?: return null
        return StepCounterData.unavailable().copy(currentDaySteps = latest.steps)
    }
}
