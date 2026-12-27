package org.avmedia.gshockapi.io

import android.os.Build
import androidx.annotation.RequiresApi
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger
import org.avmedia.gshockapi.model.StepCounterData
import timber.log.Timber

/**
 * Keeps the blocks of a running LifeLog read outside memory. The watch does not send a block again once it was confirmed,
 * so what was confirmed must outlive the read, its caller and the process.
 */
interface LifeLogKeeper {
    /**
     * A whole, checked block of the read [read] of the watch [watch], called before it is confirmed to the watch.
     * [record] goes behind the read's earlier ones; [LifeLogKept.decode] reads them back. Quick: the watch waits for its
     * confirm meanwhile. After the watch's END was answered once more, with the record that says so ([LifeLogKept.end]).
     */
    fun confirmed(watch: String, read: String, record: ByteArray)

    /**
     * The read [read] ended without giving its data to the one who asked (the link dropped, the caller stopped waiting,
     * a time limit, an error): [data] is what its confirmed blocks hold. Called once, on any thread.
     */
    fun notGiven(watch: String, read: String, data: StepCounterData)
}

/** The app's [LifeLogKeeper] and the records it is given: the first names the zone and the setup answers, then one per block. */
@RequiresApi(Build.VERSION_CODES.O)
object LifeLogKept {
    /** Set by the app; null: the blocks are in memory only, and a read that is not given to its caller is dropped. */
    @Volatile var keeper: LifeLogKeeper? = null

    private const val START = 1
    private const val BLOCK = 2
    private const val END = 3

    /** The form of the records, in the first one: another one is not decoded. */
    private const val VERSION = 1
    private const val BULK_PREFIX: Byte = 0x05
    private const val NOT_ANNOUNCED = -1
    private val count = AtomicInteger()

    /**
     * A read's own name, never used twice. It says nothing about the order of the reads: the phone's clock in it can be set
     * back.
     */
    internal fun newRead(now: Long = System.currentTimeMillis()): String =
        "%013d-%06d-%s".format(java.util.Locale.ROOT, now, count.incrementAndGet() % 1_000_000, java.util.UUID.randomUUID().toString().take(8))

    /** A record: its length, then [write]. A process that ends in the middle of writing one leaves a short last record. */
    private fun record(write: DataOutputStream.() -> Unit): ByteArray {
        val body = ByteArrayOutputStream().also { DataOutputStream(it).write() }.toByteArray()
        return ByteArrayOutputStream().also { DataOutputStream(it).run { writeInt(body.size); write(body) } }.toByteArray()
    }

    /** The first record of a read: the records' form, the zone its times are given in and the setup answers. */
    fun start(zone: ZoneId, stepGoal: Int?, condition: ByteArray?): ByteArray = record {
        writeByte(START)
        writeByte(VERSION)
        writeUTF(zone.id)
        writeInt(stepGoal ?: -1)
        writeInt(condition?.size ?: -1)
        condition?.let { write(it) }
    }

    /** The block [index] of the announced [length] (null: not announced) with the bulk bytes of its [notifications]. */
    fun block(index: Int, length: Int?, notifications: List<ByteArray>): ByteArray = record {
        writeByte(BLOCK)
        writeInt(index)
        writeInt(length ?: NOT_ANNOUNCED)
        notifications.forEach { if (it.size > 1 && it[0] == BULK_PREFIX) write(it, 1, it.size - 1) }
    }

    /** The last record of a read whose END was answered: the watch sent all it had. */
    fun end(): ByteArray = record { writeByte(END) }

    /** What the [records] of one read hold, as a read that stopped early unless [end] is there; null without a whole LifeLog header. */
    fun decode(records: ByteArray): StepCounterData? = runCatching {
        var zone = ZoneId.systemDefault()
        var stepGoal: Int? = null
        var condition: ByteArray? = null
        val announced = LinkedHashMap<Int, Int>()
        val blocks = mutableListOf<ByteArray>()
        var ended = false
        val all = DataInputStream(ByteArrayInputStream(records))
        while (all.available() >= Int.SIZE_BYTES) {
            val size = all.readInt()
            if (size <= 0 || size > all.available()) break
            val r = DataInputStream(ByteArrayInputStream(ByteArray(size).also { all.readFully(it) }))
            when (r.readUnsignedByte()) {
                START -> {
                    val version = r.readUnsignedByte()
                    require(version == VERSION) { "records of form $version" }
                    zone = ZoneId.of(r.readUTF())
                    stepGoal = r.readInt().takeIf { it >= 0 }
                    condition = r.readInt().takeIf { it >= 0 }?.let { n -> ByteArray(n).also { r.readFully(it) } }
                }
                BLOCK -> {
                    val index = r.readInt()
                    r.readInt().takeIf { it != NOT_ANNOUNCED }?.let { announced[index] = it }
                    blocks += byteArrayOf(BULK_PREFIX) + ByteArray(r.available()).also { r.readFully(it) }
                }
                END -> ended = true
            }
        }
        if (H5600HealthDecoder.checksumFailure(blocks, announced) != null) null
        else H5600HealthDecoder.decodeEach(blocks, announced, zone, stepGoal, condition)?.copy(stoppedEarly = !ended)
    }.onFailure { Timber.w(it, "H5600: the kept blocks of a LifeLog read cannot be decoded") }.getOrNull()
}
