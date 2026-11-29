package org.avmedia.gshockGoogleSync

import org.avmedia.gshockGoogleSync.di.GShockRepository

interface IScreenManager {
    fun showContentSelector(repository: GShockRepository)
    fun showMainNavigation()
    fun showRunActionsScreen()
    fun showPreConnectionScreen()
    fun showInitialScreen()
    fun showError(message: String)
}