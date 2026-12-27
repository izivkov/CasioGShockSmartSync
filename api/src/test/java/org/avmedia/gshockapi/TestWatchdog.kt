package org.avmedia.gshockapi

import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.PrintStream
import java.util.concurrent.ConcurrentHashMap
import org.junit.platform.engine.TestExecutionResult
import org.junit.platform.engine.support.descriptor.MethodSource
import org.junit.platform.launcher.TestExecutionListener
import org.junit.platform.launcher.TestIdentifier

/**
 * A per-test time limit for every unit test (registered in META-INF/services, no test opts in). A test that runs
 * longer than `gshockapi.test.timeoutSeconds` is named on the test JVM's stderr with every thread's stack, then its
 * thread is interrupted, which ends a `runBlocking` test with a failure. If it still runs [GRACE_MS] later, the test
 * JVM exits, so a hang never holds the build for longer than the limit.
 */
class TestWatchdog : TestExecutionListener {
    private class Running(val name: String, val thread: Thread, val startMs: Long, var interruptedMs: Long = 0)

    private val limitMs = (System.getProperty("gshockapi.test.timeoutSeconds")?.toLongOrNull() ?: 180L) * 1000
    private val running = ConcurrentHashMap<String, Running>()

    // Gradle captures System.err per test; the file descriptor itself reaches the build output, also when the JVM exits.
    private val err = PrintStream(FileOutputStream(FileDescriptor.err), true)

    init {
        Thread({
            while (true) {
                Thread.sleep(1_000)
                check(System.currentTimeMillis())
            }
        }, "test-watchdog").apply { isDaemon = true }.start()
    }

    override fun executionStarted(id: TestIdentifier) {
        if (id.isTest) running[id.uniqueId] = Running(name(id), Thread.currentThread(), System.currentTimeMillis())
    }

    override fun executionFinished(id: TestIdentifier, result: TestExecutionResult) {
        running.remove(id.uniqueId)
    }

    private fun name(id: TestIdentifier): String {
        val cls = (id.source.orElse(null) as? MethodSource)?.className
        return if (cls != null) "$cls.${id.legacyReportingName}" else id.legacyReportingName
    }

    private fun check(now: Long) {
        for (r in running.values) {
            if (r.interruptedMs == 0L && now - r.startMs > limitMs) {
                r.interruptedMs = now
                err.println("TEST TIMEOUT: ${r.name} ran over ${limitMs / 1000} s; interrupting it. Threads:")
                for ((t, stack) in Thread.getAllStackTraces()) {
                    err.println("\"${t.name}\" ${t.state}")
                    for (f in stack) err.println("    at $f")
                }
                r.thread.interrupt()
            } else if (r.interruptedMs != 0L && now - r.interruptedMs > GRACE_MS) {
                err.println("TEST TIMEOUT: ${r.name} did not end after the interrupt; the test JVM exits.")
                err.flush()
                Runtime.getRuntime().halt(1)
            }
        }
    }

    private companion object {
        const val GRACE_MS = 10_000L
    }
}
