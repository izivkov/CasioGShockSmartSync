package org.avmedia.gshockapi.driver

import android.os.Build
import androidx.annotation.RequiresApi

/**
 * The other StandardProtocol models (standard.json, ecb.json, abl.json in the library's resources): the same frames and
 * the same code parts as the GMW-B5000 family ([GmwDriver]): the button tone, the alarm writer's "one time" rule, and
 * time sync, world cities, DST, reminders, battery level, temperature and steps on today's link code. The files say
 * which of these each model has, as the model table does. These watches do not keep the connection.
 */
@RequiresApi(Build.VERSION_CODES.O)
class StandardDriver(file: DataFile) : GmwDriver(file)

/** The Standard family's code driver, for any file that names family "standard". */
@RequiresApi(Build.VERSION_CODES.O)
class StandardFamily : DriverFamily {
    override val family: String = "standard"

    override fun create(file: DataFile): WatchDriver = StandardDriver(file)
}
