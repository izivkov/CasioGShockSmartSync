package org.avmedia.gshockapi.ble

import android.bluetooth.le.ScanResult
import org.avmedia.gshockapi.log.LogAddress
import timber.log.Timber

/**
 * Test logging of CASIO watch advertisements, before any filtering. Off by default: a scan writes one line per
 * advertisement (about 20k a run). Turned on ([enabled]) for a test, every line starts with "BLE_TEST", so it can be
 * followed with: adb logcat | grep BLE_TEST. The address is its last two bytes only.
 */
object BleTestLog {
    @Volatile var enabled: Boolean = false

    /** The button info's BTN_TEST lines (a pending request replaced, a reply with none pending): off by default too. */
    @Volatile var buttons: Boolean = false

    fun advertisement(result: ScanResult) {
        if (!enabled) return
        val name = result.scanRecord?.deviceName ?: result.device?.name ?: return
        if (!name.contains("CASIO")) return
        val address = result.device?.address ?: return
        val bytes = result.scanRecord?.bytes?.joinToString(" ") { "%02X".format(it) } ?: "-"
        Timber.i(
            "BLE_TEST adv t=${System.currentTimeMillis()} addr=${LogAddress.short(address)} name=$name rssi=${result.rssi} " +
                    "connectable=${result.isConnectable} legacy=${result.isLegacy} phy=${result.primaryPhy} " +
                    "bytes=$bytes",
        )
    }
}
