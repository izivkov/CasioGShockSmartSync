/*
 * Created by Ivo Zivkov (izivkov@gmail.com) on 2022-03-30, 12:06 a.m.
 * Copyright (c) 2022 . All rights reserved.
 * Last modified 2022-03-29, 10:02 a.m.
 */

package org.avmedia.gshockapi.casio

import android.os.Build
import androidx.annotation.RequiresApi
import org.avmedia.gshockapi.protocols.WatchProtocol
import org.json.JSONObject
import timber.log.Timber

/**
 * The single-watch messages and notifications: both go to the one link's [LinkDispatcher], which carries an outbound
 * action out with that link's own objects and routes a notification with that link's own model's protocol.
 */
@RequiresApi(Build.VERSION_CODES.O)
object MessageDispatcher {
    private fun extractAction(message: String): String? =
        runCatching { JSONObject(message).getString("action") }
            .onFailure { Timber.e("Failed to parse action from message: $message") }
            .getOrNull()

    fun sendToWatch(message: String) {
        val action = extractAction(message) ?: return
        val dispatcher = WatchLink.dispatcher
        when {
            dispatcher.sends(action) -> dispatcher.sendToWatch(message)
            else -> Timber.e("No sender registered for action: $action")
        }
    }

    /**
     * A notification of the one watch: its link's dispatcher routes it ([LinkDispatcher]) with the protocol of that
     * link's model. [protocol] only for a test that names one.
     */
    fun onReceived(
        data: String,
        protocol: WatchProtocol? = null,
    ) {
        // The link of the watch that sent it.
        val dispatcher = WatchLink.receiving().dispatcher
        if (protocol == null) dispatcher.onReceived(data, source = WatchLink.currentSource())
        else dispatcher.onReceived(data, protocol, WatchLink.currentSource())
    }
}
