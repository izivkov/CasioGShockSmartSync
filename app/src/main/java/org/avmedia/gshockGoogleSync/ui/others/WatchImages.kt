package org.avmedia.gshockGoogleSync.ui.others

import org.avmedia.gshockGoogleSync.R

/** The picture of a watch by its Bluetooth name; the GW-B5600 when the model is not known. */
fun watchImageResId(watchName: String): Int = when {
    // Before the GA/GW checks: "ABL-100WE" contains neither, but keep it first so the more specific model always wins.
    "ABL" in watchName -> R.drawable.abl_100we
    "GA" in watchName || "GMA" in watchName -> R.drawable.ga_b2100
    "GW" in watchName || "GMW" in watchName -> R.drawable.gw_b5600
    "H5600" in watchName -> R.drawable.dw_h5600
    "DW" in watchName || "DMW" in watchName -> R.drawable.dw_b5600
    "ECB" in watchName -> R.drawable.ecb_30d
    "OCW-S400" in watchName -> R.drawable.ocw_s400
    else -> R.drawable.gw_b5600
}
