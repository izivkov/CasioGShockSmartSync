package org.avmedia.gshockapi.driver

import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.flow.StateFlow
import org.avmedia.gshockapi.WatchApi
import org.avmedia.gshockapi.io.SettingWriteResult
import org.avmedia.gshockapi.link.LinkState
import org.avmedia.gshockapi.link.WatchLink

/**
 * The engine side a driver sees: one connected watch. Every call here is a job on that watch's one job queue, so two
 * calls never run at the same time on the wire, whoever asks. A driver never reaches the GATT any other way.
 */
interface WatchConnection {
    /** The advertised name ("CASIO GBX-H5600"). */
    val name: String

    val state: StateFlow<LinkState>

    /** The answer to the default request of [code], code first; null when the watch did not answer or refused. */
    suspend fun readFrame(code: Int): ByteArray?

    /**
     * Checked read-modify-write: [change] may touch only the frame bytes in [touched]; written, then read back and
     * compared ([matches]) with what the watch should answer ([expectedBack]).
     */
    suspend fun modify(
        code: Int,
        touched: Set<Int>,
        expectedBack: (before: ByteArray, written: ByteArray) -> ByteArray = { _, written -> written },
        matches: (back: ByteArray, expected: ByteArray) -> Boolean = { back, expected -> back.contentEquals(expected) },
        change: (ByteArray) -> ByteArray?,
    ): SettingWriteResult
}

/**
 * The engine's connection on today's per-watch link: reads and writes go through the link's settings reader, which
 * queues them as jobs ([org.avmedia.gshockapi.link.WatchJobQueue]); the reconnect and keep-connected policy stay the link's.
 * [api] is for code drivers that hand a step over to the existing protocol code.
 */
@RequiresApi(Build.VERSION_CODES.O)
class LinkConnection(private val link: WatchLink) : WatchConnection {
    override val name: String get() = link.watchInfo.name

    /** The key of this watch's link (its address). */
    val key: String get() = link.key
    override val state: StateFlow<LinkState> get() = link.state
    val api: WatchApi get() = link.api

    /** The button of this connection, as its enum name. */
    fun button(): String = link.button.get().name

    /** The raw kind of this connection (the 0x10 answer), null while it is not known. */
    fun connectionKind(): Int? = link.button.getConnectionKind()

    override suspend fun readFrame(code: Int): ByteArray? {
        link.checkTracked()
        return link.rawSettings.readFrame(code)
    }

    override suspend fun modify(
        code: Int,
        touched: Set<Int>,
        expectedBack: (before: ByteArray, written: ByteArray) -> ByteArray,
        matches: (back: ByteArray, expected: ByteArray) -> Boolean,
        change: (ByteArray) -> ByteArray?,
    ): SettingWriteResult {
        link.checkTracked()
        return link.rawSettings.modifySafe(code, touched, expectedBack, matches, change)
    }
}
