package org.avmedia.gshockapi.io

import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CompletableDeferred
import org.avmedia.gshockapi.ble.GetSetMode
import org.avmedia.gshockapi.casio.CasioConstants
import org.avmedia.gshockapi.model.ExerciseProfile
import org.avmedia.gshockapi.utils.Utils
import org.json.JSONObject

@RequiresApi(Build.VERSION_CODES.O)
object ExerciseIO {
    private const val OPCODE = 0x2D
    private const val PAYLOAD_SIZE = 10

    /** Kept for the single-watch API's callers; each watch's state is its [LinkExercise]'s. */
    data class State(
        val deferredResult: CompletableDeferred<ExerciseProfile>? = null,
        val lastProfile: ExerciseProfile = ExerciseProfile(),
    )

    fun encode(profile: ExerciseProfile): ByteArray {
        val stepGoalBytes = toBcdLe(profile.stepGoal, 4)
        val heightBytes = invert(toBcdLe(profile.height, 2))
        val weightBytes = invert(toBcdLe(profile.weight, 2))

        val payload = ByteArray(1 + 1 + stepGoalBytes.size + heightBytes.size + weightBytes.size)
        payload[0] = OPCODE.toByte()
        payload[1] = 0
        stepGoalBytes.copyInto(payload, 2)
        heightBytes.copyInto(payload, 2 + stepGoalBytes.size)
        weightBytes.copyInto(payload, 2 + stepGoalBytes.size + heightBytes.size)
        return payload
    }

    /** The profile in [payload]; null when it is not a `2D` answer or too short to hold one. */
    fun decode(payload: ByteArray): ExerciseProfile? {
        if (payload.size < PAYLOAD_SIZE || payload[0].toInt() != OPCODE) return null
        val stepGoal = bcdLe(payload.copyOfRange(2, 6))
        val height = bcdLe(invert(payload.copyOfRange(6, 8)))
        val weight = bcdLe(invert(payload.copyOfRange(8, 10)))
        return ExerciseProfile(stepGoal = stepGoal, height = height, weight = weight)
    }

    fun toJson(profile: ExerciseProfile): JSONObject =
        JSONObject()
            .put("stepGoal", profile.stepGoal)
            .put("height", profile.height)
            .put("weight", profile.weight)

    @Suppress("DEPRECATION")
    private val one: LinkExercise get() = org.avmedia.gshockapi.casio.WatchLink.single.io.exercise

    /** The single-watch link's read: each watch's own is `link.io.exercise`. */
    suspend fun request(): ExerciseProfile = one.request()

    fun set(profile: ExerciseProfile) = one.set(profile)

    fun sendToWatch(message: String) = one.sendToWatch(message)

    fun sendToWatchSet(message: String) = one.sendToWatchSet(message)

    fun onReceived(data: String) = one.onReceived(data)

    internal fun toBcdLe(
        value: Int,
        length: Int,
    ): ByteArray {
        var remaining = value.coerceAtLeast(0)
        val output = ByteArray(length)
        for (index in 0 until length) {
            val current = remaining % 100
            remaining /= 100
            val packed = ((current / 10) * 16) + (current % 10)
            output[index] = packed.toByte()
        }
        return output
    }

    internal fun bcdLe(bytes: ByteArray): Int {
        var total = 0
        var multiplier = 1
        for (byte in bytes) {
            val unsignedValue = if (byte.toInt() < 0) byte.toInt() + 256 else byte.toInt()
            val highDigit = unsignedValue / 16
            val lowDigit = unsignedValue % 16
            total += ((highDigit * 10) + lowDigit) * multiplier
            multiplier *= 100
        }
        return total
    }

    internal fun invert(bytes: ByteArray): ByteArray {
        val output = ByteArray(bytes.size)
        for (index in bytes.indices) {
            val unsignedValue = if (bytes[index].toInt() < 0) bytes[index].toInt() + 256 else bytes[index].toInt()
            output[index] = (255 - unsignedValue).toByte()
        }
        return output
    }
}

/**
 * One link's exercise profile (`2D`): its read, its write and the last profile it saw, apart from every other watch's.
 * Made only by its link's [LinkIO].
 */
@RequiresApi(Build.VERSION_CODES.O)
class LinkExercise internal constructor(private val link: org.avmedia.gshockapi.link.WatchLink) {
    private companion object {
        const val CACHE_KEY = "GET_EXERCISE_PROFILE"
    }

    /** The longest [request] waits for the answer; a test seam. */
    @Volatile internal var limitMs: Long = LinkAnswer.ASK_LIMIT_MS

    private data class State(
        val deferredResult: CompletableDeferred<ExerciseProfile>? = null,
        val lastProfile: ExerciseProfile = ExerciseProfile(),
    )

    private var state = State()

    suspend fun request(): ExerciseProfile =
        link.cache.request(CACHE_KEY) {
            val deferred = CompletableDeferred<ExerciseProfile>()
            synchronized(this) {
                state = state.copy(deferredResult = deferred)
            }
            link.command(GetSetMode.GET, Utils.byteArray(CasioConstants.CHARACTERISTICS.CASIO_SETTING_FOR_EXERCISE.code.toByte()))
            try {
                kotlinx.coroutines.withTimeoutOrNull(limitMs) { deferred.await() }
                    ?: throw WatchAnswerFailed("read 2D: no answer within ${limitMs / 1000} s")
            } finally {
                synchronized(this) { if (state.deferredResult === deferred) state = state.copy(deferredResult = null) }
            }
        }

    fun set(profile: ExerciseProfile) {
        synchronized(this) {
            state = state.copy(lastProfile = profile)
        }
        link.cache.set(CACHE_KEY) {
            link.command(GetSetMode.SET, ExerciseIO.encode(profile))
        }
    }

    fun sendToWatch(message: String) {
        link.command(GetSetMode.GET, Utils.byteArray(CasioConstants.CHARACTERISTICS.CASIO_SETTING_FOR_EXERCISE.code.toByte()))
    }

    fun sendToWatchSet(message: String) {
        val value = JSONObject(message).optJSONObject("value") ?: JSONObject()
        val current = state.lastProfile
        val profile =
            ExerciseProfile(
                stepGoal = value.optInt("stepGoal", current.stepGoal),
                height = value.optInt("height", current.height),
                weight = value.optInt("weight", current.weight),
            )
        set(profile)
    }

    fun onReceived(data: String) {
        val payload =
            Utils.toIntArray(data)
                .map { it.toByte() }
                .toByteArray()
        val profile = ExerciseIO.decode(payload)
        if (profile == null) {
            timber.log.Timber.w("Exercise profile: not a 2D answer (%d bytes)", payload.size)
            return
        }
        synchronized(this) {
            state = state.copy(lastProfile = profile)
            val deferred = state.deferredResult
            state = state.copy(deferredResult = null)
            deferred?.complete(profile)
        }
    }

    /** The answer of this link's watch, by code. */
    val routes: Map<Int, (String) -> Unit> = mapOf(CasioConstants.CHARACTERISTICS.CASIO_SETTING_FOR_EXERCISE.code to ::onReceived)
}
