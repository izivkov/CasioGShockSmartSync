package org.avmedia.gshockGoogleSync.scratchpad

import io.mockk.mockk
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginScratchpadStorageTest {
    @Test fun pluginStatesEncodeAndDecodeCorrectly() {
        val manager = mockk<ScratchpadManager>(relaxed = true)
        val storage = PluginScratchpadStorage(manager)

        // Initially all plugins are off (false)
        assertFalse(storage.isEnabled("home_assistant"))
        storage.setEnabled("home_assistant", true)
        assertTrue(storage.isEnabled("home_assistant"))

        val encoded = storage.encode()
        val storage2 = PluginScratchpadStorage(manager)
        storage2.decode(encoded)

        assertTrue(storage2.isEnabled("home_assistant"))
        assertFalse(storage2.isEnabled("health_connect"))
    }
}
