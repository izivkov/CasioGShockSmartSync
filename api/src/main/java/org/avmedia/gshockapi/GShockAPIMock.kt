package org.avmedia.gshockapi

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.avmedia.gshockapi.io.IO
import org.avmedia.gshockapi.io.TimeAdjustmentInfo
import org.avmedia.gshockapi.model.Alarm
import org.avmedia.gshockapi.model.Event
import org.avmedia.gshockapi.model.EventDate
import org.avmedia.gshockapi.model.ExerciseProfile
import org.avmedia.gshockapi.model.RepeatPeriod
import org.avmedia.gshockapi.model.Settings
import org.avmedia.gshockapi.model.StepCounterData
import timber.log.Timber
import java.time.DayOfWeek
import java.time.Month

/*
This class is used during development to mock the GShock API.
 */
@RequiresApi(Build.VERSION_CODES.O)
class GShockAPIMock(private val context: Context) : IGShockAPI {
    private val scope = CoroutineScope(Dispatchers.Default)

    /** The mock's watches by address, each on a link of its own with a fake GATT ([MockWatches.add]). */
    val watches: MockWatches = MockWatches()

    /** The calls on the mock watch with [key] (its address), null until [MockWatches.add] made it. */
    override fun watch(key: String): WatchApi? = watches.api(key)

    init {
        scope.launch {
            WatchInfo.setNameAndModel(getWatchName())
        }
    }

    override suspend fun waitForConnection(deviceId: String?) {
        ProgressEvents.onNext("DeviceName", "CASIO GW-5600")

        ProgressEvents.onNext("ConnectionStarted")

        ProgressEvents.onNext("WatchInitializationCompleted")
        ProgressEvents.onNext("ConnectionSetupComplete")
        ProgressEvents.onNext("ButtonPressedInfoReceived")
    }

    override suspend fun init(): Boolean {
        return true
    }

    override fun close() {
        // NO-OP
    }

    override fun isConnected(): Boolean {
        return true
    }

    override fun teardownConnection(device: BluetoothDevice) {
        // NO-OP
    }

    override suspend fun getPressedButton(): IO.WatchButton {
        return IO.WatchButton.LOWER_LEFT
    }

    override fun isActionButtonPressed(): Boolean {
        return false
    }

    override fun isNormalButtonPressed(): Boolean {
        return true
    }

    override fun isAutoTimeStarted(): Boolean {
        return false
    }

    override fun isFindPhoneButtonPressed(): Boolean {
        return false
    }

    override fun isAlwaysConnectedConnectionPressed(): Boolean {
        return false
    }

    override suspend fun getWatchName(): String {
        return "CASIO GW-5600"
        // return "CASIO ECB-30"
    }

    override suspend fun getError(): String {
        return "Error"
    }

    override suspend fun getDSTWatchState(state: IO.DstState): String {
        /*
        DST STATE ZERO: 0x1D 00 01 03 02 02 76 00 00 FF FF FF FF FF FF
        DST STATE TWO: 0x1D 02 03 03 03 A0 00 DC 00 FF FF FF FF FF FF
        DST STATE FOUR: 0x1D 04 05 02 03 7A 00 CA 00 FF FF FF FF FF FF
         */
        return "0x1D 00 01 03 02 02 76 00 00 FF FF FF FF FF FF"
    }

    override suspend fun getDSTForWorldCities(cityNumber: Int): String {
        return when (cityNumber) {
            0 -> "0x1E 00 02 76 EC 04 01"
            1 -> "0x1E 01 00 00 00 00 00"
            2 -> "0x1E 02 A0 00 00 04 02"
            3 -> "0x1E 03 DC 00 04 04 02"
            4 -> "0x1E 04 7A 00 20 04 00"
            5 -> "0x1E 05 CA 00 EC 04 01"
            else -> ""
        }
    }

    override suspend fun getWorldCities(cityNumber: Int): String {
        return when (cityNumber) {
            0 -> "0x1F 00 54 4F 52 4F 4E 54 4F 00 00 00 00 00 00 00 00 00 00 00"
            1 -> "0x1F 01 28 55 54 43 29 00 00 00 00 00 00 00 00 00 00 00 00 00"
            2 -> "0x1F 02 4C 4F 4E 44 4F 4E 00 00 00 00 00 00 00 00 00 00 00 00"
            3 -> "0x1F 03 50 41 52 49 53 00 00 00 00 00 00 00 00 00 00 00 00 00"
            4 -> "0x1F 04 48 4F 4E 47 20 4B 4F 4E 47 00 00 00 00 00 00 00 00 00"
            5 -> "00x1F 05 4E 45 57 20 59 4F 52 4B 00 00 00 00 00 00 00 00 00 00"
            else -> ""
        }
    }

    override suspend fun getHomeTime(): String {
        return "SOFIA"
    }

    override suspend fun getBatteryLevel(): Int {
        return 81
    }

    override suspend fun getWatchTemperature(): Int {
        return 37
    }

    override suspend fun getStepCount(peek: Boolean): StepCounterData {
        return StepCounterData.unavailable()
    }

    override suspend fun getStepSummary(): Int {
        return 0
    }

    override suspend fun getTimer(): Int {
        return 4 * 60
    }

    override fun setTimer(timerValue: Int) {
    }

    override suspend fun getAppInfo(): String {
        return "0x22 C7 67 B2 F0 78 86 71 6A 76 EC 02"
    }

    override suspend fun setTime(
        timeZone: String,
        timeMs: Long?,
        offsetFormSystemTime: Long?,
    ) {
        Timber.i("Time set to $timeZone")
    }

    override suspend fun getAlarms(): ArrayList<Alarm> {
        delay(0)

        val alarmList: ArrayList<Alarm> =
            arrayListOf(
                Alarm(hour = 6, minute = 45, enabled = true, hasHourlyChime = true),
                Alarm(hour = 8, minute = 0, enabled = true, hasHourlyChime = false),
                Alarm(hour = 20, minute = 0, enabled = true, hasHourlyChime = false),
                Alarm(hour = 20, minute = 50, enabled = false, hasHourlyChime = false),
                Alarm(hour = 9, minute = 25, enabled = false, hasHourlyChime = false),
            )
        return alarmList
    }

    override fun setAlarms(alarms: ArrayList<Alarm>) {
        Timber.i("Alarms set: $alarms")
    }

    override suspend fun getExerciseProfile(): ExerciseProfile {
        return ExerciseProfile(stepGoal = 10000, height = 170, weight = 65)
    }

    override fun setExerciseProfile(profile: ExerciseProfile) {
        Timber.i("Exercise profile set: $profile")
    }

    override suspend fun getEventsFromWatch(): ArrayList<Event> {
        val eventList: ArrayList<Event> =
            arrayListOf(
                Event(
                    title = "Event 1",
                    startDate =
                        EventDate(
                            2024,
                            Month.MAY,
                            1,
                        ),
                    // Replace with actual EventDate structure
                    endDate = EventDate(2024, Month.MAY, 2),
                    repeatPeriod = RepeatPeriod.NEVER,
                    daysOfWeek = arrayListOf(DayOfWeek.MONDAY),
                    enabled = false,
                    incompatible = false,
                ),
                Event(
                    title = "Event 2",
                    startDate =
                        EventDate(
                            2024,
                            Month.MAY,
                            1,
                        ),
                    // Replace with actual EventDate structure
                    endDate = EventDate(2024, Month.MAY, 2),
                    repeatPeriod = RepeatPeriod.NEVER,
                    daysOfWeek = arrayListOf(DayOfWeek.MONDAY),
                    enabled = false,
                    incompatible = false,
                ),
                Event(
                    title = "Event 3",
                    startDate =
                        EventDate(
                            2024,
                            Month.MAY,
                            1,
                        ),
                    // Replace with actual EventDate structure
                    endDate = EventDate(2024, Month.MAY, 2),
                    repeatPeriod = RepeatPeriod.NEVER,
                    daysOfWeek = arrayListOf(DayOfWeek.MONDAY),
                    enabled = false,
                    incompatible = false,
                ),
                Event(
                    title = "Event 4",
                    startDate =
                        EventDate(
                            2024,
                            Month.MAY,
                            1,
                        ),
                    // Replace with actual EventDate structure
                    endDate = EventDate(2024, Month.MAY, 2),
                    repeatPeriod = RepeatPeriod.NEVER,
                    daysOfWeek = arrayListOf(DayOfWeek.MONDAY),
                    enabled = false,
                    incompatible = false,
                ),
            )

        return eventList
    }

    override suspend fun getEventFromWatch(eventNumber: Int): Event {
        return Event(
            title = "Event 10",
            startDate = EventDate(2024, Month.MAY, 1), // Replace with actual EventDate structure
            endDate = EventDate(2024, Month.MAY, 2),
            repeatPeriod = RepeatPeriod.NEVER,
            daysOfWeek = arrayListOf(DayOfWeek.MONDAY),
            enabled = false,
            incompatible = false,
        )
    }

    override fun setEvents(events: ArrayList<Event>) {
        Timber.i("Events set: $events")
    }

    override fun clearEvents() {
        Timber.i("Events cleared")
    }

    override suspend fun getSettings(): Settings {
        delay(0)

        val setting = Settings()
        setting.language = "Spanish"
        setting.timeFormat = "12h"
        setting.dateFormat = "MM:DD"

        setting.buttonTone = true
        setting.powerSavingMode = true
        setting.autoLight = true
        setting.lightDuration = "4s"

        setting.timeAdjustment = true
        setting.adjustmentTimeMinutes = 29

        return setting
    }

    override suspend fun getBasicSettings(): Settings {
        return Settings()
    }

    override suspend fun getTimeAdjustment(): TimeAdjustmentInfo {
        return TimeAdjustmentInfo(true, 30)
    }

    override fun setSettings(settings: Settings) {
        Timber.i("Settings set: $settings")
    }

    override fun disconnect() {
        Timber.i("Disconnected")
    }

    override fun isBluetoothEnabled(context: Context): Boolean {
        return false
    }

    @RequiresApi(Build.VERSION_CODES.O)
    override fun sendMessage(message: String) {
        Timber.i("Message sent: $message")
    }

    override fun sendAppNotification(notification: AppNotification) {
        Timber.i("sendAppNotification: Message sent: $notification")
    }

    override suspend fun sendAppNotificationAndWait(notification: AppNotification): org.avmedia.gshockapi.casio.NotificationSender.Outcome {
        sendAppNotification(notification)
        return org.avmedia.gshockapi.casio.NotificationSender.Outcome.SENT
    }

    override fun onNotificationSignals(onStart: () -> Unit, onLinkEnded: () -> Unit) = Unit

    override suspend fun deleteAppNotification(id: Int): org.avmedia.gshockapi.casio.NotificationSender.Outcome =
        org.avmedia.gshockapi.casio.NotificationSender.Outcome.SENT

    override fun supportsAppNotifications(): Boolean {
        return true
    }

    override fun resetHand() {
        Timber.i("Hand reset")
    }

    override fun validateBluetoothAddress(deviceAddress: String?): Boolean {
        return true
    }

    override fun preventReconnection(): Boolean {
        return true
    }

    override suspend fun getScratchpadData(): ByteArray {
        return byteArrayOf()
    }

    override suspend fun setScratchpadData(data: ByteArray) {}

    override fun isScratchpadReset(): Boolean {
        return false
    }

    override fun associate(
        context: Context,
        delegate: ICDPDelegate,
    ) {}

    override fun disassociate(
        context: Context,
        address: String,
    ) {}

    override fun getAssociationsWithNames(context: Context): List<IGShockAPI.Association> {
        return emptyList()
    }

    override fun getAssociations(context: Context): List<String> {
        return emptyList()
    }

    override fun startObservingDevicePresence(
        context: Context,
        address: String,
    ) {
    }

    override fun stopObservingDevicePresence(
        context: Context,
        address: String,
    ) {
    }

    override fun scan(
        context: Context,
        filter: (DeviceInfo) -> Boolean,
        onDeviceFound: (DeviceInfo) -> Unit,
    ) {
    }

    override fun stopScan() {
    }

    override fun startFallbackScan(
        context: Context,
        addresses: List<String>,
        pendingIntent: android.app.PendingIntent,
    ) {
    }

    override fun isConnectedTo(address: String): Boolean {
        TODO("Not yet implemented")
    }
}

/**
 * Fake watches for an app's tests of several watches: each one is a link of its own (its own job queue, cache and
 * answers), keyed by address, whose GATT records every frame and answers a read from its table of answers.
 */
@RequiresApi(Build.VERSION_CODES.O)
class MockWatches(scope: CoroutineScope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)) {
    /** The links of the fake watches, by address (upper case). */
    val links: org.avmedia.gshockapi.link.WatchLinks = org.avmedia.gshockapi.link.WatchLinks(scope)
    private val scope = scope
    private val gatts = java.util.concurrent.ConcurrentHashMap<String, MockWatchGatt>()

    private fun key(address: String) = address.uppercase()

    /**
     * Adds (or replaces the answers of) the fake watch at [address] that advertises [name]; [answers]: the reply (as the
     * manager logs it, "0x1D 00 01 ...") by the request's first bytes in hex ("1D00", "23"). Ready at once.
     */
    fun add(address: String, name: String = "CASIO GW-5600", answers: Map<String, String> = DEFAULT_ANSWERS): WatchApi {
        val gatt = MockWatchGatt(scope, answers)
        gatts[key(address)] = gatt
        val link = links.open(key(address), gatt)
        gatt.link = link
        link.watchInfo.setNameAndModel(name)
        link.watchInfo.setAddress(address)
        link.onGattReady()
        return link.api
    }

    /** The calls on the fake watch at [address]; null when there is none. */
    fun api(address: String): WatchApi? = links.api(key(address))

    /** Every frame written to the fake watch at [address], as "w 1D 00" lines. */
    fun writes(address: String): List<String> = gatts[key(address)]?.writes.orEmpty().toList()

    /** A notification the fake watch at [address] sends by itself ("0x10 ..."). */
    fun send(address: String, hex: String) {
        gatts[key(address)]?.deliver(hex)
    }

    /** Takes the fake watch at [address] away: its jobs end and its link is forgotten. */
    fun remove(address: String) {
        gatts.remove(key(address))
        links.close(key(address))
    }

    companion object {
        /** The DST and world city answers of the single-watch mock. */
        val DEFAULT_ANSWERS: Map<String, String> = mapOf(
            "1D00" to "0x1D 00 01 03 02 02 76 00 00 FF FF FF FF FF FF",
            "1E00" to "0x1E 00 02 76 EC 04 01",
            "1E01" to "0x1E 01 00 00 00 00 00",
            "1F00" to "0x1F 00 54 4F 52 4F 4E 54 4F 00 00 00 00 00 00 00 00 00 00 00",
            "1F01" to "0x1F 01 28 55 54 43 29 00 00 00 00 00 00 00 00 00 00 00 00 00",
        )
    }
}

/** The GATT of one fake watch: records each frame and answers a request it has an answer for, as its watch would. */
@RequiresApi(Build.VERSION_CODES.O)
class MockWatchGatt internal constructor(
    private val scope: CoroutineScope,
    private val answers: Map<String, String>,
) : org.avmedia.gshockapi.link.LinkGatt {
    @Volatile internal var link: org.avmedia.gshockapi.link.WatchLink? = null

    val writes = java.util.concurrent.CopyOnWriteArrayList<String>()

    override suspend fun write(channel: org.avmedia.gshockapi.casio.WatchChannel, frame: ByteArray): Boolean {
        writes += "w " + frame.joinToString(" ") { "%02X".format(it) }
        val hex = frame.joinToString("") { "%02X".format(it) }
        answers.keys.filter { hex.startsWith(it.uppercase()) }.maxByOrNull { it.length }?.let { k ->
            val reply = answers.getValue(k)
            scope.launch {
                delay(5)
                deliver(reply)
            }
        }
        return true
    }

    /** [hex] from this watch: to its link's frame sequencer and its dispatcher. */
    fun deliver(hex: String) {
        val l = link ?: return
        l.onNotification(org.avmedia.gshockapi.casio.CasioConstants.CASIO_ALL_FEATURES_CHARACTERISTIC_UUID, hex.trim().split(' ').filter { it.isNotBlank() }.mapNotNull { it.removePrefix("0x").toIntOrNull(16)?.toByte() }.toByteArray())
        l.dispatcher.onReceived(hex)
    }
}
