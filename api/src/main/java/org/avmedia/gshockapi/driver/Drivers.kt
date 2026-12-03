package org.avmedia.gshockapi.driver

import android.os.Build
import androidx.annotation.RequiresApi
import java.util.concurrent.ConcurrentHashMap
import timber.log.Timber

/**
 * The library's drivers: the built-in family files (the H5600, GMW-B5000, GMW-BZ5000, MIP, MTG, OCW, Standard, ECB and ABL files in the library's resources) with their code
 * drivers, the other protocol families of the model table ([ProtocolDriver.BUILT_IN]), the files found on the classpath ([ModelFiles.INDEX]) or registered by the app ([files]), then the drivers
 * other libraries ship ([DriverRegistry.serviceDrivers]). A built-in one wins. Asking is cheap: a driver is made once per
 * model name and made again only after a file is registered.
 */
@RequiresApi(Build.VERSION_CODES.O)
object Drivers {
    /** The library's own family file, as a class-path resource next to this class. */
    const val H5600_FILE = "org/avmedia/gshockapi/driver/h5600.json"

    /** The library's GMW-B5000 family file. */
    const val GMW_FILE = "org/avmedia/gshockapi/driver/gmw.json"

    /** The GMW-BZ5000's model file: the GMW-B5000 family file with this model's differences. */
    const val GMW_BZ5000_FILE = "org/avmedia/gshockapi/driver/gmw-bz5000.json"

    /** The library's MIP family file (GW-BX5600). */
    const val MIP_FILE = "org/avmedia/gshockapi/driver/mip.json"

    /** The library's AnalogueProtocol family file (MTG-B1000, MTG-B3000, MTG-B3100). */
    const val MTG_FILE = "org/avmedia/gshockapi/driver/mtg.json"

    /** The library's OceanusProtocol family file (OCW-S400, OCW-S7000). */
    const val OCW_FILE = "org/avmedia/gshockapi/driver/ocw.json"

    /** The library's Standard family files (the other StandardProtocol models; [StandardDriver]). */
    const val STANDARD_FILE = "org/avmedia/gshockapi/driver/standard.json"

    /** The library's ECB file (family "standard"). */
    const val ECB_FILE = "org/avmedia/gshockapi/driver/ecb.json"

    /** The library's ABL-100WE, F-B100W and BSA-B100 file (family "standard"). */
    const val ABL_FILE = "org/avmedia/gshockapi/driver/abl.json"

    /** The library's H5600 family file, parsed and checked. */
    val h5600File: DataFile by lazy { DataFile.load(resource(H5600_FILE)).getOrThrow() }

    val files: ModelFiles by lazy {
        ModelFiles(ModelFiles.families(listOf(H5600Family(), GmwFamily(), MipFamily(), MtgFamily(), OcwFamily(), StandardFamily()))).also { f ->
            f.register(resource(H5600_FILE), fromLibrary = true).getOrThrow()
            f.register(resource(GMW_FILE), fromLibrary = true).getOrThrow()
            f.register(resource(GMW_BZ5000_FILE), fromLibrary = true).getOrThrow()
            f.register(resource(MIP_FILE), fromLibrary = true).getOrThrow()
            f.register(resource(MTG_FILE), fromLibrary = true).getOrThrow()
            f.register(resource(OCW_FILE), fromLibrary = true).getOrThrow()
            f.register(resource(STANDARD_FILE), fromLibrary = true).getOrThrow()
            f.register(resource(ECB_FILE), fromLibrary = true).getOrThrow()
            f.register(resource(ABL_FILE), fromLibrary = true).getOrThrow()
            runCatching { Drivers::class.java.classLoader?.let { f.registerClasspath(it) } }
        }
    }

    private val outside: DriverRegistry by lazy { DriverRegistry(emptyList()) }
    private val made = ConcurrentHashMap<String, WatchDriver>()
    private val none: WatchDriver = DataDriver(h5600File)

    /** Adds an app's family or model file (see [ModelFiles.register]); the drivers made so far are made again. */
    fun register(text: String): Result<String> = files.register(text).also { if (it.isSuccess) made.clear() }

    /** The driver of the watch that advertises [advertisedName], or null when no driver knows it. */
    fun driverFor(advertisedName: String): WatchDriver? {
        val name = DataFile.modelName(advertisedName)
        if (name.isEmpty()) return null
        val d = made.getOrPut(name) {
            (files.driverFor(name) ?: ProtocolDriver.BUILT_IN.firstOrNull { it.matches(advertisedName) } ?: outside.driverFor(advertisedName) ?: none)
                .also { Timber.i("Driver for $name: ${if (it === none) "none (the existing code path)" else "${it.id} (${it.javaClass.simpleName})"}") }
        }
        return d.takeIf { it !== none }
    }

    /** The capability ids of [advertisedName]'s data file (empty without a data-file driver; a [ProtocolDriver] has none). */
    fun capabilities(advertisedName: String): Set<String> =
        (driverFor(advertisedName) as? DataDriver)?.let { d -> d.file.model(advertisedName)?.capabilities(d.file.capabilities) }.orEmpty()

    /** The alarm slots of [advertisedName] (the records of its alarms setting), null without a driver that has them. */
    fun alarmCount(advertisedName: String): Int? =
        (driverFor(advertisedName) as? DataDriver)?.file?.settings?.get(Keys.ALARMS.id)?.frames?.sumOf { it.count }

    /** The watch faces of [advertisedName] (the model's count), null without a driver that says it. */
    fun faceCount(advertisedName: String): Int? = (driverFor(advertisedName) as? DataDriver)?.file?.model(advertisedName)?.faces

    /**
     * [connection] bound to its driver. A watch's own binding is its link's ([org.avmedia.gshockapi.link.WatchLink.driver],
     * reached by `watch(address).driver`); there is no "current watch" binding.
     */
    internal fun bind(connection: WatchConnection): BoundWatch = BoundWatch(connection, driverFor(connection.name))

    private fun resource(path: String): String =
        requireNotNull(Drivers::class.java.classLoader?.getResourceAsStream(path)) { "$path is not in the library" }.bufferedReader().use { it.readText() }
}
