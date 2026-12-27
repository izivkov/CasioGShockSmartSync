package org.avmedia.gshockGoogleSync.scratchpad

import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.ceil

/**
 * Manages storage of plugin toggle states in the watch scratchpad.
 */
@Singleton
class PluginScratchpadStorage @Inject constructor(
    private val manager: ScratchpadManager
) : ScratchpadClient {

    private val pluginIds = listOf("home_assistant", "health_connect", "trmnl")
    private val pluginStates = BooleanArray(pluginIds.size) { false }

    init {
        manager.register(this)
    }

    override fun getBitSize(): Int = pluginIds.size

    override fun decode(data: ByteArray) {
        pluginIds.forEachIndexed { index, _ ->
            val byteIndex = index / 8
            val bitPos = index % 8
            if (byteIndex < data.size) {
                pluginStates[index] = (data[byteIndex].toInt() shr bitPos) and 1 == 1
            }
        }
    }

    override fun encode(): ByteArray {
        val resultSize = ceil(getBitSize().toDouble() / 8.0).toInt()
        val result = ByteArray(resultSize)

        pluginIds.forEachIndexed { index, _ ->
            val byteIndex = index / 8
            val bitPos = index % 8
            if (byteIndex < result.size) {
                var currentByte = result[byteIndex].toInt()
                if (pluginStates[index]) {
                    currentByte = currentByte or (1 shl bitPos)
                } else {
                    currentByte = currentByte and (1 shl bitPos).inv()
                }
                result[byteIndex] = currentByte.toByte()
            }
        }
        return result
    }

    fun isEnabled(pluginId: String): Boolean {
        val idx = pluginIds.indexOf(pluginId)
        return if (idx >= 0) pluginStates[idx] else true
    }

    fun setEnabled(pluginId: String, enabled: Boolean) {
        val idx = pluginIds.indexOf(pluginId)
        if (idx >= 0) {
            pluginStates[idx] = enabled
        }
    }

    suspend fun save() = manager.save()
    suspend fun load() = manager.load()
}
