package org.avmedia.gshockapi.io

import android.content.Context
import android.os.PowerManager

/**
 * Keeps the phone's CPU awake while a LifeLog attempt runs. Its timers (the stall limit, the polls) are coroutine delays
 * on the monotonic clock, which stops while the phone sleeps: a watch that went quiet woke nothing, and a 10 s stall
 * limit was only noticed when the phone woke for something else (21.7 s). The lock is held at most [maxMs].
 */
internal object ReadAwake {
    private const val TAG = "gshockapi:lifelog"

    /** Takes the lock for at most maxMs; the result releases it. Tests replace it. */
    @Volatile var hold: (maxMs: Long) -> (() -> Unit) = ::wakeLock

    inline fun <T> during(maxMs: Long, block: () -> T): T {
        val release = runCatching { hold(maxMs) }.getOrNull()
        try {
            return block()
        } finally {
            runCatching { release?.invoke() }
        }
    }

    private fun wakeLock(maxMs: Long): () -> Unit {
        val context = org.avmedia.gshockapi.ble.Connection.contextOrNull() ?: return {}
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return {}
        val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG).apply {
            setReferenceCounted(false)
            acquire(maxMs)
        }
        return { if (lock.isHeld) lock.release() }
    }
}
