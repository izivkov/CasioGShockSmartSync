package org.avmedia.gshockapi

import org.avmedia.gshockapi.casio.WatchQueue
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Kotlin standard library on the test classpath is at least as new as the compiler that built the library. An
 * older one fails on the newer coroutine debug metadata ("Debug metadata version mismatch") when the stack trace of a
 * cancelled coroutine is recovered, and that coroutine never ends: the tests hang instead of failing.
 */
class KotlinRuntimeTest {
    @Test fun theStandardLibraryIsAsNewAsTheCompiler() {
        val mv = WatchQueue::class.java.getAnnotation(Metadata::class.java)!!.metadataVersion
        assertTrue(
            "Compiled by Kotlin ${mv[0]}.${mv[1]}, but the standard library is ${KotlinVersion.CURRENT}: align kotlin in libs.versions.toml with the app",
            KotlinVersion.CURRENT.isAtLeast(mv[0], mv[1]),
        )
    }
}
