package org.avmedia.gshockGoogleSync.ui.others

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.IntentSender
import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.avmedia.gshockGoogleSync.R
import org.avmedia.gshockGoogleSync.di.GShockRepository
import org.avmedia.gshockGoogleSync.pairing.CompanionDeviceCoordinator
import org.avmedia.gshockGoogleSync.session.SessionManager
import org.avmedia.gshockGoogleSync.utils.LocalDataStorage
import org.avmedia.gshockapi.ICDPDelegate
import timber.log.Timber

@HiltViewModel
class PreConnectionViewModel
@Inject
constructor(
    private val api: GShockRepository,
    private val sessionManager: SessionManager,
    private val companionDeviceCoordinator: CompanionDeviceCoordinator,
    @param:ApplicationContext private val appContext: Context
) : ViewModel() {

    // Constants for internal state keys and strings
    private companion object {
        const val KEY_LAST_DEVICE_NAME = "LastDeviceName"
        const val KEY_LAST_DEVICE_ADDRESS = "LastDeviceAddress"
        const val PREFIX_CASIO = "CASIO"
    }

    private val noWatchString = appContext.getString(R.string.no_watch)
    private val _watchName = MutableStateFlow(noWatchString)
    val watchName: StateFlow<String> = _watchName

    private val _triggerPairing = MutableStateFlow(false)
    val triggerPairing: StateFlow<Boolean> = _triggerPairing

    data class DeviceItem(
        val name: String,
        val address: String,
        val isLastUsed: Boolean = false,
        val isAlwaysConnected: Boolean = false,
        val allowConnection: Boolean = false,
    )

    /** Watches the person removed in this run: they stay out of the list even if the system still reports them for a moment. */
    private val removedAddresses: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf())

    private val _pairedDevices = MutableStateFlow<List<DeviceItem>>(emptyList())
    val pairedDevices: StateFlow<List<DeviceItem>> = _pairedDevices

    private val _showPreparing = MutableStateFlow(false)
    val showPreparing: StateFlow<Boolean> = _showPreparing

    init {
        viewModelScope.launch {
            val savedName = LocalDataStorage.get(appContext, KEY_LAST_DEVICE_NAME, noWatchString) ?: noWatchString
            _watchName.value = savedName
            loadPairedDevices()
        }
        viewModelScope.launch {
            org.avmedia.gshockGoogleSync.session.AlwaysConnectedAllow.enabledAddresses.collect {
                loadPairedDevices()
            }
        }
        observeConnectedWatch()
    }

    /**
     * Follows the watch of the current connection. Only changes after this ViewModel was created are
     * handled; the last known name and address are loaded from storage in [init].
     */
    private fun observeConnectedWatch() {
        viewModelScope.launch {
            sessionManager.sessionState
                .map { it.watch.name }
                .distinctUntilChanged()
                .drop(1)
                .collect { name ->
                    if (name.isNotBlank() && !org.avmedia.gshockGoogleSync.session.BackgroundConnection.active) _watchName.value = name
                }
        }
        viewModelScope.launch {
            sessionManager.sessionState
                .map { it.watch.address }
                .distinctUntilChanged()
                .drop(1)
                .collect { address ->
                    // A background read does not move the red arrow: the last connected watch is the one the person used.
                    if (address.isNotBlank() && !org.avmedia.gshockGoogleSync.session.BackgroundConnection.active) {
                        LocalDataStorage.put(appContext, KEY_LAST_DEVICE_ADDRESS, address)
                        loadPairedDevices()
                    }
                }
        }
    }

    /**
     * The switch on a watch that tries to connect all the time: on allows it to connect (and connects it now), and the
     * session turns it off again when that connection ends. Off withdraws the permission.
     */
    fun toggleAllowConnection(address: String, enabled: Boolean) {
        viewModelScope.launch {
            val sanitized = org.avmedia.gshockGoogleSync.utils.Utils.sanitizeMacAddress(address)
            org.avmedia.gshockGoogleSync.session.AlwaysConnectedAllow.setEnabled(sanitized, enabled)
            if (enabled) {
                companionDeviceCoordinator.connectNow(sanitized)
            }
            loadPairedDevices()
        }
    }


    fun hidePreparing() {
        _showPreparing.value = false
    }

    private fun showPreparingUi() {
        _showPreparing.value = true
    }

    private fun hidePreparingUi() {
        _showPreparing.value = false
    }

    fun associateWithUi(context: Context, delegate: ICDPDelegate) {
        try {
            if (context is android.app.Activity && context.isFinishing) {
                delegate.onError(appContext.getString(R.string.pairing_activity_finishing))
                return
            }

            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                showPreparingUi()
            }

            associate(context, object : ICDPDelegate {
                override fun onChooserReady(chooserLauncher: IntentSender) {
                    hidePreparingUi()
                    delegate.onChooserReady(chooserLauncher)
                }

                override fun onError(error: String) {
                    hidePreparingUi()
                    delegate.onError(error)
                }
            })
        } catch (e: Exception) {
            hidePreparingUi()
            delegate.onError(appContext.getString(R.string.pairing_failed_generic, e.message ?: "Unknown error"))
        }
    }

    fun loadPairedDevices() {
        viewModelScope.launch {
            companionDeviceCoordinator.ensureLocalStorageCleaned()
            val associations = api.getAssociationsWithNames(appContext)
            val lastAddress = LocalDataStorage.get(appContext, KEY_LAST_DEVICE_ADDRESS, "")

            val associationsByAddress = associations.associateBy { it.address.uppercase() }
            val allAddresses = (associations.map { it.address } + LocalDataStorage.getDeviceAddresses(appContext))
                .distinctBy { it.uppercase() }
                .filter { normalizedAddress(it) !in removedAddresses }

            val items = allAddresses.map { address ->
                val association = associationsByAddress[address.uppercase()]
                val isLastUsed = address.equals(lastAddress, ignoreCase = true)
                val name = association?.name?.takeIf { it.isNotBlank() }
                    ?: LocalDataStorage.getDeviceName(appContext, address)
                    ?: noWatchString
                val isAlwaysConnected = org.avmedia.gshockGoogleSync.session.WatchModelOverride.isAlwaysConnected(name)
                DeviceItem(
                    name, address, isLastUsed, isAlwaysConnected,
                    isAlwaysConnected && org.avmedia.gshockGoogleSync.session.AlwaysConnectedAllow.isEnabled(address)
                )
            }

            _pairedDevices.value = formatDeviceNames(items)
        }
    }

    private fun formatDeviceNames(items: List<DeviceItem>): List<DeviceItem> {
        val nameCount: MutableMap<String, Int> = mutableMapOf()
        val result: MutableList<DeviceItem> = mutableListOf()

        items.forEach { item ->
            val baseName = item.name.removePrefix(PREFIX_CASIO).trim()
            nameCount[baseName] = nameCount.getOrDefault(baseName, 0) + 1
        }

        val currentCount: MutableMap<String, Int> = mutableMapOf()
        items.forEach { item ->
            val baseName = item.name.removePrefix(PREFIX_CASIO).trim()
            val total = nameCount[baseName] ?: 1
            val formattedName = if (total > 1) {
                val index = currentCount.getOrDefault(baseName, 0) + 1
                currentCount[baseName] = index
                "$baseName-$index"
            } else {
                baseName
            }
            result.add(item.copy(name = formattedName))
        }
        return result
    }

    fun associate(context: Context, delegate: ICDPDelegate) {
        api.associate(context, delegate)
    }

    fun setDevice(address: String, name: String) {
        removedAddresses.remove(normalizedAddress(address))
        viewModelScope.launch {
            try {
                val logDetails: Map<String, String> = mapOf(
                    "address" to address,
                    "name" to name,
                    "action" to "setting_device"
                )
                Timber.i("Updating local storage: $logDetails")

                LocalDataStorage.putAndWait(appContext, KEY_LAST_DEVICE_ADDRESS, address)
                LocalDataStorage.addDeviceAddress(appContext, address)
                LocalDataStorage.putAndWait(appContext, KEY_LAST_DEVICE_NAME, name)
                LocalDataStorage.setDeviceName(appContext, address, name)

                _watchName.value = name

                // Re-sync all associations so CDM presence observers and the BLE
                // fallback scan are rebuilt for the full, current device list.
                companionDeviceCoordinator.syncAssociations()

                loadPairedDevices()

            } catch (e: Exception) {
                Timber.e(e, "Failed to set device")
            }
        }
    }

    /**
     * The (-) of a watch: it leaves the list at once and is unpaired. The unpairing removes the system association (which
     * also drops the bond) and the stored address, in the spelling of the list and the sanitized one: a stored address
     * that is spelled otherwise would leave the watch in the list.
     */
    @SuppressLint("MissingPermission")
    fun disassociate(context: Context, address: String) {
        removedAddresses.add(normalizedAddress(address))
        _pairedDevices.update { it.without(address) }
        val sanitized = org.avmedia.gshockGoogleSync.utils.Utils.sanitizeMacAddress(address)
        org.avmedia.gshockGoogleSync.session.AlwaysConnectedAllow.turnOff(sanitized)

        viewModelScope.launch {
            try {
                // 1. Remove the system association (clears the CDM association) and the stored address
                api.disassociate(context, sanitized)
                listOf(address, sanitized).distinct().forEach { LocalDataStorage.removeDeviceAddress(context, it) }

                // 2. The bond goes with the association (no reflection, version-aware)
                val bluetoothManager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
                val adapter = bluetoothManager.adapter
                val device: BluetoothDevice? = adapter?.getRemoteDevice(sanitized)
                device?.let { btDevice ->
                    if (btDevice.bondState != BluetoothDevice.BOND_NONE) {
                        Timber.i("Device $sanitized bonded (state: ${btDevice.bondState}). CDM disassociate initiated unbond process.")
                        // CDM disassociate often triggers bond removal automatically via broadcast
                        // Monitor existing ACTION_BOND_STATE_CHANGED receiver for completion
                    }
                }

                // 3. Clear last device if matching
                val lastAddress = LocalDataStorage.get(context, KEY_LAST_DEVICE_ADDRESS, "")
                if (lastAddress != null && normalizedAddress(address) == normalizedAddress(lastAddress)) {
                    LocalDataStorage.put(context, KEY_LAST_DEVICE_ADDRESS, "")
                    LocalDataStorage.put(context, KEY_LAST_DEVICE_NAME, noWatchString)
                    _watchName.value = noWatchString
                }

                // Re-sync all associations so the BLE fallback scan and CDM presence
                // observers are rebuilt without the removed device.
                companionDeviceCoordinator.syncAssociations()

                // Refresh UI and log
                loadPairedDevices()
                Timber.i("Device $sanitized removed from app. Bond cleanup via CDM (user may need to forget in Settings if persists).")
            } catch (e: Exception) {
                Timber.e(e, "Failed to disassociate device: $address")
            }
        }
    }

    fun onPairingTriggered() {
        _triggerPairing.value = false
    }

}

/** A Bluetooth address without its spelling: upper case, no separators. */
internal fun normalizedAddress(address: String): String = address.uppercase().filter { it.isLetterOrDigit() }

/** The list without the watch of [address], whatever the spelling of either. */
internal fun List<PreConnectionViewModel.DeviceItem>.without(address: String): List<PreConnectionViewModel.DeviceItem> =
    filterNot { normalizedAddress(it.address) == normalizedAddress(address) }
