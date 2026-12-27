package org.avmedia.gshockapi.link

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.avmedia.gshockapi.log.TestLog
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** A closed link's frame loop ends: before, each released connection left its link and a coroutine behind for good. */
class ClosedLinkFrameLoopTest {
    init { TestLog.install() }

    @get:Rule val timeout: Timeout = Timeout.seconds(15)

    @Test fun closingALinkEndsItsFrameLoop() = runBlocking {
        val job = SupervisorJob()
        val links = WatchLinks(CoroutineScope(job + Dispatchers.Default))
        val before = job.children.count()
        readyLink(links, "C1", FakeGatt())
        readyLink(links, "C2", FakeGatt())
        assertTrue(job.children.count() >= before + 2)
        links.close("C1")
        links.close("C2")
        waitUntil("the closed links' coroutines ended") { job.children.none { it.isActive } }
    }
}
