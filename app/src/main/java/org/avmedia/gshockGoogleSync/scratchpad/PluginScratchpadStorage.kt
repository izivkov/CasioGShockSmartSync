package org.avmedia.gshockGoogleSync.scratchpad

import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.ceil

/**
 * Manages storage of plugin toggle states in the watch scratchpad.
 */
@Singleton
class PluginScratchpadStorage @Inject constructor(
    private val manager: ScratchpadManager,
    // Not used, but the bit offset of this client depends on all the clients before it being registered.
    @Suppress("UNUSED_PARAMETER") alarmNames: AlarmNameStorage,
    @Suppress("UNUSED_PARAMETER") actions: ActionsStorage,
    @Suppress("UNUSED_PARAMETER") timeSettings: TimeSettingsStorage,
    @Suppress("UNUSED_PARAMETER") events: EventStorage,
) : ScratchpadClient {

    /** One bit each, in this order: only ever append. */
    val pluginIds = listOf("home_assistant_mqtt", "health_connect", "trmnl")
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
        return idx >= 0 && pluginStates[idx]
    }

    fun setEnabled(pluginId: String, enabled: Boolean) {
        val idx = pluginIds.indexOf(pluginId)
        if (idx >= 0) {
            pluginStates[idx] = enabled
        }
    }

    /** Reads the connected watch's bits; false when its scratchpad was reset, so it holds no selection. */
    suspend fun read(): Boolean = manager.read(this)

    /** Writes [choice] to the connected watch, leaving the other clients' bits as they are. */
    suspend fun write(choice: (String) -> Boolean) =
        manager.write(this) { pluginIds.forEach { setEnabled(it, choice(it)) } }
}
