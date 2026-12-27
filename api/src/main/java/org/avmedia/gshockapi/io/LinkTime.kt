package org.avmedia.gshockapi.io

import CachedIOFunctional
import android.os.Build
import androidx.annotation.RequiresApi
import org.avmedia.gshockapi.ble.GetSetMode
import org.avmedia.gshockapi.casio.CasioConstants
import org.avmedia.gshockapi.casio.CasioTimeZoneHelper
import org.avmedia.gshockapi.casio.ConnectionKeepAlive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.avmedia.gshockapi.casio.Outcome
import org.avmedia.gshockapi.link.JobOutcome
import org.avmedia.gshockapi.link.WatchLink
import org.avmedia.gshockapi.log.SyncReport
import org.avmedia.gshockapi.utils.Utils
import timber.log.Timber
import java.time.Clock
import java.util.TimeZone

/**
 * The time of one link's watch: its time zone, its DST, world city and home time reads (`1D`, `1E`, `1F`, `24`) and the
 * time write (`09`). The reads and writes are command jobs on this link, the answers come from this link's watch only
 * ([routes]) and are kept in this link's cache. Made only by its [WatchLink].
 */
/** A time sync that did not get through: which read or write, and why. */
class TimeSyncFailed(message: String) : Exception(message)

/** A DST, world city or home time read that got no answer: the request failed or nothing came in time. */
class TimeReadFailed(message: String) : Exception(message)

@RequiresApi(Build.VERSION_CODES.O)
class LinkTime internal constructor(private val link: WatchLink) {
    private data class Zone(
        val id: String = TimeZone.getDefault().id,
        val casioZone: CasioTimeZoneHelper.CasioTimeZone = CasioTimeZoneHelper.findTimeZone(TimeZone.getDefault().id),
    )

    @Volatile private var zone = Zone()

    private val dstWatchState = LinkAnswer<String>()
    private val dstForWorldCities = LinkAnswer<String>()
    private val worldCities = LinkAnswer<String>()
    private val homeTime = LinkAnswer<String>()

    /** The answers of this link's watch to its time reads, by code. */
    val routes: Map<Int, (String) -> Unit> = mapOf(
        CasioConstants.CHARACTERISTICS.CASIO_DST_WATCH_STATE.code to ::onDstWatchState,
        CasioConstants.CHARACTERISTICS.CASIO_DST_SETTING.code to ::onDstForWorldCities,
        CasioConstants.CHARACTERISTICS.CASIO_WORLD_CITIES.code to ::onWorldCities,
        CasioConstants.CHARACTERISTICS.CASIO_HOME_TIME.code to ::onHomeTime,
    )

    fun onDstWatchState(data: String) = dstWatchState.complete(data)

    fun onDstForWorldCities(data: String) = dstForWorldCities.complete(data)

    fun onWorldCities(data: String) = worldCities.complete(data)

    fun onHomeTime(data: String) = homeTime.complete(data)

    fun setTimezone(timeZone: String) {
        zone = Zone(timeZone, CasioTimeZoneHelper.findTimeZone(timeZone))
    }

    val timeZone: String get() = zone.id

    /** The time zone this link writes, for the model-specific time code that needs more than the time (coordinates, DST rules). */
    val casioTimezone: CasioTimeZoneHelper.CasioTimeZone get() = zone.casioZone

    /**
     * A read for a screen or a value: it ends with [TimeReadFailed] when its request failed (no answer in 10 s, refused,
     * the link gone) or nothing came within [readLimitMs]. Before, it waited for ever and the screen kept "reading".
     * Its time limit ends only this read: it once failed whichever read waited on the same answer at that moment.
     */
    private suspend fun read(answer: LinkAnswer<String>, key: String): String =
        link.cache.request(key) { k ->
            kotlinx.coroutines.withTimeoutOrNull(readLimitMs) {
                answer.askOrFail { fail ->
                    val sent = link.command(GetSetMode.GET, IOFunctional.toCasioCmd(k))
                    sent.invokeOnCompletion { failureOf(sent)?.let { fail(TimeReadFailed("read ${k.uppercase()}: $it")) } }
                }
            } ?: throw TimeReadFailed("read ${k.uppercase()}: no answer within ${readLimitMs / 1000} s")
        }

    /** The longest a time sync waits for the app's clock to get ready ([WatchClock.prepare]); a test seam. */
    @Volatile internal var clockReadyLimitMs: Long = 10_000L

    /** The longest a public time read waits, behind other jobs and for its answer; a test seam. */
    @Volatile internal var readLimitMs: Long = 30_000L

    /** The longest a read of the time sync waits, behind other reads of the same register and for its answer; a test seam. */
    @Volatile internal var syncReadLimitMs: Long = 30_000L

    /**
     * A read of the time sync: when its request failed (no answer in 10 s, refused, the link gone) or nothing came
     * within [syncReadLimitMs] it ends with [TimeSyncFailed]. Before, it waited for ever, the time was never written on
     * that link, no line said so and every later sync waited behind it.
     */
    private suspend fun syncRead(answer: LinkAnswer<String>, key: String): String =
        link.cache.request(key) { k ->
            kotlinx.coroutines.withTimeoutOrNull(syncReadLimitMs) {
                answer.askOrFail { fail ->
                    val sent = link.command(GetSetMode.GET, IOFunctional.toCasioCmd(k))
                    sent.invokeOnCompletion { failureOf(sent)?.let { fail(TimeSyncFailed("read ${k.uppercase()}: $it")) } }
                }
            } ?: throw TimeSyncFailed("read ${k.uppercase()}: no answer within ${syncReadLimitMs / 1000} s")
        }

    /** Why a command did not get through, null when it did. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun failureOf(sent: kotlinx.coroutines.Deferred<JobOutcome<Outcome>>): String? =
        when (val out = runCatching { sent.getCompleted() }.getOrNull()) {
            is JobOutcome.Done -> if (out.value.ok) null else out.value.reason ?: "failed"
            is JobOutcome.Failed -> out.detail
            null -> "cancelled"
        }

    suspend fun requestDstWatchState(state: IO.DstState): String = read(dstWatchState, "1d0${state.state}")

    suspend fun requestDstForWorldCities(cityNumber: Int): String = read(dstForWorldCities, "1e0$cityNumber")

    suspend fun requestWorldCities(cityNumber: Int): String = read(worldCities, "1f0$cityNumber")

    suspend fun requestHomeTime(slot: Int): String = read(homeTime, "240$slot")

    private val setLock = Mutex()

    /** Runs [block] while no time sync runs on this link: a world city write never meets the sync's reads and writes. */
    internal suspend fun <T> exclusive(block: suspend () -> T): T = setLock.withLock { block() }

    /**
     * The DST, world city or home time values, then the time: what a time sync writes. One at a time on a link (the
     * setup's and the app's came together at a connection). It ends when the time write's result came, or with
     * [TimeSyncFailed] when a read or that write did not get through; each sync is one [SyncReport].
     */
    suspend fun set(timeMs: Long? = null, offset: Long? = null) {
        val started = System.currentTimeMillis()
        try {
            // The short interval while it runs: each read and write waits a connection event or two.
            link.fast.hold("time sync") { setLock.withLock {
                kotlinx.coroutines.coroutineScope {
                    // The app's clock gets ready (a network time that went stale) while the watch answers the reads.
                    val clockReady = if (timeMs == null) launch { prepareClock() } else null
                    // Off for now: the GMW-B5000 family's clock edit session around the DST and city writes (not yet confirmed on a watch).
                    val session = gmw() && GmwB5000.clockEditSession
                    if (session) writeFrame(GmwFrames.SESSION_BEGIN)
                    writeDST()
                    writeDSTForWorldCities()
                    // The H5600 family's place for the sunrise and sunset, where the vendor app writes it: before the city's name.
                    link.io.h5600Settings.writeLocationInTimeSync()
                    val info = link.watchInfo.info
                    if (info.hasWorldCities) {
                        writeWorldCities()
                    } else if (info.hasHomeTime) {
                        writeHomeTimes()
                    }
                    if (session) writeFrame(GmwFrames.SESSION_END)
                    clockReady?.join()
                    val written = if (timeMs != null) writeTime(timeMs) else writeTimeOnSecond { WatchClock.now() + (offset ?: 0L) }
                    written.await()
                    failureOf(written)?.let { throw TimeSyncFailed("time write: $it") }
                }
            } }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            SyncReport.report(SyncReport.TIME, false, System.currentTimeMillis() - started, e.message)
            throw e
        }
        SyncReport.report(SyncReport.TIME, true, System.currentTimeMillis() - started, null)
    }

    /**
     * A clock that fails to get ready never keeps the time from being written: the clock then gives what it has. One
     * that does not get ready within [clockReadyLimitMs] is given up, so a hook that hangs never holds the sync.
     */
    private suspend fun prepareClock() {
        try {
            if (kotlinx.coroutines.withTimeoutOrNull(clockReadyLimitMs) { WatchClock.prepare(); true } == null) {
                Timber.w("Time sync: the clock was not ready within %d ms, the time is written from the clock as it is", clockReadyLimitMs)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            Timber.w("Time sync: the clock was not made ready (%s)", e.javaClass.simpleName)
        }
    }

    /** How long this watch takes to acknowledge a write, measured on this sync's own writes: the lead of the time write. */
    val lead = WriteLead()

    /** The time write (`09 ...`) of [timeMs] in this link's time zone; its result says whether it reached the watch. */
    fun writeTime(timeMs: Long): kotlinx.coroutines.Deferred<JobOutcome<Outcome>> {
        val adjusted = TimeIOFunctional.adjustTimeForDSTAndConvert(timeMs, zone.casioZone)
        return link.command(GetSetMode.SET, TimeIOFunctional.buildTimeCommand(adjusted))
    }

    /**
     * The time write of the clock [now], compensated for the way to the watch. The frame is made when its turn comes
     * (asked behind the DST and city writes, it once carried the time of the asking), stamped [lead] ahead and sent so
     * that it lands on a whole second ([stampOnSecond]): the frame's fraction is then zero, which is right whether the
     * watch applies the fraction or starts its second at the frame. The date and time are those of the instant in this
     * link's zone as they are (nothing is added in summer time: the zone's rules already hold it). A write that got
     * through is told to [WatchClock.written].
     */
    fun writeTimeOnSecond(now: () -> Long): kotlinx.coroutines.Deferred<JobOutcome<Outcome>> {
        var stamp: TimeStamp? = null
        var leadMs = 0L
        var ackMs: Long? = null
        val sent = link.command(GetSetMode.SET, CasioConstants.CHARACTERISTICS.CASIO_CURRENT_TIME.code, onAck = { ackMs = it; lead.add(it) }) {
            leadMs = lead.ms()
            val s = stampOnSecond(now, leadMs).also { stamp = it }
            TimeIOFunctional.buildTimeCommand(java.time.LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(s.ms), zone.casioZone.zoneId))
        }
        sent.invokeOnCompletion {
            val s = stamp ?: return@invokeOnCompletion
            if (failureOf(sent) == null) {
                runCatching { WatchClock.written?.invoke(TimeWrite(link.key, s.ms, leadMs, s.onSecond, ackMs)) }
            }
        }
        return sent
    }

    /** A write of this sync; how long the watch took to acknowledge it feeds [lead]. */
    private fun write(value: String) {
        val data = IOFunctional.toCasioCmd(Utils.toCompactString(value))
        link.command(GetSetMode.SET, data.firstOrNull()?.toInt() ?: 0, onAck = lead::add) { data }
    }

    /** A frame of this sync as it is (the clock edit session). */
    private fun writeFrame(frame: ByteArray) {
        link.command(GetSetMode.SET, frame[0].toInt() and 0xFF, onAck = lead::add) { frame.copyOf() }
    }

    /** This link's watch is of the GMW-B5000 family ([GmwB5000]). */
    private fun gmw(): Boolean = GmwB5000.matches(link.watchInfo.name)

    suspend fun writeDST() {
        val z = zone.casioZone
        val states = listOf(IO.DstState.ZERO, IO.DstState.TWO, IO.DstState.FOUR)
        for (i in 0 until minOf(link.watchInfo.info.dstCount, states.size)) {
            val value = syncRead(dstWatchState, "1d0${states[i].state}")
            val dst = TimeIOFunctional.calculateDSTValue(z)
            // A GMW-B5000 family watch keeps the bits of its DST byte the sync does not set (read, change bits 0 and 1, write).
            write(if (i != 0) value else if (gmw()) GmwFrames.setDstKeepingBits(value, dst) else DstWatchStateIOFunctional.setDST(value, dst))
        }
    }

    suspend fun writeDSTForWorldCities() {
        val z = zone.casioZone
        for (i in 0 until minOf(link.watchInfo.info.worldCitiesCount, CITIES)) {
            val value = dstSettingRead(i)
            write(if (i == 0) DstForWorldCitiesIOFunctional.setDST(value, z) else value)
            Timber.i("writeDSTForWorldCities: $i")
        }
    }

    /**
     * The `1E` answer of clock [i]. The H5600 family answers `1E` reads in turn (clock 0, clock 1, then a refusal),
     * whichever clock was asked: an answer of another clock or the refusal is asked again, at most [DST_SETTING_TRIES]
     * times, so clock 0's home DST never lands on another clock's frame.
     */
    private suspend fun dstSettingRead(i: Int): String {
        val key = "1e0$i"
        var last: TimeSyncFailed? = null
        repeat(DST_SETTING_TRIES) {
            val value = try {
                syncRead(dstForWorldCities, key)
            } catch (e: TimeSyncFailed) {
                last = e
                link.cache.remove(key)
                ConnectionKeepAlive.log("time update: ${key.uppercase()} refused or not answered, asked again (the watch may answer 1E in turn)")
                return@repeat
            }
            val clock = runCatching { Utils.toIntArray(value).getOrNull(1) }.getOrNull()
            if (clock == i) return value
            link.cache.remove(key)
            ConnectionKeepAlive.log("time update: ${key.uppercase()} answered with clock $clock (the watch answers 1E in turn), asked again")
        }
        throw last ?: TimeSyncFailed("read ${key.uppercase()}: the watch did not answer clock $i")
    }

    suspend fun writeWorldCities() {
        for (i in 0 until minOf(link.watchInfo.info.worldCitiesCount, CITIES)) {
            val value = if (i == 0) homeCity() else syncRead(worldCities, "1f0$i")
            write(value)
            Timber.i("writeWorldCities: $i")
        }
    }

    /** City 0 is the home city: the name of this link's time zone, not what the watch had. */
    private fun homeCity(): String {
        val encoded = WorldCitiesIOFunctional.encodeAndPad(WorldCitiesIOFunctional.parseCity(zone.id)!!, 0)
        link.cache.remove(CachedIOFunctional.createKey(encoded))
        return encoded
    }

    suspend fun writeHomeTimes() {
        for (i in 0 until link.watchInfo.info.worldCitiesCount) {
            write(syncRead(homeTime, "240$i"))
            Timber.i("writeHomeTimes: $i")
        }
    }

    private companion object {
        /** The watch has six clocks: the home clock and five world clocks. */
        const val CITIES = 6

        /** Reads of a `1E` clock before the sync gives up: two clocks and the refusal that ends a round. */
        const val DST_SETTING_TRIES = 3
    }
}
