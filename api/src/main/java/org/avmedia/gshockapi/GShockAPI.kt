// The single-watch calls hand over to the per-link ones, which are deprecated for the drivers' keys.
@file:Suppress("DEPRECATION")

package org.avmedia.gshockapi

import org.avmedia.gshockapi.model.WatchFaceItem
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.annotation.RequiresPermission
import org.avmedia.gshockapi.ble.Connection
import org.avmedia.gshockapi.ble.GShockPairingManager
import org.avmedia.gshockapi.io.IO
import org.avmedia.gshockapi.io.TimeAdjustmentInfo
import org.avmedia.gshockapi.io.WaitForConnectionIO
import org.avmedia.gshockapi.link.WatchLinks
import org.avmedia.gshockapi.model.Alarm
import org.avmedia.gshockapi.model.Event
import org.avmedia.gshockapi.model.ExerciseProfile
import org.avmedia.gshockapi.model.Settings
import org.avmedia.gshockapi.model.StepCounterData
import timber.log.Timber

/**
 * This class contains all the API functions. This should the the main interface to the library.
 *
 *
 * Here is how to use it:
 *
 * ```
 * private val api = GShockAPI(this)
 *
 * class MainActivity : AppCompatActivity() {
 *  override fun onCreate(savedInstanceState: Bundle?) {
 *      super.onCreate(savedInstanceState)
 *      ...
 *      GlobalScope.launch {
 *          // 1. (Optional) Observe existing associations
 *          api.getAssociations(context).forEach { address ->
 *              api.startObservingDevicePresence(context, address)
 *          }
 *
 *          // 2. Wait for connection
 *          api.waitForConnection()
 *
 *          // 3. (Optional) Associate new device if needed
 *          // api.associate(context, delegate)
 *
 *          api.getPressedButton()
 *          api.getWatchName()
 *          api.getBatteryLevel()
 *          ...
 *      }
 *  }
 * }
 * ```
 */

@RequiresApi(Build.VERSION_CODES.O)
class GShockAPI(
    private val context: Context,
    /** The links of the watches this API reaches by key ([watch]). */
    val links: WatchLinks = Connection.links,
) : IGShockAPI {
    /**
     * This function waits for the watch to connect to the phone.
     * When connected, it returns and emits a `ConnectionSetupComplete` event, which
     * can inform other parts of the app that the connection has taken place.
     * @param[deviceId] Optional parameter containing a the Bluetooth ID
     * of a watch which was previously connected. Providing this parameter will
     * speed up connection. Its value can be saved in local storage for future use,
     * and can be obtained after connection by calling `getDeviceId()`. Here is an example:
     * ```
     * private suspend fun waitForConnectionCached() {
     *      var cachedDeviceAddress: String? =
     *      LocalDataStorage.get("cached device", null, this@MainActivity)
     *      api().waitForConnection(cachedDeviceAddress)
     *      LocalDataStorage.put("cached device", api().getDeviceId(), this@MainActivity)
     *   }
     * ```
     */

    override suspend fun waitForConnection(deviceId: String?) {
        Connection.init(context)
        val connectedStatus = WaitForConnectionIO.request(context, deviceId)
        if (connectedStatus == "OK") {
            // Several watches: the one asked for, on its own link; else the single-watch link, as before.
            val own = deviceId?.takeIf { Connection.concurrent && it.isNotEmpty() }?.let { Connection.linkOf(it) }
            if (own != null) {
                val number = own.api.linkNumber
                initialized(own.api.initialize(number), deviceId) { Connection.disconnectLink(own, number) }
            } else if (Connection.concurrent && !deviceId.isNullOrEmpty() && !Connection.isConnected(deviceId)) {
                // Its link ended and was let go already: the single-watch link is not this watch's.
                org.avmedia.gshockapi.casio.ConnectionKeepAlive.log(InitCheck.LINK_ENDED)
            } else {
                init()
            }
        }
    }

    @Deprecated(SINGLE_WATCH)
    override suspend fun init(): Boolean {
        Timber.i(" >>> init called...")
        IO.init()
        val number = one.linkNumber
        return initialized(one.initialize(), one.info.address.ifEmpty { null }) { Connection.disconnectLink(org.avmedia.gshockapi.casio.WatchLink.single, number) }
    }

    /** What follows the initialization of the watch [of] ([InitCheck.finish]); [release] lets go of the link it began on. */
    private fun initialized(decision: InitCheck.Decision, of: String?, release: () -> Boolean): Boolean {
        decision.error?.let { Timber.e(it) }
        return InitCheck.finish(decision, release) { event, payload -> ProgressEvents.onNext(event, payload, of) }
            .also { if (it) Timber.i("Watch initialization complete event emitted") }
    }

    /**
     * The calls on the watch of [key] (its address): its link in [links]. Null when it has none: the single-watch
     * link is never reached from here.
     */
    override fun watch(key: String): WatchApi? = links.api(key.uppercase()) ?: links.api(key)

    /**
     * [listener] for each watch's calls: the single-watch link's (one watch at a time, [concurrentWatches] off) at once,
     * then every link of [links], open now or made later, once each. Where the app gives every watch its workout sink
     * ([WatchApi.keepWorkouts]), its notification signals ([WatchApi.onWatchNotificationSignals]) and a collector of its
     * driver events ([WatchApi.events], which end with the link; the single-watch link has none). Close the result to
     * stop hearing of new links.
     */
    fun eachWatch(listener: (WatchApi) -> Unit): AutoCloseable {
        listener(one)
        return links.eachLink { listener(it.api) }
    }

    /**
     * Several watches at once: every watch connects on a link of its own, reached by its address ([watch]). Off: one
     * connection at a time on the single-watch link, as before; the single-watch calls run there only.
     */
    var concurrentWatches: Boolean
        get() = Connection.concurrent
        set(value) { Connection.concurrent = value }

    /** Which watches only visit (sync watches): they connect on a link of their own beside the others, never the first one. */
    var visitingWatches: (String) -> Boolean
        get() = Connection.visiting
        set(value) { Connection.visiting = value }

    /** The addresses (upper case) of every watch with a connection (connected, or waiting for its watch to come back). */
    fun connectedWatches(): List<String> = Connection.watches().filter { Connection.isConnected(it) }

    /** The single-watch link's calls: what every deprecated per-watch call of this class runs on. */
    private val one: WatchApi get() = org.avmedia.gshockapi.casio.WatchLink.api

    /**
     * Scan for G-Shock devices.
     *
     * @param context [Context]
     * @param filter A lambda to filter the discovered devices.
     * @param onDeviceFound A callback invoked when a matching device is found.
     */
    override fun scan(
        context: Context,
        filter: (DeviceInfo) -> Boolean,
        onDeviceFound: (DeviceInfo) -> Unit,
    ) {
        Connection.scan(
            context,
            { isBluetoothEnabled(context) },
            filter,
            onDeviceFound,
        )
    }

    /**
     * Stops an active foreground scan.
     */
    override fun stopScan() {
        Connection.stopScan()
    }

    /**
     * Starts a fallback scan using PendingIntent for background discovery of specific addresses.
     *
     * @param context Android context.
     * @param addresses List of MAC addresses to scan for.
     * @param pendingIntent Intent to trigger when a matching device is found.
     */
    override fun startFallbackScan(
        context: Context,
        addresses: List<String>,
        pendingIntent: android.app.PendingIntent,
    ) {
        Connection.startFallbackScan(context, addresses, pendingIntent)
    }

    /**
     * Returns a Boolean value indicating if the watch is currently commenced to the phone
     */
    override fun isConnected(): Boolean {
        Connection.init(context)
        return Connection.isConnected()
    }

    override fun isConnectedTo(address: String): Boolean {
        Connection.init(context)
        if (Connection.concurrent) return Connection.isConnected(address)
        return Connection.isConnected() && one.info.address.equals(address, ignoreCase = true)
    }

    /**
     * Close the connection and free all associated resources.
     * @param[deviceId] The deviceId associated with current connection.
     * The `deviceId` can be obtained by calling `getDeviceId()` or from the
     * payload in the `ProgressEvents.Events.Disconnect` event
     */
    override fun teardownConnection(device: BluetoothDevice) {
        // Several watches: only this watch's connection ends.
        if (Connection.concurrent) Connection.teardownConnection(device.address) else Connection.teardownConnection()
    }

    /**
     * This function tells us which button was pressed on the watch to
     * initiate the connection. Remember, the connection between the phone and the
     * watch can only be initiated from the <b>watch</b>.
     *
     *
     * The return values are interpreted as follows:
     *
     * - `LOWER_LEFT` - this connection is initiated by a long-press of the lower-left button on the watch.
     * The app receiving this type of connection can now send and receive commands to the watch.
     * - `LOWER_RIGHT` - this connection is initiated by a short-press of the lower-right button,
     * which is usually used to set time. But the app can use this signal to perform other arbitrary functions.
     * Therefore, this button is also referred as `ACTION BUTTON`.
     * The connection will automatically disconnect in about 20 seconds.
     * - `NO_BUTTON` - this connection is initiated automatically, periodically
     * from the watch, without user input. It will automatically disconnect in about 20 seconds.
     *
     *
     * *This function is relatively expensive, since it performs round trip to the watch to get the value. Therefore, it should be called only once each time the connection is established. The returned values will not change for the duration of the connection. After that, the user can call one of these lightweight functions:*
     *
     *
     *   [isActionButtonPressed]
     *
     *
     *   [isNormalButtonPressed]
     *
     *
     *   [isAutoTimeStarted]
     *
     *
     * @return [BluetoothWatch.WATCH_BUTTON]
     **
     * @seeCasioIO.WATCH_BUTTON
     */
    /* Do not get value from cache, because we do not want to
    get all values here. */
    @Deprecated(SINGLE_WATCH)
    override suspend fun getPressedButton(): IO.WatchButton = one.getPressedButton()

    /**
     * This function tells us if the connection was initiated by short-pressing the lower-right button on the
     * watch, also known as ACTION BUTTON
     *
     * @return **true** if the lower-right button initiated the connection, **false** otherwise.
     */
    @Deprecated(SINGLE_WATCH)
    override fun isActionButtonPressed(): Boolean = one.isActionButtonPressed()

    /**
     * Checks if the connection was initiated by a button press that keeps the watch always connected.
     *
     * @return **true** if the connection was initiated by the "Always Connected" button, **false** otherwise.
     */
    @Deprecated(SINGLE_WATCH)
    override fun isAlwaysConnectedConnectionPressed(): Boolean = one.isAlwaysConnectedConnectionPressed()

    /**
     * This function tells us if the connection was initiated by long-pressing the lower-left
     * button on the watch
     *
     * @return **true** if the lower-left button initiated the connection, **false** otherwise.
     */
    @Deprecated(SINGLE_WATCH)
    override fun isNormalButtonPressed(): Boolean = one.isNormalButtonPressed()

    /**
     * This function tells us if the connection was initiated automatically by the watch, without the user
     * pressing any button. This happens if Auto-Time is set in the setting. In this case, the
     * watch will periodically connect at around 00:30, 06:30, 12:30 and 18:30
     *
     * @return **true** if watch automatically initiated the connection, **false** otherwise.
     */
    @Deprecated(SINGLE_WATCH)
    override fun isAutoTimeStarted(): Boolean = one.isAutoTimeStarted()

    /**
     * This function tells us if the connection was initiated by ling-pressing the lower-right button on the
     * watch, used to activate FIND PHONE action
     *
     * @return **true** if button pressed to activate FIND PHONE function, **false** otherwise.
     */
    @Deprecated(SINGLE_WATCH)
    override fun isFindPhoneButtonPressed(): Boolean = one.isFindPhoneButtonPressed()

    /**
     * Get the name of the watch.
     *
     * @return returns the name of the watch as a String. i.e. "GW-B5600"
     */
    @Deprecated(SINGLE_WATCH)
    override suspend fun getWatchName(): String = one.getWatchName()

    /**
     * Retrieves the last error reported by the watch or the BLE layer.
     *
     * @return Error message string.
     */
    @Deprecated(SINGLE_WATCH)
    override suspend fun getError(): String = one.getError()

    /**
     * Get the DST state of the watch.
     *
     * @return returns the Daylight Saving Time state of the watch as a String.
     */
    @Deprecated(SINGLE_WATCH, ReplaceWith("watch(address)!!.get(Keys.dstWatchState(state.state))", "org.avmedia.gshockapi.driver.Keys"))
    override suspend fun getDSTWatchState(state: IO.DstState): String = one.getDSTWatchState(state)

    /**
     * Get the **Daylight Saving Time** for a particular World City set on the watch.
     * There are 6 world cities that can be stored.
     *
     * @param cityNumber: index of the world city (0..5)
     *
     * @return Daylight Saving Time state of the requested World City as a String.
     */
    @Deprecated(SINGLE_WATCH)
    override suspend fun getDSTForWorldCities(cityNumber: Int): String = one.getDSTForWorldCities(cityNumber)

    /**
     * Get the name for a particular World City set on the watch.
     * There are 6 world cities that can be stored.
     *
     * @param cityNumber Index of the world city (0..5)
     *
     * @return The name of the requested World City as a String.
     */
    @Deprecated(SINGLE_WATCH, ReplaceWith("watch(address)!!.get(Keys.worldCity(cityNumber))", "org.avmedia.gshockapi.driver.Keys"))
    override suspend fun getWorldCities(cityNumber: Int): String = one.getWorldCities(cityNumber)

    /**
     * Get Home Time, (Home City).
     *
     * @return The name of Home City as a String.
     */
    @Deprecated(SINGLE_WATCH, ReplaceWith("watch(address)!!.get(Keys.HOME_TIME)", "org.avmedia.gshockapi.driver.Keys"))
    override suspend fun getHomeTime(): String = one.getHomeTime()

    /**
     * Get Battery level.
     *
     * @return the battery level in percent as a String. E.g.: 83
     */
    @Deprecated(SINGLE_WATCH, ReplaceWith("watch(address)!!.get(Keys.BATTERY)", "org.avmedia.gshockapi.driver.Keys"))
    override suspend fun getBatteryLevel(): Int = one.getBatteryLevel()

    /**
     * Get Watch Temperature.
     *
     * @return the watch's temperature in degree Celsius
     */
    @Deprecated(SINGLE_WATCH)
    override suspend fun getWatchTemperature(): Int = one.getWatchTemperature()

    /**
     * Get the complete step-count life log from the watch (if supported).
     *
     * @param peek If true, retrieves history without closing the transaction.
     * @return hourly and daily history plus the current-day total
     */
    @Deprecated(SINGLE_WATCH)
    override suspend fun getStepCount(peek: Boolean): StepCounterData = one.getStepCount(peek)

    /**
     * Alias for a quick summary call that returns today's total steps.
     *
     * This is a lightweight call intended to return the current-day total
     * without forcing the watch to finish a full history transfer.
     */
    @Deprecated(SINGLE_WATCH)
    override suspend fun getStepSummary(): Int = one.getStepSummary()

    /**
     * Get Timer value in seconds.
     *
     * @return The timer number in seconds as an Int. E.g.: 180 means the timer is set for 3 minutes.
     */
    @Deprecated(SINGLE_WATCH)
    override suspend fun getTimer(): Int = one.getTimer()

    /**
     * Set Timer value in seconds.
     *
     * @param timerValue Timer number of seconds as an Int.  E.g.: 180 means the timer will be set for 3 minutes.
     */
    @Deprecated(SINGLE_WATCH)
    override fun setTimer(timerValue: Int) = one.setTimer(timerValue)

    /**
     * Gets and internally sets app info to the watch.
     * This is needed to re-enable lower-right button after the watch has been reset or BLE has been cleared.
     * Call this function after each time the connection has been established.
     *
     * @return appInfo string from the watch.
     */
    @Deprecated(SINGLE_WATCH)
    override suspend fun getAppInfo(): String = one.getAppInfo()

    /**
     * Writes data to the watch's scratchpad/user data area.
     *
     * @param data The byte array to write.
     * @param startIndex The starting index in the scratchpad.
     */
    @Deprecated(SINGLE_WATCH)
    override suspend fun setScratchpadData(data: ByteArray) = one.setScratchpadData(data)

    /**
     * Reads data from the watch's scratchpad/user data area.
     *
     * @return The retrieved byte array.
     */
    @Deprecated(SINGLE_WATCH)
    override suspend fun getScratchpadData(): ByteArray = one.getScratchpadData()

    /**
     * Checks if the scratchpad data was reset since the last read.
     *
     * @return true if scratchpad was reset, or if the watch has no scratchpad, so there is
     * no stored data to decode and defaults should be used.
     */
    @Deprecated(SINGLE_WATCH)
    override fun isScratchpadReset(): Boolean = one.isScratchpadReset()

    /**
     * Sets the current time on the watch from the time on the phone. In addition, it can optionally set the Home Time
     * to the current time zone. If timezone changes during travel, the watch will automatically be set to the
     * correct time and timezone after running this function.
     *
     * @param timeZone Optional String parameter of form "region/city', i.e.: "Europe/Sofia".
     * Example:
     * ```
     *      setTime()
     *      setTime(TimeZone.getDefault().id)
     *      setTime("Europe/Sofia")
     *  ```
     */
    @Deprecated(SINGLE_WATCH, ReplaceWith("watch(address)!!.set(Keys.TIME, TimeSync(timeZone, timeMs, offsetFormSystemTime))", "org.avmedia.gshockapi.driver.Keys", "org.avmedia.gshockapi.driver.TimeSync"))
    override suspend fun setTime(
        timeZone: String,
        timeMs: Long?,
        offsetFormSystemTime: Long?,
    ) = one.setTime(timeZone, timeMs, offsetFormSystemTime)

    /**
     * Gets the current alarms from the watch. Up to 5 alarms are supported on the watch.
     *
     * @return ArrayList<[org.avmedia.gshockapi.model.Alarm]>
     */

    @Deprecated(SINGLE_WATCH, ReplaceWith("watch(address)!!.get(Keys.ALARMS)", "org.avmedia.gshockapi.driver.Keys"))
    override suspend fun getAlarms(): ArrayList<Alarm> = one.getAlarms()

    /**
     * Sets alarms to the watch. Up to 5 alarms are supported on the watch.
     *
     * @param ArrayList<[Alarm]>
     */

    @Deprecated(SINGLE_WATCH, ReplaceWith("watch(address)!!.set(Keys.ALARMS, alarms)", "org.avmedia.gshockapi.driver.Keys"))
    override fun setAlarms(alarms: ArrayList<Alarm>) = one.setAlarms(alarms)

    @Deprecated(SINGLE_WATCH)
    override suspend fun getExerciseProfile(): ExerciseProfile = one.getExerciseProfile()

    @Deprecated(SINGLE_WATCH)
    override fun setExerciseProfile(profile: ExerciseProfile) = one.setExerciseProfile(profile)

    /**
     * Gets the current events (reminders) from the watch. Up to 5 events are supported.
     *
     * @return ArrayList<[org.avmedia.gshockapi.model.Event]>
     */
    @Deprecated(SINGLE_WATCH)
    override suspend fun getEventsFromWatch(): ArrayList<Event> = one.getEventsFromWatch()

    /**
     * Gets a single event (reminder) from the watch.
     *
     * @param eventNumber The index of the event 1..5
     * @return [Event]
     */
    @Deprecated(SINGLE_WATCH)
    override suspend fun getEventFromWatch(eventNumber: Int): Event = one.getEventFromWatch(eventNumber)

    /**
     * Sets events (reminders) to the watch. Up to 5 events are supported.
     *
     * @param ArrayList<[Event]>
     */
    @Deprecated(SINGLE_WATCH)
    override fun setEvents(events: ArrayList<Event>) = one.setEvents(events)

    /**
     * Clears all  events (reminders) from the watch. Up to 5 events are supported.
     *
     * @param none
     */
    @Deprecated(SINGLE_WATCH)
    override fun clearEvents() = one.clearEvents()

    /**
     * Get settings from the watch. Example:
     *
     * ```
     *      val settings: Settings = getSettings()
     *      settings.dateFormat = "MM:DD"
     *      ...
     *      setSettings(settings)
     * ```
     * @return [org.avmedia.gshockapi.model.Settings]
     */

    @Deprecated(SINGLE_WATCH)
    override suspend fun getWatchFaceItem(): WatchFaceItem? = one.getWatchFaceItem()

    @Deprecated(SINGLE_WATCH)
    override suspend fun setWatchFaceItem(item: WatchFaceItem): WatchFaceItem? = one.setWatchFaceItem(item)

    @Deprecated(SINGLE_WATCH)
    override suspend fun getH5600WatchFaceNumber(): Int? = one.getH5600WatchFaceNumber()

    @Deprecated(SINGLE_WATCH)
    override suspend fun setH5600WatchFaceNumber(face: Int) = one.setH5600WatchFaceNumber(face)

    @Deprecated(SINGLE_WATCH)
    override suspend fun getSettings(): Settings = one.getSettings()

    /**
     * Retrieves the basic settings (date format, language, button tones, etc.) from the watch.
     *
     * @return A [Settings] object containing basic configuration.
     */
    @Deprecated(SINGLE_WATCH)
    override suspend fun getBasicSettings(): Settings = one.getBasicSettings()

    /**
     * Retrieves time adjustment (Auto-Time) configuration from the watch.
     *
     * @return A [TimeAdjustmentInfo] object.
     */
    @Deprecated(SINGLE_WATCH)
    override suspend fun getTimeAdjustment(): TimeAdjustmentInfo = one.getTimeAdjustment()

    /**
     * Sends a notification to the watch display.
     *
     * The notification can be one of the following types:
     * - CALENDAR: Calendar events and reminders
     * - EMAIL: Email notifications
     * - EMAIL_SMS: Email or SMS messages that can include Unicode characters
     *
     * The function performs these steps:
     * 1. Encodes the notification into a byte buffer
     * 2. Encrypts the buffer using XOR encoding
     * 3. Sends the encrypted data to the watch
     *
     * Example usage:
     * ```kotlin
     * val notification = AppNotification(
     *     type = NotificationType.CALENDAR,
     *     timestamp = "20240320T143000",
     *     app = "Calendar",
     *     title = "Team Meeting",
     *     text = "2:30 PM - 3:30 PM"
     * )
     * sendAppNotification(notification)
     *
     * @param notification AppNotification object containing all notification details
     * @see AppNotification for notification object structure
     * @see NotificationType for supported notification types */
    @Deprecated(SINGLE_WATCH)
    override fun sendAppNotification(notification: AppNotification) = one.sendAppNotification(notification)

    @Deprecated(SINGLE_WATCH, ReplaceWith("watch(address)!!.set(Keys.NOTIFICATION, notification)", "org.avmedia.gshockapi.driver.Keys"))
    override suspend fun sendAppNotificationAndWait(notification: AppNotification): org.avmedia.gshockapi.casio.NotificationSender.Outcome =
        one.sendAppNotificationAndWait(notification)

    @Deprecated(SINGLE_WATCH)
    override fun onNotificationSignals(onStart: () -> Unit, onLinkEnded: () -> Unit) = one.onNotificationSignals(onStart, onLinkEnded)

    @Deprecated(SINGLE_WATCH)
    override suspend fun deleteAppNotification(id: Int): org.avmedia.gshockapi.casio.NotificationSender.Outcome = one.deleteAppNotification(id)

    /**
     * Checks if the connected watch supports receiving app notifications.
     *
     * @return true if the notification service is supported.
     */
    @Deprecated(SINGLE_WATCH)
    override fun supportsAppNotifications(): Boolean = one.supportsAppNotifications()

    /**
     * Set settings to the watch. Populate a [Settings] and call this function. Example:
     *
     * ```
     *      val settings: Settings = getSettings()
     *      settingsSimpleModel.dateFormat = "MM:DD"
     *      ...
     *      setSettings(settings)
     * ```
     *
     * @param settings
     */
    @Deprecated(SINGLE_WATCH)
    override fun setSettings(settings: Settings) = one.setSettings(settings)

    /**
     * Get the Bluetooth ID of the connected watch
     *
     * @return watch's Bluetooth ID as a String. Should look something like: "ED:85:83:38:62:17"
     */

    /**
     * Disconnect from the watch
     *
     * @param context [Context]
     */
    override fun disconnect() {
        Connection.disconnect()
    }

    override fun disconnect(address: String) {
        Connection.disconnect(address)
    }

    /**
     * Terminate the connection and release resources.
     */
    override fun close() {
        Connection.close()
    }

    /**
     * Tells us if Bluetooth is currently enabled on the phone. If not, the app can take action to enable it.
     *
     * @return *true* if enables, *false* otherwise.
     */
    override fun isBluetoothEnabled(context: Context): Boolean {
        return Connection.isBluetoothEnabled(context)
    }

    /**
     * Send a JSON message to the watch.
     *
     * @param message The JSON message string.
     */
    @RequiresApi(Build.VERSION_CODES.O)
    @Deprecated(SINGLE_WATCH)
    override fun sendMessage(message: String) = one.sendMessage(message)

    /**
     * Resets the hand position of the watch.
     */
    @Deprecated(SINGLE_WATCH)
    override fun resetHand() = one.resetHand()

    /**
     * Validates a Bluetooth MAC address.
     *
     * @param deviceAddress The Bluetooth address to validate.
     * @return **true** if the address is valid, **false** otherwise.
     */
    override fun validateBluetoothAddress(deviceAddress: String?): Boolean {
        return Connection.validateAddress(deviceAddress)
    }

    /**
     * Prevents the app from immediately reconnecting to the watch.
     *
     * @return **true** as a signal to prevent reconnection.
     */
    override fun preventReconnection(): Boolean {
        return true
    }

    /**
     * Start the Companion Device Manager association process.
     *
     * @param context [Context]
     * @param delegate Callback for when the device chooser is ready or if an error occurs.
     */
    override fun associate(
        context: Context,
        delegate: ICDPDelegate,
    ) {
        GShockPairingManager.associate(context, delegate::onChooserReady, delegate::onError)
    }

    /**
     * Remove the association for a specific device.
     *
     * @param context [Context]
     * @param address The Bluetooth address of the device to disassociate.
     */
    override fun disassociate(
        context: Context,
        address: String,
    ) {
        GShockPairingManager.disassociate(context, address)
    }

    /**
     * Get a list of associated device addresses.
     *
     * @param context [Context]
     * @return A list of Bluetooth device addresses.
     */
    override fun getAssociations(context: Context): List<String> {
        return GShockPairingManager.getAssociations(context)
    }

    /**
     * Get a list of associations with their associated names.
     *
     * @param context [Context]
     * @return A list of [IGShockAPI.Association] objects.
     */
    override fun getAssociationsWithNames(context: Context): List<IGShockAPI.Association> {
        return GShockPairingManager.getAssociationsWithNames(context)
    }

    /**
     * Start observing device presence for a specific device.
     * This allows the app to be notified when the device appears or disappears.
     *
     * @param context [Context]
     * @param address The Bluetooth address of the device to observe.
     */
    @RequiresPermission("android.permission.REQUEST_OBSERVE_COMPANION_DEVICE_PRESENCE")
    @RequiresApi(Build.VERSION_CODES.S)
    override fun startObservingDevicePresence(
        context: Context,
        address: String,
    ) {
        GShockPairingManager.startObservingDevicePresence(context, address)
    }

    /**
     * Stop observing device presence for a specific device.
     *
     * @param context [Context]
     * @param address The Bluetooth address of the device to stop observing.
     */
    @RequiresPermission("android.permission.REQUEST_OBSERVE_COMPANION_DEVICE_PRESENCE")
    @RequiresApi(Build.VERSION_CODES.S)
    override fun stopObservingDevicePresence(
        context: Context,
        address: String,
    ) {
        GShockPairingManager.stopObservingDevicePresence(context, address)
    }
}
