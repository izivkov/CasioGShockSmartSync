package org.avmedia.gshockapi.io

import java.util.Locale
import org.avmedia.gshockapi.casio.ConnectionKeepAlive

/**
 * The link shape asked of the watch at the end of a transfer (convoy `04 01 minLo minHi maxLo maxHi latLo latHi toLo toHi`):
 * the shape the watch idles in until the next transfer. Intervals in 1.25 ms units, [latency] in connection events,
 * [timeout] in 10 ms units. [DEFAULT] is 380 to 400 ms, latency 4, timeout 15 s.
 */
data class LinkIdleShape(val minInterval: Int, val maxInterval: Int, val latency: Int, val timeout: Int) {
    /** Why these values break the BLE limits, null when they keep them. */
    fun problem(): String? = when {
        minInterval !in INTERVAL_UNITS || maxInterval !in INTERVAL_UNITS -> "interval outside 7.5 ms to 4 s"
        minInterval > maxInterval -> "min interval over max interval"
        latency !in LATENCY -> "latency outside 0 to 499"
        timeout !in TIMEOUT_UNITS -> "timeout outside 100 ms to 32 s"
        // Supervision timeout (ms) over (1 + latency) x max interval (ms) x 2, in whole units: 10 t > (1 + L) x 1.25 max x 2.
        timeout * 4L <= (1L + latency) * maxInterval -> "timeout not over (1 + latency) x max interval x 2"
        else -> null
    }

    /** The convoy frame. */
    fun frame(): ByteArray = byteArrayOf(
        0x04, 0x01,
        lo(minInterval), hi(minInterval), lo(maxInterval), hi(maxInterval), lo(latency), hi(latency), lo(timeout), hi(timeout),
    )

    /** "380 to 400 ms, latency 4, timeout 15 s" */
    fun text(): String {
        val min = ms(minInterval)
        val max = ms(maxInterval)
        val interval = if (min == max) "$max ms" else "$min to $max ms"
        return interval + ", latency $latency, timeout " + String.format(Locale.US, "%.1f s", timeout / 100.0).replace(".0 s", " s")
    }

    /** True when a report of [intervalMs] and [latency] is this shape (the interval within its range, to the unit). */
    fun matches(intervalMs: Double, latency: Int): Boolean =
        latency == this.latency && intervalMs >= minInterval * 1.25 - 0.7 && intervalMs <= maxInterval * 1.25 + 0.7

    private fun ms(units: Int): String = String.format(Locale.US, "%.2f", units * 1.25).trimEnd('0').trimEnd('.')

    companion object {
        val INTERVAL_UNITS = 6..3200
        val LATENCY = 0..499
        val TIMEOUT_UNITS = 10..3200

        val DEFAULT = LinkIdleShape(0x130, 0x140, 4, 0x5DC)

        /** From ms (intervals rounded to 1.25 ms units, the timeout to 10 ms units). */
        fun ofMs(minMs: Double, maxMs: Double, latency: Int, timeoutMs: Double): LinkIdleShape =
            LinkIdleShape(Math.round(minMs / 1.25).toInt(), Math.round(maxMs / 1.25).toInt(), latency, Math.round(timeoutMs / 10.0).toInt())

        private fun lo(v: Int) = (v and 0xFF).toByte()
        private fun hi(v: Int) = ((v shr 8) and 0xFF).toByte()
    }
}

/**
 * Where the end-of-transfer link shape comes from: [shape] is asked each time the frame is built, so an app setting
 * changed between transfers is used by the next one. Values that break the BLE limits fall back to [LinkIdleShape.DEFAULT].
 */
object TransferEndLink {
    @Volatile var shape: () -> LinkIdleShape = { LinkIdleShape.DEFAULT }

    /**
     * The shape to ask now, checked; one log line says what is asked after [what] and whether it is the default.
     * [onAsked] hears the shape asked and its source ("default", "set", ...).
     */
    fun frame(
        what: String,
        log: (String) -> Unit = { ConnectionKeepAlive.log(it) },
        onAsked: (LinkIdleShape, String) -> Unit = { _, _ -> },
    ): ByteArray = resolve(what, log, onAsked).frame()

    /**
     * The set shape for the end points that ask nothing by default (a LifeLog read's END echo, the end of a settings
     * read): null while the setting is the default, and nothing logged then; a shape that breaks the BLE limits is not
     * asked (one line). Else one line "Link: idle shape asked after the [what]: ... (set)".
     */
    /** The set shape when it is not the default and keeps the BLE limits, else null; nothing logged. */
    fun wanted(): LinkIdleShape? {
        val wanted = runCatching { shape() }.getOrElse { LinkIdleShape.DEFAULT }
        return if (wanted == LinkIdleShape.DEFAULT || wanted.problem() != null) null else wanted
    }

    /** True while the setting is the default (or cannot be read): the end points that asked nothing ask nothing. */
    fun isDefault(): Boolean = runCatching { shape() }.getOrElse { LinkIdleShape.DEFAULT } == LinkIdleShape.DEFAULT

    fun setShape(what: String, log: (String) -> Unit = { ConnectionKeepAlive.log(it) }): LinkIdleShape? {
        val wanted = runCatching { shape() }.getOrElse { LinkIdleShape.DEFAULT }
        if (wanted == LinkIdleShape.DEFAULT) return null
        val problem = wanted.problem()
        if (problem != null) {
            log("Link: idle shape not asked after the $what: ${wanted.text()} refused: $problem")
            return null
        }
        log("Link: idle shape asked after the $what: ${wanted.text()} (set)")
        return wanted
    }

    fun resolve(
        what: String,
        log: (String) -> Unit = { ConnectionKeepAlive.log(it) },
        onAsked: (LinkIdleShape, String) -> Unit = { _, _ -> },
    ): LinkIdleShape {
        val wanted = runCatching { shape() }.getOrElse { LinkIdleShape.DEFAULT }
        val problem = wanted.problem()
        val used = if (problem == null) wanted else LinkIdleShape.DEFAULT
        val source = when {
            problem != null -> "default; ${wanted.text()} refused: $problem"
            used == LinkIdleShape.DEFAULT -> "default"
            else -> "set"
        }
        log("Link: idle shape asked after the $what: ${used.text()} ($source)")
        onAsked(used, if (problem != null) "default" else source)
        return used
    }
}
