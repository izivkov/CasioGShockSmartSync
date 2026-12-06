package org.avmedia.gshockGoogleSync.session

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** The library is the single source of truth for H5600-family and always-connected model classification. */
class AlwaysConnectedSourceTest {
    @Test
    fun appCodeDoesNotUseAnAppSideModelOverride() {
        val root = File("src/main/java")
        val files = listOf(root, File("../h5600-support/src/main/java")).flatMap { r -> r.walkTopDown().filter { it.extension == "kt" }.toList() }
        assertTrue("sources not found from ${File(".").absolutePath}", files.isNotEmpty())
        val duplicateClassifiers = files.flatMap { f ->
            f.readLines().mapIndexedNotNull { i, line ->
                if ("WatchModelOverride" in line) "${f.path}:${i + 1}" else null
            }
        }
        assertTrue("use WatchInfo model classification: $duplicateClassifiers", duplicateClassifiers.isEmpty())
    }
}
