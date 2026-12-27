package org.avmedia.gshockapi.protocols

import android.os.Build
import androidx.annotation.RequiresApi
import org.avmedia.gshockapi.link.WatchLink

@RequiresApi(Build.VERSION_CODES.O)
object MipProtocol : StandardProtocol() {
    /** The GW-B5600 family's time sync, on this watch's own link ([org.avmedia.gshockapi.io.LinkMipTime]). */
    override suspend fun setTime(
        link: WatchLink,
        timeMs: Long?,
        offset: Long?,
    ) {
        link.io.mipTime.set(timeMs)
    }
}
