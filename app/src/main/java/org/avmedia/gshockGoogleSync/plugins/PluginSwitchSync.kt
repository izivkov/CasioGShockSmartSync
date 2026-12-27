package org.avmedia.gshockGoogleSync.plugins

import org.avmedia.gshockGoogleSync.scratchpad.PluginScratchpadStorage
import org.avmedia.gshockGoogleSync.watch.WatchStore

/**
 * Keeps the phone's per-watch plugin switches ([PluginToggles]) and the watch's scratchpad in step. The phone copy is
 * what the app reads (also at start, with no watch connected, and for watches without a scratchpad). The watch's copy
 * wins at a connection, unless the phone has a change the watch did not get.
 */
class PluginSwitchSync(
    private val watchStore: WatchStore,
    private val toggles: PluginToggles,
    private val scratchpad: PluginScratchpadStorage,
    private val hasScratchpad: () -> Boolean,
    private val connected: () -> String?,
) {
    /** [watch] just connected. */
    suspend fun onConnected(watch: String) {
        if (!hasScratchpad()) return
        if (watchStore.get(watch, KEY_PENDING) == null && scratchpad.read()) {
            scratchpad.pluginIds.forEach { toggles.remember(it, scratchpad.isEnabled(it)) }
        } else {
            // A change made while away, or a reset scratchpad: the phone's copy goes to the watch.
            push(watch)
        }
    }

    /** The person changed a switch of [watch]: written now if it is connected, else at its next connection. */
    suspend fun push(watch: String) {
        watchStore.put(watch, KEY_PENDING, "yes")
        if (connected() != watch || !hasScratchpad()) return
        scratchpad.write(toggles::chosen)
        watchStore.delete(watch, KEY_PENDING)
    }

    companion object {
        const val KEY_PENDING = "plugins.switches_pending"
    }
}
