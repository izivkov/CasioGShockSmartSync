package org.avmedia.gshockapi.driver

import android.os.Build
import androidx.annotation.RequiresApi

/**
 * The MIP family (GW-BX5600): its data file (`mip.json` in the library's resources) with [GmwDriver] as code driver.
 * Today's code drives these models with StandardProtocol's settings, alarm and condition code and the model table's
 * flags, which give the same frames as for the GMW-BZ5000, so the same code covers what the file cannot say (the
 * button tone, the alarm writer's "one time" rule, temperature). The time sync stays today's: the driver's time key
 * calls the link's setTime, whose protocol is still MipProtocol and so runs GwBx5600TimeIO (single-watch only).
 */
@RequiresApi(Build.VERSION_CODES.O)
class MipFamily : DriverFamily {
    override val family: String = "mip"

    override fun create(file: DataFile): WatchDriver = GmwDriver(file)
}
