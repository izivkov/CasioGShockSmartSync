package org.avmedia.gshockGoogleSync.ui.watchhealth

/**
 * The names of the three own tide points. The watch has no name for an own point, so the app keeps them. The app provides this
 * ([TideViewModel] asks for it): where the names are kept is the app's choice, and they must survive an update.
 */
interface TideNameStore {
    /** The name of own point [n] (1 to 3); empty when it has none. */
    fun name(n: Int): String

    fun setName(n: Int, name: String)
}
