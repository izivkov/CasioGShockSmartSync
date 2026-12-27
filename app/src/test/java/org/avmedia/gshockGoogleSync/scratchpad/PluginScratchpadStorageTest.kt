package org.avmedia.gshockGoogleSync.scratchpad

import io.mockk.mockk
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginScratchpadStorageTest {
    @Test fun pluginStatesEncodeAndDecodeCorrectly() {
        val manager = mockk<ScratchpadManager>(relaxed = true)
        fun create() = PluginScratchpadStorage(manager, mockk(), mockk(), mockk(), mockk())
        val storage = create()

        // Initially all plugins are off (false)
        assertFalse(storage.isEnabled("home_assistant_mqtt"))
        storage.setEnabled("home_assistant_mqtt", true)
        assertTrue(storage.isEnabled("home_assistant_mqtt"))

        val encoded = storage.encode()
        val storage2 = create()
        storage2.decode(encoded)

        assertTrue(storage2.isEnabled("home_assistant_mqtt"))
        assertFalse(storage2.isEnabled("health_connect"))
    }

    @Test fun anUnknownPluginIsOff() {
        val storage = PluginScratchpadStorage(mockk(relaxed = true), mockk(), mockk(), mockk(), mockk())
        assertFalse(storage.isEnabled("something_else"))
    }
}
