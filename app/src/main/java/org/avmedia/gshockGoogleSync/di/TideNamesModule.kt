package org.avmedia.gshockGoogleSync.di

import android.content.Context
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import org.avmedia.gshockGoogleSync.ui.watchhealth.TideNameStore
import org.avmedia.gshockGoogleSync.utils.LocalDataStorage

/** The names of the own tide points, kept in the app's local storage under the keys of earlier versions. */
class LocalTideNameStore @Inject constructor(@ApplicationContext private val context: Context) : TideNameStore {
    override fun name(n: Int): String = LocalDataStorage.get(context, key(n), "") ?: ""

    override fun setName(n: Int, name: String) {
        LocalDataStorage.put(context, key(n), name)
    }

    companion object {
        /** The key must not change: it is what an update finds the names under. */
        fun key(n: Int) = "tide_point_name_$n"
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class TideNamesModule {
    @Binds
    abstract fun bindTideNameStore(impl: LocalTideNameStore): TideNameStore
}
