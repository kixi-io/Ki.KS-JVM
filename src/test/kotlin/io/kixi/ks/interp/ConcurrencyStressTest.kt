package io.kixi.ks.interp

import io.kixi.ks.CancelledError
import io.kixi.ks.KSRuntime
import io.kixi.ks.NativeFunction
import io.kixi.ks.RuntimeError
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.io.PrintWriter
import java.io.StringWriter
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * Hammers the task scheduler ([TaskDomain]) with the timings that tests of
 * single behaviours never meet.
 *
 * Script code runs one task at a time, but the scheduler itself is entered
 * from several threads at once: the timer thread (a `wait` or `timeout`
 * coming due), a host thread (Stop, an event through `submit`), and every
 * task's thread as a blocking host call returns. A mistake there shows only
 * when two of those land within microseconds of each other, and then as a
 * script that never ends or a count that is one short. These tests make those
 * meetings happen thousands of times, by the real clock, with random small
 * delays, and check what must hold however they fall:
 *
 * - every script ends (the [TaskWatchdog] reports one that does not, with what
 *   each task was doing);
 * - no task is left behind (`liveTasks` is 0) and the interpreter runs again;
 * - work that was counted in is counted out: nothing ran twice or not at all.
 *
 * Each round prints nothing unless it fails; a failure names its seed, and
 * `KS_STRESS_SEED` runs that seed again. `KS_STRESS_ROUNDS` sets how many
 * rounds each test runs (60 by default, a few seconds in all; set 2000 for a
 * long soak after touching the scheduler).
 */
class ConcurrencyStressTest : FunSpec({

    val rounds = System.getenv("KS_STRESS_ROUNDS")?.toIntOrNull() ?: 60
    val firstSeed = System.getenv("KS_STRESS_SEED")?.toLongOrNull() ?: System.nanoTime()

    val watchdog = TaskWatchdog(seconds = 120)
    beforeTest { watchdog.arm(it.name.name) }
    afterTest { watchdog.disarm() }

    fun interpreter(): Interpreter = watchdog.watch(
        Interpreter(
            KSRuntime(
                hostLang = false,
                outputWriter = PrintWriter(StringWriter(), true),
                errorWriter = PrintWriter(StringWriter(), true),
                colorOutput = false
            )
        )
    )

    /** Runs [round] once per seed, naming the seed of a round that fails. */
    fun eachRound(round: (Random, Long) -> Unit) {
        for (i in 0 until rounds) {
            val seed = firstSeed + i
            try {
                round(Random(seed), seed)
            } catch (t: Throwable) {
                throw AssertionError("Round with seed $seed failed (KS_STRESS_SEED=$seed runs it again): $t", t)
            }
        }
    }

    fun sleepMicros(micros: Int) {
        if (micros > 0) Thread.sleep((micros / 1000).toLong(), micros % 1000 * 1000)
    }

    /** A host call that blocks for up to [maxMicros], as an instrument's would. */
    fun bindBusy(interp: Interpreter, random: Random, maxMicros: Int = 300) {
        val delays = IntArray(64) { random.nextInt(maxMicros) }
        val next = AtomicInteger()
        interp.define("busy", NativeFunction("busy", 0) { _ ->
            interp.blocking {
                sleepMicros(delays[next.getAndIncrement() and 63])
                null
            }
        })
    }

    test("many tasks that wait, yield and make host calls: every step is counted once") {
        eachRound { random, _ ->
            val interp = interpreter()
            bindBusy(interp, random)
            val tasks = 5 + random.nextInt(25)
            val steps = 3 + random.nextInt(8)
            interp.execute(
                """
                var count = 0
                scope {
                    for i in 1..$tasks {
                        async {
                            for s in 1..$steps {
                                let kind = (i + s) % 4
                                if kind == 0 { wait(1ms) }
                                if kind == 1 { yield() }
                                if kind == 2 { busy() }
                                count = count + 1
                            }
                        }
                    }
                }
                count
                """.trimIndent()
            ) shouldBe tasks * steps
            interp.concurrency.liveTasks shouldBe 0
        }
    }

    test("Stop from another thread at a random moment: the script ends, stopped or finished, with nothing left") {
        eachRound { random, _ ->
            val interp = interpreter()
            bindBusy(interp, random)
            val stopAfterMicros = random.nextInt(4000)
            interp.execute("var cleaned = 0\nvar started = 0")
            val stopper = Thread {
                sleepMicros(stopAfterMicros)
                interp.concurrency.cancelAll(orNext = true)
            }
            stopper.start()
            try {
                interp.execute(
                    """
                    scope {
                        for i in 1..12 {
                            async {
                                started = started + 1
                                try {
                                    for s in 1..6 {
                                        if (i + s) % 3 == 0 { wait(1ms) }
                                        if (i + s) % 3 == 1 { busy() }
                                        if (i + s) % 3 == 2 { yield() }
                                    }
                                } finally { cleaned = cleaned + 1 }
                            }
                        }
                    }
                    """.trimIndent()
                )
            } catch (e: CancelledError) {
                // stopped in time
            }
            stopper.join()
            interp.concurrency.liveTasks shouldBe 0
            // Every task that started ran its finally, stopped or not; the script's own
            // variables are whole afterwards. (A stop that arrived after the script
            // ended stops the next one instead: that is cancelAll(orNext)'s promise.)
            val counts = try {
                interp.execute("[started, cleaned]")
            } catch (e: CancelledError) {
                interp.execute("[started, cleaned]")
            } as List<*>
            counts[1] shouldBe counts[0]
        }
    }

    test("timeouts that come due as their blocks end: each gives the value or TimeoutError, never neither") {
        eachRound { random, _ ->
            val interp = interpreter()
            bindBusy(interp, random, maxMicros = 1500)
            val limit = 1 + random.nextInt(3)
            interp.execute(
                """
                var inTime = 0
                var late = 0
                scope {
                    for i in 1..10 {
                        async {
                            try {
                                timeout(${limit}ms) {
                                    if i % 2 == 0 { wait(${limit}ms) } else { busy(); busy() }
                                }
                                inTime = inTime + 1
                            } catch(e: TimeoutError) { late = late + 1 }
                        }
                    }
                }
                inTime + late
                """.trimIndent()
            ) shouldBe 10
            interp.concurrency.liveTasks shouldBe 0
        }
    }

    test("tasks cancelling each other while they wait and call the host: all end, and each ran its finally") {
        eachRound { random, _ ->
            val interp = interpreter()
            bindBusy(interp, random)
            val n = 6 + random.nextInt(10)
            interp.execute(
                """
                var cleaned = 0
                var tasks = []
                for i in 1..$n {
                    tasks += attempt {
                        try {
                            for s in 1..8 {
                                if (i + s) % 2 == 0 { wait(1ms) } else { busy() }
                            }
                        } finally { cleaned = cleaned + 1 }
                    }
                }
                yield()
                for i in 0..${n - 1} {
                    if i % 3 == 0 { tasks[i].cancel() }
                    if i % 3 == 1 { busy() }
                }
                var ended = 0
                for t in tasks {
                    try { await(t) } catch(e: CancelledError) { nil }
                    ended = ended + 1
                }
                [ended, cleaned]
                """.trimIndent()
            ) shouldBe listOf(n, n)
            interp.concurrency.liveTasks shouldBe 0
        }
    }

    test("events from several threads while a script runs and ends: every one is handled once or refused, none is lost") {
        eachRound { random, _ ->
            val interp = interpreter()
            bindBusy(interp, random)
            interp.execute("var handled = 0")
            val errors = CopyOnWriteArrayList<Throwable>()
            val posted = AtomicInteger()
            val posters = (1..3).map { p ->
                Thread {
                    repeat(10) {
                        if (random.nextBoolean()) Thread.sleep(0, 50_000)
                        posted.incrementAndGet()
                        interp.concurrency.submit(onError = { errors.add(it) }) {
                            interp.execute("handled = handled + 1\nif handled % 3 == 0 { wait(1ms) }")
                        }
                    }
                }
            }
            posters.forEach { it.start() }
            // Scripts start and end while the events arrive, so events meet a script
            // that is starting, running, waiting, ending and absent.
            repeat(4) {
                interp.execute("scope { for i in 1..4 { async { wait(1ms); busy() } } }")
            }
            posters.forEach { it.join() }
            // An event that joined a run is one of its tasks; the last run may be an event's own.
            val until = System.nanoTime() + 30_000_000_000L
            while (!interp.concurrency.describe().startsWith("script: not running") && System.nanoTime() < until) Thread.sleep(1)
            errors shouldBe emptyList()
            interp.execute("handled") shouldBe posted.get()
            interp.concurrency.liveTasks shouldBe 0
        }
    }
})
