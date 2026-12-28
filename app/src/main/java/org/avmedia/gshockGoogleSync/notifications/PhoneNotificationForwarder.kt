package org.avmedia.gshockGoogleSync.notifications

/**
 * The decision for each posted phone notification, with one App log line each (the app's name, sent or skipped and
 * why, never the text). A watch that cannot show notifications gets nothing, said once per watch session instead of
 * once per notification. The same skip of the same app within [quietMs] is not repeated (ongoing ones update often).
 *
 * An update of a notification already sent does not alert the watch again: a VoIP app (Vialer and the like) updates its
 * call notification while it rings and after the call, and each update made the watch beep anew until a button was
 * pressed. An update is sent again only when its title or text changed, it is not marked "only alert once" and the
 * last alert for it is [updateQuietMs] ago. Once Android removes the notification ([removed]), the next one with that
 * key alerts as new.
 */
class PhoneNotificationForwarder(
    private val settings: PhoneNotificationSettings,
    /** True when the connected watch shows app notifications (the library's model check). */
    private val supported: () -> Boolean,
    private val watch: () -> String,
    private val log: (String) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val quietMs: Long = 60_000L,
    /** An update of a sent notification with new title or text alerts again only after this long (call timers). */
    private val updateQuietMs: Long = 30_000L,
) {
    private var toldUnsupported: String? = null
    private val lastSkip = HashMap<String, Long>()
    /** Notifications sent to the watch and still on the phone: key to the content sent and when it alerted. */
    private val sent = LinkedHashMap<String, Pair<String, Long>>()

    /** True when [n] from [appName] goes to the watch now. */
    @Synchronized
    fun decide(n: PostedNotification, appName: String, ownPackage: String, target: String? = null): Boolean {
        // [target]: a watch that is not connected yet and is known to show notifications (an H5600).
        val w = target ?: watch()
        if (target == null && !supported()) {
            if (toldUnsupported != w) {
                toldUnsupported = w
                log("Phone notifications: the connected watch cannot show them, none are sent to it")
            }
            return false
        }
        toldUnsupported = null
        val why = settings.skipReason(w, n, ownPackage)
        if (why == null) {
            if (n.key.isNotEmpty()) {
                val now = clock()
                val before = sent[n.key]
                if (before != null && (
                        before.first == n.content ||
                        n.flags and PhoneNotificationPolicy.FLAG_ONLY_ALERT_ONCE != 0 ||
                        now - before.second < updateQuietMs
                    )
                ) {
                    sent[n.key] = n.content to before.second
                    return skipped(n, appName, "update of a notification already sent")
                }
                sent.remove(n.key)
                sent[n.key] = n.content to now
                if (sent.size > MAX_SENT) sent.keys.firstOrNull()?.let { sent.remove(it) }
            }
            log("Phone notification from $appName: sent")
            return true
        }
        return skipped(n, appName, why)
    }

    /** Android removed the notification with [key] (call ended, dismissed): the next one with that key alerts again. */
    @Synchronized
    fun removed(key: String) {
        sent.remove(key)
    }

    private fun skipped(n: PostedNotification, appName: String, why: String): Boolean {
        val key = "${n.packageName}|$why"
        val now = clock()
        val last = lastSkip[key]
        if (last == null || now - last >= quietMs) {
            lastSkip[key] = now
            log("Phone notification from $appName: skipped ($why)")
        }
        return false
    }

    /** A new watch session: a watch without notifications is told about once more. */
    @Synchronized
    fun newSession() {
        toldUnsupported = null
    }

    companion object {
        /** A bound on [sent], in case Android never reports some removals. */
        private const val MAX_SENT = 200

        /**
         * The connected watch shows phone notifications: its model has them and [serviceFound] (it lists the notification
         * characteristic, which an OCW-S7000 does without showing any). Null [serviceFound] (the link's characteristics
         * not discovered yet, a reconnect) leaves it to the model: a GBX-H5600 was told "cannot show them" in that gap.
         */
        fun watchShows(serviceFound: Boolean?): Boolean = org.avmedia.gshockapi.WatchInfo.showsAppNotificationsNow(serviceFound)
    }
}

/**
 * Android's notification access for the app. With it off (often lost with the old companion association after a
 * re-pair) no phone notification reaches the app, so the watch list and Settings warn, and the App log says it once.
 */
class NotificationAccessCheck(private val granted: () -> Boolean, private val log: (String) -> Unit) {
    @Volatile private var told = false

    /** The warning to show, or null when access is on or phone notifications are off. */
    fun warning(mode: PhoneNotificationMode): String? {
        if (mode == PhoneNotificationMode.OFF || granted()) {
            told = false
            return null
        }
        if (!told) {
            told = true
            log("Phone notifications: Android's notification access for this app is off, no phone notification reaches the watch")
        }
        return WARNING
    }

    companion object {
        const val WARNING = "Notification access is off: phone notifications cannot reach the watch. Turn it on for this app in Android settings."
    }
}
