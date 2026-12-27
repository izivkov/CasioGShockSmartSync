package org.avmedia.gshockapi.ble

import java.util.UUID

/**
 * The GATT table of the link as one log line, and the standard Bluetooth Heart Rate Service (0x180D, measurement 0x2A37)
 * when a watch has it. The watches seen so far do not: the table line of each connection says so. When one has it,
 * its measurement is subscribed only while a stream is wanted ([Watch.stream]; a link that comes back meanwhile
 * subscribes it in its setup) and each value goes to that watch's own [Watch.measurements] and [Watch.sink] (bpm,
 * received at); it never reaches the watch protocol. Each watch's state is its link's [Watch].
 */
object StandardHeartRate {
    val SERVICE: UUID = UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb")
    val MEASUREMENT: UUID = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb")

    /**
     * Every watch's measurements and presence, for an app that follows one watch only. Each watch has its own
     * ([org.avmedia.gshockapi.link.WatchLink.heartRate]); with several watches these mix them.
     */
    @Deprecated("Every watch's at once: use a link's own heartRate (WatchApi.heartRate).")
    @Volatile var sink: ((Int, Long) -> Unit)? = null

    @Deprecated("Every watch's at once: use a link's own heartRate (WatchApi.heartRate).")
    @Volatile var onPresence: ((Boolean) -> Unit)? = null

    /** Whether a link made from now on wants the stream from its start (the last [stream] over all watches). */
    @Volatile internal var wantedByDefault: Boolean = false
        private set

    /** True when any watch's GATT table has [SERVICE]. */
    @Deprecated("Every watch's at once: use a link's own heartRate.present.")
    val present: Boolean get() = links().any { it.heartRate.present }

    /** True while the stream is wanted on every watch ([stream]). */
    @Deprecated("Every watch's at once: use a link's own heartRate.wanted.")
    val wanted: Boolean get() = wantedByDefault

    /** Starts or stops the stream on every watch with a link, and on each one that connects later; true when any took it. */
    @Deprecated("Every watch's at once: use a link's own heartRate.stream(on).")
    suspend fun stream(on: Boolean): Boolean {
        wantedByDefault = on
        var any = false
        for (l in links()) if (l.heartRate.stream(on)) any = true
        return any
    }

    @Suppress("DEPRECATION")
    private fun links(): List<org.avmedia.gshockapi.link.WatchLink> = Connection.links.all() + org.avmedia.gshockapi.casio.WatchLink.single

    /**
     * The standard heart rate of one watch: its presence, whether its stream is wanted, and its measurements. Held by
     * that watch's link; another watch's values never reach it.
     */
    class Watch internal constructor() {
        /** True when this watch's GATT table has [SERVICE] (set at every service discovery). */
        @Volatile var present: Boolean = false
            private set

        /** Each measurement of this watch: bpm and the phone time it came. */
        @Volatile var sink: ((Int, Long) -> Unit)? = null

        /** Told [present] at every service discovery of this watch. */
        @Volatile var onPresence: ((Boolean) -> Unit)? = null

        private val flow = kotlinx.coroutines.flow.MutableSharedFlow<Pair<Int, Long>>(extraBufferCapacity = 64)

        /** This watch's measurements as a flow: bpm and the phone time it came. */
        val measurements: kotlinx.coroutines.flow.SharedFlow<Pair<Int, Long>> = flow

        /** True while the app wants this watch's measurement (from [stream] on until [stream] off). */
        @Suppress("DEPRECATION")
        @Volatile var wanted: Boolean = wantedByDefault
            private set

        /** This watch's connection's way to turn the measurement's notifications on or off; set by its manager. */
        @Volatile internal var control: (suspend (Boolean) -> Boolean)? = null

        /**
         * Starts or stops this watch's stream. Kept as [wanted] whatever the link does now, so a link that comes back
         * subscribes it again; true when the connection took the change (false while not connected or without the service).
         */
        suspend fun stream(on: Boolean): Boolean {
            wanted = on
            if (!present) return false
            return runCatching { control?.invoke(on) ?: false }.getOrDefault(false)
        }

        /** The notifying characteristics this watch's setup subscribes: the measurement only while [wanted]. */
        fun subscribable(notifiable: List<UUID>): List<UUID> = if (wanted) notifiable else notifiable.filter { it != MEASUREMENT }

        /** A service discovery of this watch found [services]: remembers whether the heart rate service is there. */
        @Suppress("DEPRECATION")
        fun onDiscovery(services: List<Service>) {
            present = services.any { it.uuid == SERVICE }
            runCatching { onPresence?.invoke(present) }
            runCatching { StandardHeartRate.onPresence?.invoke(present) }
        }

        /** A notification of [MEASUREMENT] of this watch at [now]. */
        @Suppress("DEPRECATION")
        fun onMeasurement(data: ByteArray, now: Long) {
            val v = bpm(data) ?: return
            flow.tryEmit(v to now)
            runCatching { sink?.invoke(v, now) }
            runCatching { StandardHeartRate.sink?.invoke(v, now) }
        }
    }

    /** One service of the table: its UUID and each characteristic with its property names. */
    data class Service(val uuid: UUID, val characteristics: List<Pair<UUID, List<String>>>)


    /** "1800: 2a00 READ, 2a01 READ; 26eb000d: 26eb0023 WRITE|NOTIFY; heart rate service 180d: no". */
    fun tableLine(services: List<Service>): String =
        services.joinToString("; ") { s ->
            short(s.uuid) + ": " + s.characteristics.joinToString(", ") { (c, props) -> short(c) + " " + props.joinToString("|").ifEmpty { "-" } }.ifEmpty { "-" }
        } + "; heart rate service 180d: " + if (services.any { it.uuid == SERVICE }) "yes" else "no"

    /** A 16-bit UUID of the Bluetooth base as its 4 hex digits, any other as its first 8. */
    fun short(uuid: UUID): String {
        val s = uuid.toString()
        return if (s.startsWith("0000") && s.endsWith("-0000-1000-8000-00805f9b34fb")) s.substring(4, 8) else s.substring(0, 8)
    }

    /** The bpm of a measurement (flags bit 0: 16-bit value); null when too short or 0. */
    fun bpm(data: ByteArray): Int? {
        if (data.size < 2) return null
        val wide = data[0].toInt() and 0x01 != 0
        val v = if (wide) {
            if (data.size < 3) return null
            (data[1].toInt() and 0xFF) or ((data[2].toInt() and 0xFF) shl 8)
        } else data[1].toInt() and 0xFF
        return v.takeIf { it > 0 }
    }
}
