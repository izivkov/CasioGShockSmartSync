package org.avmedia.gshockGoogleSync.receivers

import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.avmedia.gshockGoogleSync.GShockApplication
import timber.log.Timber

/**
 * Registers the device scan again when Bluetooth is turned on.
 * Registered by [GShockApplication] for the life of the process.
 */
class BluetoothStateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return

        val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
        if (state == BluetoothAdapter.STATE_ON) {
            Timber.i("BluetoothStateReceiver: BT turned ON — registering the device scan again")
            (context.applicationContext as? GShockApplication)
                ?.companionDeviceCoordinator?.onBluetoothOn()
        }
    }
}
