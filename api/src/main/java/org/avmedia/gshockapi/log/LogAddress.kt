package org.avmedia.gshockapi.log

/**
 * How a library log line names a watch's Bluetooth address: its last two bytes only ("..EE:FF"), so two watches stay
 * apart and no full address is written. The app names the watch itself where it knows the name.
 */
object LogAddress {
    /** "..EE:FF" for "AA:BB:CC:DD:EE:FF"; "?" without an address. */
    fun short(address: String?): String {
        val a = address?.trim()?.uppercase()?.takeIf { it.isNotEmpty() } ?: return "?"
        return ".." + a.takeLast(5)
    }

    /** Each address of [addresses] as [short]. */
    fun short(addresses: Collection<String>): String = addresses.joinToString { short(it) }
}
