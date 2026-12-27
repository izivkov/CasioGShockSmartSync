package org.avmedia.gshockapi.io

/**
 * Set by the app: the place for the sunrise and sunset of a watch that takes one
 * ([org.avmedia.gshockapi.driver.Keys.ALMANAC_LOCATION]), asked at each of its time syncs: the sync writes the home
 * city's name, and a name alone leaves the watch without coordinates.
 */
object AlmanacLocation {
    /** A place and, for the log, where it came from ("the phone"); no name of the person's own place. */
    data class Place(val latitude: Double, val longitude: Double, val from: String)

    /** Given the watch's name and the time zone whose city this sync writes; null (or an answer of null) writes nothing. */
    @Volatile var provider: ((watchName: String, zoneId: String) -> Place?)? = null

    /** Told how each write of a place in a time sync ended, with the link's key. */
    @Volatile var onWritten: ((link: String, place: Place, result: org.avmedia.gshockapi.casio.WriteResult) -> Unit)? = null
}
