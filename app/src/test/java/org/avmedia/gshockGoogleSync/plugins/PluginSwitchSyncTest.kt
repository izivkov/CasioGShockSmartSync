package org.avmedia.gshockGoogleSync.plugins

import io.mockk.confirmVerified
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.avmedia.gshockGoogleSync.scratchpad.PluginScratchpadStorage
import org.avmedia.gshockGoogleSync.watch.KeyValueStore
import org.avmedia.gshockGoogleSync.watch.WatchStore
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginSwitchSyncTest {
    private class Mem : KeyValueStore {
        val m = HashMap<String, String>()
        override fun get(key: String) = m[key]
        override fun put(key: String, value: String) { m[key] = value }
        override fun delete(key: String) { m.remove(key) }
        override fun keys(): Set<String> = m.keys.toSet()
    }

    private val watch = "gshock-aaaaaaaaaa01"

    private fun toggles(mem: Mem) = PluginToggles(mem) { id ->
        WatchStorage(mem, WatchStore(mem), PluginNamespaces.perWatchPrefixOf(id), watch)
    }

    @Test fun withoutAScratchpadTheSelectionIsKeptInTheWatchStore() = runBlocking {
        val mem = Mem()
        val scratchpad = mockk<PluginScratchpadStorage>()
        val t = toggles(mem)
        val sync = PluginSwitchSync(WatchStore(mem), t, scratchpad, hasScratchpad = { false }, connected = { watch })

        t.set("trmnl", true)
        sync.push(watch)
        sync.onConnected(watch)

        // New objects on the same store, as after an app restart.
        assertTrue(toggles(mem).isOn("trmnl", default = false))
        assertTrue(WatchStore(mem).get(watch, "plugin.trmnl.host.enabled") != null)

        t.set("trmnl", false)
        assertFalse(toggles(mem).isOn("trmnl", default = false))

        // The scratchpad was never touched.
        confirmVerified(scratchpad)
    }
}
