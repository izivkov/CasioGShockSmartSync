package org.avmedia.gshockapi.driver

import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import org.avmedia.gshockapi.link.LinkState
import org.avmedia.gshockapi.protocols.OceanusTimeSync

/**
 * The OceanusProtocol family (OCW-S400, OCW-S7000): the data file ([file], `ocw.json` in the library's resources) for
 * the automatic time adjustment (0x11), and code for what it cannot say: that setting is written only on the connection
 * kind OceanusProtocol writes its BLE settings on ([OceanusTimeSync.SETTINGS_KIND], [kindOf]), and the time sync, battery
 * level and temperature hand over to today's code on the link (OceanusProtocol's script). These watches do not keep the
 * connection ([DataFile.keepsConnection] false).
 */
@RequiresApi(Build.VERSION_CODES.O)
class OcwDriver(
    file: DataFile,
    /** The kind of the connection (the 0x10 answer), null when not known; a test passes its own. */
    private val kindOf: (WatchConnection) -> Int? = { (it as? LinkConnection)?.connectionKind() },
) : DataDriver(file) {
    override suspend fun <T : Any> get(conn: WatchConnection, key: Key<T>): DriverResult<T> {
        unsupported(key, conn)?.let { return it }
        // Battery level, the button: today's per-link calls ([LinkKeys]).
        LinkKeys.get(conn, key)?.let { return it }
        if (key == Keys.TEMPERATURE) {
            val api = (conn as? LinkConnection ?: return LinkKeys.needsLink(key)).api
            return LinkKeys.code(key) { api.getWatchTemperature() }
        }
        return super.get(conn, key)
    }

    override suspend fun <T : Any> set(conn: WatchConnection, key: Key<T>, value: T): DriverResult<Unit> {
        unsupported(key, conn)?.let { return it }
        // The time sync: OceanusProtocol's script, which itself sets the time only on connection kinds 1, 3 and 4.
        LinkKeys.set(conn, key, value)?.let { return it }
        if (key == Keys.TIME_ADJUSTMENT) {
            val kind = kindOf(conn)
            if (kind != OceanusTimeSync.SETTINGS_KIND) {
                return DriverResult.Unsupported(key.id, "${key.id} is written only on connection kind ${OceanusTimeSync.SETTINGS_KIND} ((A) held 2.5 s), this is $kind")
            }
        }
        return super.set(conn, key, value)
    }

    /** The connection changes, and on the link the button of each new connection. */
    override fun events(conn: WatchConnection): Flow<WatchEvent> {
        val link = conn as? LinkConnection ?: return super.events(conn)
        return merge(super.events(conn), conn.state.filter { it == LinkState.READY }.map { WatchEvent.ButtonPressed(link.button()) })
    }
}

/** The OceanusProtocol family's code driver, for any file that names family "ocw". */
@RequiresApi(Build.VERSION_CODES.O)
class OcwFamily : DriverFamily {
    override val family: String = "ocw"

    override fun create(file: DataFile): WatchDriver = OcwDriver(file)
}
