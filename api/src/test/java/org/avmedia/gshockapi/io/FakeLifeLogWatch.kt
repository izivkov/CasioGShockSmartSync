package org.avmedia.gshockapi.io

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.avmedia.gshockapi.casio.CasioConstants
import org.avmedia.gshockapi.casio.WatchChannel
import org.avmedia.gshockapi.casio.WatchLink
import org.avmedia.gshockapi.casio.WatchTransport
import org.avmedia.gshockapi.log.LibraryLog
import org.avmedia.gshockapi.log.LibraryLogSink
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * A made-up DW-H5600 for the LifeLog read: it answers the setup reads, the polls and the handshake, then sends the header
 * block (1234 steps) and confirms it (`07 2E 00`), and announces one more block (`50`, 64 bytes).
 *
 * [notReady]: the answers to the first polls, before `00 00 00` (ready); [silentPolls]: it never answers ready.
 * [confirmHeader] false: it goes silent after the first fragment of the header, before any confirm.
 * [stopAfterHeader]: it goes silent after one fragment of block `50`; otherwise it sends the block and ends with END.
 */
internal class FakeLifeLogWatch(
    private val confirmHeader: Boolean = true,
    private val stopAfterHeader: Boolean = true,
    private val notReady: List<List<Int>> = emptyList(),
    private val silentPolls: Boolean = false,
) : WatchTransport {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val starts = AtomicInteger()
    val polls = AtomicInteger()

    @Volatile private var sixSeen = 0

    private fun later(block: () -> Unit) {
        scope.launch {
            delay(EVENT_MS)
            block()
        }
    }

    private fun hex(b: List<Int>) = b.joinToString(" ") { "%02X".format(it) }

    private fun status(bytes: List<Int>) {
        WatchLink.onNotification(CasioConstants.CASIO_ALL_FEATURES_CHARACTERISTIC_UUID, hex(bytes))
        if (H5600HealthIO.isAwaitingSetupReply()) H5600HealthIO.onStatus(hex(bytes))
    }

    private fun convoy(b: List<Int>) = H5600HealthIO.onConvoy(hex(b))

    private fun drsp(vararg b: Int) = H5600HealthIO.onDrsp(hex(b.toList()))

    /** A block as it goes over the air: every byte inverted, its CRC-16/KERMIT behind it (low byte first). */
    private fun onAir(block: IntArray): List<Int> {
        val air = block.map { it xor 0xFF }
        val crc = WorkoutCodec.crc16Kermit(ByteArray(air.size) { air[it].toByte() })
        return air + listOf(crc and 0xFF, crc shr 8)
    }

    private fun header(): IntArray =
        IntArray(HEADER) { 0 }.also {
            it[1] = 0x0F
            it[5] = 26
            it[6] = 11
            it[7] = 27
            it[8] = 1
            it[14] = 0xD2
            it[15] = 0x04 // 1234 steps
        }

    override suspend fun write(
        channel: WatchChannel,
        frame: ByteArray,
    ): Boolean {
        delay(EVENT_MS)
        val f = frame.map { it.toInt() and 0xFF }
        when (channel) {
            WatchChannel.READ_REQUEST ->
                later {
                    status(if (f[0] == 0x28) listOf(0x28, 0x06, 0x18, 0, 0, 0xFA, 0, 0, 0, 0) else listOf(f[0], 0x40, 0x1F) + List(17) { 0 })
                }

            WatchChannel.DATA_REQUEST ->
                when {
                    f[0] == 0x00 && f[1] == 0x2E && f[2] == 0xFF ->
                        if (sixSeen >= 2) {
                            starts.incrementAndGet()
                            later { drsp(0x00, 0x2E, 0x00, HEADER, 0, 0) }
                        }

                    f[0] == 0x00 && f[1] == 0x2E && f[2] == 0x00 ->
                        later {
                            val air = onAir(header())
                            convoy(listOf(0x05) + air.take(19))
                            if (confirmHeader) {
                                convoy(listOf(0x05) + air.drop(19))
                                drsp(0x07, 0x2E, 0x00, HEADER, 0, 0)
                            }
                        }

                    f[0] == 0x07 && f[1] == 0x2E && f[2] == 0x00 -> later { drsp(0x00, 0x2E, 0x50, 0x40, 0, 0) }

                    f[0] == 0x00 && f[1] == 0x2E && f[2] == 0x50 ->
                        later {
                            if (stopAfterHeader) {
                                // The open block: one fragment, then nothing more.
                                convoy(listOf(0x05) + List(19) { 0xAA })
                            } else {
                                onAir(IntArray(0x40)).chunked(19).forEach { convoy(listOf(0x05) + it) }
                                drsp(0x07, 0x2E, 0x50, 0x40, 0, 0)
                            }
                        }

                    f[0] == 0x07 && f[1] == 0x2E && f[2] == 0x50 -> later { drsp(0x04, 0x2E, 0, 0, 0, 0) }
                }

            WatchChannel.CONVOY ->
                when {
                    f.size == 3 && f.all { it == 0 } -> {
                        val n = polls.getAndIncrement()
                        if (!silentPolls) later { convoy(notReady.getOrNull(n) ?: listOf(0, 0, 0)) }
                    }

                    f[0] == 0x04 -> later { convoy(listOf(0x04, 0x00)) }

                    f[0] == 0x06 -> {
                        sixSeen++
                        later { convoy(listOf(0x06, 0xFA, 0, 2, 0, 0, 0, 0, 0)) }
                    }
                }

            else -> Unit
        }
        return true
    }

    companion object {
        const val EVENT_MS = 5L
        const val HEADER = 20
    }
}

/** The library's log lines of a test, in order. */
internal class CapturedLog : LibraryLogSink {
    val lines: MutableList<String> = Collections.synchronizedList(mutableListOf())

    override fun log(
        source: LibraryLog.Source,
        text: String,
    ) {
        lines += text
    }

    fun snapshot(): List<String> = synchronized(lines) { lines.toList() }
}
