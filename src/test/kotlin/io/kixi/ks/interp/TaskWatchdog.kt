package io.kixi.ks.interp

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Keeps a concurrency test from hanging the whole suite.
 *
 * A scheduler bug of the worst kind is a lost wake-up: a task that should run
 * again and never does, so the script never ends and neither does the test.
 * Kotest's own timeout cannot end such a test (the thread is parked, not
 * suspended), so each spec [arm]s this before a test and [disarm]s it after.
 * When a test is still running after [seconds], the watchdog prints what
 * every task of every interpreter it [watch]es was doing
 * ([TaskDomain.describe]), which is what a person needs to find the bug, and
 * cancels the scripts, which frees a test that was only slow. [disarm] then
 * fails the test with the same report.
 *
 * ```kotlin
 * val watchdog = TaskWatchdog()
 * beforeTest { watchdog.arm(it.name.name) }
 * afterTest { watchdog.disarm() }
 * val interp = watchdog.watch(Interpreter())
 * ```
 */
class TaskWatchdog(private val seconds: Long = 60) {

    private val timer = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "ks-test-watchdog").apply { isDaemon = true }
    }
    private val watched = CopyOnWriteArrayList<Interpreter>()
    private var pending: ScheduledFuture<*>? = null
    @Volatile private var report: String? = null

    /** Starts the clock for the test called [test]. */
    fun arm(test: String) {
        watched.clear()
        report = null
        pending = timer.schedule({
            val text = buildString {
                append("Concurrency test \"").append(test).append("\" was still running after ")
                append(seconds).append(" s. Its tasks:\n")
                for ((i, interp) in watched.withIndex()) {
                    append("interpreter ").append(i + 1).append('\n')
                    append(interp.concurrency.describe().prependIndent("  ")).append('\n')
                }
            }
            report = text
            System.err.println(text)
            for (interp in watched) interp.concurrency.cancelAll()
        }, seconds, TimeUnit.SECONDS)
    }

    /** [interp], which the watchdog will describe and cancel if the test runs too long. */
    fun watch(interp: Interpreter): Interpreter = interp.also { watched.add(it) }

    /** Stops the clock; fails the test if it had run out. */
    fun disarm() {
        pending?.cancel(false)
        report?.let { throw AssertionError(it) }
    }
}
