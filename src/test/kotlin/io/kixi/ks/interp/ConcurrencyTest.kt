package io.kixi.ks.interp

import io.kixi.ks.CancelledError
import io.kixi.ks.DeadlockError
import io.kixi.ks.KSRuntime
import io.kixi.ks.NativeFunction
import io.kixi.ks.RuntimeError
import io.kixi.ks.TimeoutError
import io.kixi.ks.TypeError
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.PrintWriter
import java.io.StringWriter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * KS concurrency (KS-Language-Manual.md, "Concurrency"; the model is in
 * [TaskDomain]): `async`, `await`, `wait`, `scope`, `timeout`, `yield`, and
 * the host seam [Interpreter.blocking].
 *
 * What the tests pin down:
 * - a script and its tasks take turns, in the order they became ready, and a
 *   task gives up its turn only where it waits;
 * - a scope (the script, a task's body, `scope { }`, `timeout(t) { }`) ends
 *   when its tasks have ended, and a task's failure fails its scope;
 * - cancellation arrives where a task waits and at each loop turn, runs
 *   `finally`, and is not seen by `catch`.
 *
 * Most tests run in virtual time, so an hour's `wait` takes no time and the
 * order of wake-ups is exact. The few that need a real clock say so.
 */
class ConcurrencyTest : FunSpec({

    /** A script's run: what it said, line by line, and the interpreter it ran in. */
    class Run(val interp: Interpreter, private val out: StringWriter) {
        val lines: List<String> get() = out.toString().lines().filter { it.isNotEmpty() }
    }

    fun interpreter(out: StringWriter = StringWriter(), virtual: Boolean = true): Run {
        val interp = Interpreter(
            KSRuntime(
                hostLang = false,
                outputWriter = PrintWriter(out, true),
                errorWriter = PrintWriter(StringWriter(), true),
                colorOutput = false
            )
        )
        if (virtual) interp.concurrency.virtualTime = true
        return Run(interp, out)
    }

    /** Runs [source] in virtual time (or by the real clock) and returns what it said. */
    fun run(source: String, virtual: Boolean = true): List<String> =
        interpreter(virtual = virtual).also { it.interp.execute(source.trimIndent()) }.lines

    // ------------------------------------------------------------------
    // async and await
    // ------------------------------------------------------------------

    test("await gives a task's value") {
        run(
            """
            let a = async { 20 + 1 }
            let b = async { "x" }
            say await(a) * 2
            say await(b)
            """
        ) shouldBe listOf("42", "x")
    }

    test("a task first runs when the task that started it waits") {
        run(
            """
            let t = async { say "task" }
            say "started"
            await(t)
            say "awaited"
            """
        ) shouldBe listOf("started", "task", "awaited")
    }

    test("ready tasks run in the order they were started") {
        run(
            """
            for i in 1..4 { async { say "task ${'$'}i" } }
            say "main"
            """
        ) shouldBe listOf("main", "task 1", "task 2", "task 3", "task 4")
    }

    test("a task made in a for loop keeps that turn's value") {
        run(
            """
            var tasks = []
            for w in ["A1", "B2", "C3"] { tasks += async { w } }
            say await(tasks)
            var fs = []
            for i in 1..3 { fs += { -> i * 10 } }
            say fs.map { f -> f() }
            """
        ) shouldBe listOf("[A1, B2, C3]", "[10, 20, 30]")
    }

    test("await takes a list of tasks and gives their values in the list's order") {
        run(
            """
            let tasks = [3, 1, 2].map { n -> async { wait(n * 1s); n * 10 } }
            say await(tasks)
            """
        ) shouldBe listOf("[30, 10, 20]")
    }

    test("a task can be awaited more than once, and by another task") {
        run(
            """
            let t = async { wait(1s); 7 }
            let u = async { await(t) + 1 }
            say await(t)
            say await(t)
            say await(u)
            """
        ) shouldBe listOf("7", "7", "8")
    }

    test("a script's value is its last expression, tasks or not") {
        val r = interpreter()
        r.interp.execute("let t = async { wait(1s); 5 }\nawait(t) + 1") shouldBe 6
    }

    test("task members and how a task prints") {
        run(
            """
            let t = async { wait(1s); 1 }
            say t.isDone
            say t
            await(t)
            say t.isDone
            say t.isFailed
            say t.isCancelled
            say t
            """
        ) shouldBe listOf("false", "<task 1: running>", "true", "false", "false", "<task 1: done>")
    }

    // ------------------------------------------------------------------
    // wait and time
    // ------------------------------------------------------------------

    test("tasks wake in the order of their deadlines") {
        run(
            """
            async { wait(30min); say "thirty" }
            async { wait(10min); say "ten" }
            async { wait(20min); say "twenty" }
            say "main"
            """
        ) shouldBe listOf("main", "ten", "twenty", "thirty")
    }

    test("virtual time jumps: an hour's wait takes no time, and the clock reads an hour") {
        val r = interpreter()
        val started = System.nanoTime()
        r.interp.execute("wait(1h)\nasync { wait(30min) }")
        (System.nanoTime() - started) shouldBeLessThan TimeUnit.SECONDS.toNanos(5)
        r.interp.concurrency.nanoTime shouldBe TimeUnit.MINUTES.toNanos(90)
    }

    test("waits in one task add up; waits in several overlap") {
        val r = interpreter()
        r.interp.execute(
            """
            let a = async { wait(2s); wait(3s) }
            let b = async { wait(4s) }
            await([a, b])
            """.trimIndent()
        )
        r.interp.concurrency.nanoTime shouldBe TimeUnit.SECONDS.toNanos(5)
    }

    test("wait takes time quantities in any time unit") {
        val r = interpreter()
        r.interp.execute("wait(500ms)\nwait(1.5s)\nwait(2min)")
        r.interp.concurrency.nanoTime shouldBe TimeUnit.MILLISECONDS.toNanos(500 + 1500 + 120_000)
    }

    test("wait by the real clock waits at least that long") {
        val started = System.nanoTime()
        run("let t = async { wait(60ms); 1 }\nwait(30ms)\nsay await(t)", virtual = false) shouldBe listOf("1")
        (System.nanoTime() - started) shouldBeGreaterThanOrEqual TimeUnit.MILLISECONDS.toNanos(60)
    }

    test("wait and await refuse what they cannot use") {
        shouldThrow<TypeError> { run("wait(5)") }.message shouldContain "wait takes a time"
        shouldThrow<TypeError> { run("wait(5cm)") }
        shouldThrow<TypeError> { run("await(3)") }.message shouldContain "await takes a task"
        shouldThrow<TypeError> { run("async(3)") }.message shouldContain "async takes a block"
        shouldThrow<RuntimeError> { run("wait(0s - 1s)") }
    }

    test("yield lets the ready tasks run, in turn") {
        run(
            """
            async { say "a1"; yield(); say "a2" }
            async { say "b1"; yield(); say "b2" }
            yield()
            say "main"
            """
        ) shouldBe listOf("a1", "b1", "main", "a2", "b2")
    }

    // ------------------------------------------------------------------
    // Scopes
    // ------------------------------------------------------------------

    test("a script ends only when its tasks have ended") {
        run(
            """
            async { wait(1h); say "late task" }
            say "end of script"
            """
        ) shouldBe listOf("end of script", "late task")
    }

    test("scope gives its block's value once every task started in it has ended") {
        run(
            """
            let total = scope {
                async { wait(2s); say "slow" }
                async { wait(1s); say "fast" }
                say "block done"
                42
            }
            say total
            """
        ) shouldBe listOf("block done", "fast", "slow", "42")
    }

    test("a task's body is a scope: the task ends when the tasks it started have") {
        run(
            """
            let outer = async {
                async { wait(5s); say "inner" }
                "outer value"
            }
            say await(outer)
            """
        ) shouldBe listOf("inner", "outer value")
    }

    test("tasks share the script's variables, one at a time") {
        run(
            """
            var count = 0
            scope {
                for i in 1..50 {
                    async {
                        let seen = count
                        wait(1ms)
                        count = count + 1
                    }
                }
            }
            say count
            """
        ) shouldBe listOf("50")
    }

    test("each task keeps its own place in the code across waits") {
        run(
            """
            fun depth(n: Int): Int {
                wait(1ms)
                return if n == 0 0 else 1 + depth(n - 1)
            }
            let a = async { depth(5) }
            let b = async { depth(9) }
            say await(a)
            say await(b)
            """
        ) shouldBe listOf("5", "9")
    }

    test("a task can wait inside a lambda given to map") {
        run(
            """
            let a = async { [1, 2, 3].map { wait(1s); it * 2 } }
            let b = async { [4, 5].map { wait(1s); it * 2 } }
            say await(a)
            say await(b)
            """
        ) shouldBe listOf("[2, 4, 6]", "[8, 10]")
    }

    test("a task can recurse deeply") {
        run(
            """
            fun sum(n: Int): Int = if n == 0 0 else n + sum(n - 1)
            say await(async { sum(900) })
            """
        ) shouldBe listOf("405450")
    }

    test("more tasks at once than the limit is an error that says so") {
        val r = interpreter()
        r.interp.concurrency.maxTasks = 10
        shouldThrow<RuntimeError> {
            r.interp.execute("for i in 1..11 { async { wait(1s) } }")
        }.message shouldContain "More than 10 tasks are running at once"
        r.interp.concurrency.liveTasks shouldBe 0
        // In batches the same work is fine.
        r.interp.execute("for b in 1..3 { scope { for i in 1..10 { async { wait(1s) } } } }")
    }

    test("hundreds of tasks at once") {
        run(
            """
            var done = 0
            scope { for i in 1..500 { async { wait(i * 1ms); done = done + 1 } } }
            say done
            """
        ) shouldBe listOf("500")
    }

    // ------------------------------------------------------------------
    // Failure
    // ------------------------------------------------------------------

    test("a task's error fails the script, after cancelling the other tasks") {
        val r = interpreter()
        val e = shouldThrow<RuntimeError> {
            r.interp.execute(
                """
                async {
                    try { wait(1h); say "never" } finally { say "sibling cleaned up" }
                }
                async { wait(1s); throw "pump jammed" }
                wait(2h)
                say "never either"
                """.trimIndent()
            )
        }
        e.message shouldContain "pump jammed"
        r.lines shouldBe listOf("sibling cleaned up")
        r.interp.concurrency.liveTasks shouldBe 0
    }

    test("an error caught inside a task goes no further") {
        run(
            """
            let t = async { try { throw "bad well" } catch e { "skipped" } }
            say await(t)
            say "script continues"
            """
        ) shouldBe listOf("skipped", "script continues")
    }

    test("catching around await is too late: the task's scope has already failed") {
        val r = interpreter()
        shouldThrow<RuntimeError> {
            r.interp.execute(
                """
                let t = async { wait(1s); throw "bad well" }
                try { await(t) } catch e { say "caught" }
                say "never"
                """.trimIndent()
            )
        }.message shouldContain "bad well"
        r.lines shouldBe emptyList()
    }

    test("a failed scope throws to its caller, who can catch it") {
        run(
            """
            let r = try {
                scope {
                    async { wait(1s); throw "bad well" }
                    async { try { wait(1h) } finally { say "cancelled" } }
                    wait(1h)
                    "never"
                }
            } catch e { "recovered" }
            say r
            """
        ) shouldBe listOf("cancelled", "recovered")
    }

    test("an error in a scope's block cancels the tasks it started") {
        run(
            """
            try {
                scope {
                    async { try { wait(1h) } finally { say "cancelled" } }
                    wait(1s)
                    throw "stop"
                }
            } catch e { say "caught" }
            """
        ) shouldBe listOf("cancelled", "caught")
    }

    test("a failure deep in a tree of tasks reaches the script") {
        shouldThrow<RuntimeError> {
            run("async { async { async { wait(1s); throw \"deep\" } } }\nwait(1h)")
        }.message shouldContain "deep"
    }

    // ------------------------------------------------------------------
    // Cancellation
    // ------------------------------------------------------------------

    test("cancel stops a task where it waits, runs finally, and skips catch") {
        run(
            """
            let t = async {
                try { wait(1h); say "never" }
                catch e { say "catch must not see a cancellation" }
                finally { say "finally" }
            }
            wait(1s)
            t.cancel()
            say t.isCancelled
            try { await(t) } catch e: CancelledError { say "await: cancelled" }
            say t.isDone
            say t
            """
        ) shouldBe listOf("true", "finally", "await: cancelled", "true", "<task 1: cancelled>")
    }

    test("cancel reaches the tasks a task started") {
        run(
            """
            let t = async {
                async { try { wait(1h) } finally { say "inner stopped" } }
                try { wait(1h) } finally { say "outer stopped" }
            }
            wait(1s)
            t.cancel()
            """
        ) shouldBe listOf("outer stopped", "inner stopped")
    }

    test("a task cancelled before it ran never runs") {
        run(
            """
            let t = async { say "never" }
            t.cancel()
            say "end"
            """
        ) shouldBe listOf("end")
    }

    test("a loop that never waits is stopped at its next turn") {
        run(
            """
            var turns = 0
            let t = async {
                while true {
                    turns = turns + 1
                    if turns == 3 { yield() }
                }
            }
            yield()
            t.cancel()
            yield()
            say turns
            """
        ) shouldBe listOf("3")
    }

    // ------------------------------------------------------------------
    // timeout
    // ------------------------------------------------------------------

    test("timeout gives the block's value when it is in time") {
        run("say timeout(10s) { wait(1s); \"in time\" }") shouldBe listOf("in time")
    }

    test("timeout throws TimeoutError, which a script can catch, and cancels what the block started") {
        val r = interpreter()
        r.interp.execute(
            """
            let got = try {
                timeout(30s) {
                    async { try { wait(1h) } finally { say "reader stopped" } }
                    wait(1h)
                    "never"
                }
            } catch e: TimeoutError { "timed out" }
            say got
            """.trimIndent()
        )
        r.lines shouldBe listOf("reader stopped", "timed out")
        r.interp.concurrency.nanoTime shouldBe TimeUnit.SECONDS.toNanos(30)
        shouldThrow<TimeoutError> { run("timeout(1s) { wait(2s) }") }.message shouldContain "Timed out after 1s"
    }

    test("an outer timeout ends a scope that is waiting for its tasks") {
        run(
            """
            try {
                timeout(5s) {
                    scope { async { try { wait(1h) } finally { say "stopped" } } }
                }
            } catch e: TimeoutError { say "timed out" }
            """
        ) shouldBe listOf("stopped", "timed out")
    }

    test("the inner timeout of two is the one that fires") {
        run(
            """
            let r = timeout(1h) {
                try { timeout(1s) { wait(1min) } } catch e: TimeoutError { "inner" }
            }
            say r
            """
        ) shouldBe listOf("inner")
    }

    test("timeout stops a loop that never waits (real clock)") {
        run(
            """
            var n = 0
            try { timeout(50ms) { while true { n = n + 1 } } } catch e: TimeoutError { say "stopped" }
            """,
            virtual = false
        ) shouldBe listOf("stopped")
    }

    // ------------------------------------------------------------------
    // Deadlock
    // ------------------------------------------------------------------

    test("a task that awaits itself gets a DeadlockError instead of hanging") {
        shouldThrow<DeadlockError> {
            run(
                """
                var t = nil
                t = async { await(t) }
                await(t)
                """
            )
        }
    }

    test("two tasks that await each other get a DeadlockError") {
        run(
            """
            var a = nil
            var b = nil
            a = async { try { await(b) } catch e: DeadlockError { "a: deadlock" } }
            b = async { try { await(a) } catch e: DeadlockError { "b: deadlock" } }
            say await(a)
            say await(b)
            """
        ) shouldBe listOf("a: deadlock", "b: deadlock")
    }

    // ------------------------------------------------------------------
    // The manual's examples (KS-Language-Manual.md, section 35), as written there
    // ------------------------------------------------------------------

    val readPlate = """
        fun readPlate(name: String): Int {
            wait(2s)
            return name.length
        }
    """.trimIndent()

    test("manual: async and await") {
        val r = interpreter()
        r.interp.execute(
            readPlate + "\n" + """
            let a = async { readPlate("P1") }
            let b = async { readPlate("Plate2") }
            say await(a) + await(b)
            let wells = ["A1", "A2", "A3"]
            let readings = await(wells.map { w -> async { readPlate(w) } })
            say readings
            """.trimIndent()
        )
        r.lines shouldBe listOf("8", "[2, 2, 2]")
        r.interp.concurrency.nanoTime shouldBe TimeUnit.SECONDS.toNanos(4)     // two rounds of 2 seconds
    }

    test("manual: scopes") {
        run(
            """
            async { wait(1s); say "task done" }
            say "last line"
            """
        ) shouldBe listOf("last line", "task done")
        run(
            """
            var done = 0
            scope {
                for w in ["A1", "A2", "A3"] {
                    async { wait(1s); done += 1 }
                }
            }
            say done
            """
        ) shouldBe listOf("3")
    }

    test("manual: failure, timeout, cancel and yield") {
        run(
            readPlate + "\n" + """
            let result = try {
                scope {
                    async { wait(1s); throw "pump jammed" }
                    async { wait(1h); say "never said" }
                    "never returned"
                }
            } catch(e) {
                "stopped: ${'$'}e"
            }
            say result
            let t = async { try { readPlate("P1") } catch(e) { 0 } }
            say await(t)
            let reading = try {
                timeout(30s) { readPlate("P1") }
            } catch(e: TimeoutError) {
                nil
            }
            say reading
            say try { timeout(1s) { readPlate("P1") } } catch(e: TimeoutError) { nil }
            let c = async {
                try { wait(1h) } finally { say "lid closed" }
            }
            wait(1s)
            c.cancel()
            var steps = 0
            fun step(i: Int) { steps += 1 }
            for i in 1..3000 {
                step(i)
                if i % 1000 == 0 { yield() }
            }
            say steps
            """.trimIndent()
        ) shouldBe listOf("stopped: [7:27] pump jammed", "2", "2", "nil", "lid closed", "3000")
    }

    // ------------------------------------------------------------------
    // Names, reuse, and scripts without tasks
    // ------------------------------------------------------------------

    test("a script's own names win over the built-ins") {
        run(
            """
            let wait = 3
            fun async(x) = x + 1
            say wait
            say async(1)
            """
        ) shouldBe listOf("3", "2")
    }

    test("a script that uses no concurrency starts no task and runs on its caller's thread") {
        val interp = Interpreter(KSRuntime(hostLang = false))
        var ranOn: Thread? = null
        interp.define("here", NativeFunction("here", 0) { _ -> ranOn = Thread.currentThread(); null })
        interp.execute("var n = 0\nfor i in 1..10 { n = n + i }\nhere()\nn") shouldBe 55
        ranOn shouldBe Thread.currentThread()
        interp.concurrency.tasksStarted shouldBe 0
    }

    test("a second thread cannot run a script while one is running") {
        val r = interpreter(virtual = false)
        val waiting = CountDownLatch(1)
        r.interp.define("mark", NativeFunction("mark", 0) { _ -> waiting.countDown(); null })
        val first = Thread { runCatching { r.interp.execute("mark()\nwait(1h)") } }
        first.start()
        waiting.await(10, TimeUnit.SECONDS) shouldBe true
        shouldThrow<IllegalStateException> { r.interp.execute("1 + 1") }.message shouldContain "already running"
        r.interp.concurrency.cancelAll()
        first.join(10_000)
        first.isAlive shouldBe false
        r.interp.execute("1 + 1") shouldBe 2
    }

    test("a host can turn concurrency off: the six names are then an error that says why") {
        val interp = Interpreter(KSRuntime(hostLang = false).withConcurrency(false))
        for (use in listOf("wait(1h)", "async { 1 }", "await(3)", "scope { 1 }", "timeout(1s) { 1 }", "yield()")) {
            shouldThrow<RuntimeError> { interp.execute(use) }.message shouldContain "is not available here"
        }
        interp.concurrency.tasksStarted shouldBe 0
        // Everything else runs as before, and a script's own name is still its own.
        interp.execute("fun wait(n: Int) = n + 1\nwait(1)") shouldBe 2
    }

    test("an interpreter runs script after script, each with its own tasks") {
        val r = interpreter()
        r.interp.execute("var total = 0\nasync { wait(1s); total = total + 1 }")
        r.interp.execute("async { wait(1s); total = total + 10 }")
        r.interp.execute("say total")
        r.lines shouldBe listOf("11")
    }

    test("a failed run leaves the interpreter usable") {
        val r = interpreter()
        shouldThrow<RuntimeError> { r.interp.execute("async { throw \"x\" }\nwait(1s)") }
        r.interp.execute("say await(async { 1 })")
        r.lines shouldBe listOf("1")
    }

    test("a function the host calls directly may start tasks; the call returns when they have ended") {
        val r = interpreter()
        r.interp.execute("var done = 0\nfun work() { async { wait(1s); done = 1 }\n \"started\" }")
        val work = r.interp.environment.getFunction("work", null)
        r.interp.callFunction(work, emptyList(), null) shouldBe "started"
        r.interp.execute("say done")
        r.lines shouldBe listOf("1")
    }

    // ------------------------------------------------------------------
    // The host seam: Interpreter.blocking
    // ------------------------------------------------------------------

    test("blocking host calls overlap, and other tasks run meanwhile (real clock)") {
        val r = interpreter(virtual = false)
        val bothIn = CountDownLatch(2)
        r.interp.define("move", NativeFunction("move", 1) { args ->
            r.interp.blocking {
                bothIn.countDown()
                // Returns only when the other task's call is in progress too.
                bothIn.await(10, TimeUnit.SECONDS) shouldBe true
                "moved ${args[0]}"
            }
        })
        r.interp.execute(
            """
            let a = async { move("arm") }
            let b = async { move("lid") }
            say await(a)
            say await(b)
            """.trimIndent()
        )
        r.lines shouldBe listOf("moved arm", "moved lid")
    }

    test("cancelling a task interrupts its blocking host call (real clock)") {
        val r = interpreter(virtual = false)
        val entered = CountDownLatch(1)
        var interrupted = false
        r.interp.define("hang", NativeFunction("hang", 0) { _ ->
            r.interp.blocking {
                entered.countDown()
                try { Thread.sleep(60_000) } catch (e: InterruptedException) { interrupted = true }
                null
            }
        })
        r.interp.define("entered", NativeFunction("entered", 0) { _ ->
            r.interp.blocking { entered.await(10, TimeUnit.SECONDS) }
        })
        r.interp.execute(
            """
            let t = async { try { hang() } finally { say "released" } }
            entered()
            t.cancel()
            """.trimIndent()
        )
        interrupted shouldBe true
        r.lines shouldBe listOf("released")
    }

    test("blocking with no tasks in play just runs the block") {
        val interp = Interpreter(KSRuntime(hostLang = false))
        interp.blocking { 6 * 7 } shouldBe 42
        interp.execute("let n = 5")
        interp.define("six", NativeFunction("six", 0) { _ -> interp.blocking { 6 } })
        interp.execute("six() * 7") shouldBe 42
        interp.concurrency.tasksStarted shouldBe 0
    }

    test("a cancelled script ends with CancelledError, however the cancellation is timed") {
        // The host cancels from its own thread at once: sometimes before the script
        // has parked in wait, sometimes after. Neither may be lost.
        repeat(300) {
            val r = interpreter(virtual = false)
            val entered = CountDownLatch(1)
            r.interp.define("mark", NativeFunction("mark", 0) { _ -> entered.countDown(); null })
            val canceller = Thread {
                entered.await(10, TimeUnit.SECONDS)
                r.interp.concurrency.cancelAll()
            }
            canceller.start()
            shouldThrow<CancelledError> { r.interp.execute("mark()\nwait(1h)") }
            canceller.join()
        }
    }

    test("cancelAll before a script starts does nothing, or with orNext stops the next one at its start") {
        val r = interpreter()
        r.interp.concurrency.cancelAll()
        r.interp.execute("say 1")
        r.interp.concurrency.cancelAll(orNext = true)
        shouldThrow<CancelledError> { r.interp.execute("say 2") }
        r.interp.execute("say 3")       // only the next one
        r.lines shouldBe listOf("1", "3")
    }

    test("a timeout by the real clock is never lost, however it is timed") {
        run(
            """
            var n = 0
            for i in 1..300 {
                try { timeout(1ms) { wait(1h) } } catch e: TimeoutError { n = n + 1 }
            }
            say n
            """,
            virtual = false
        ) shouldBe listOf("300")
    }
})
