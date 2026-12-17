package io.kixi.ks.interp

import io.kixi.ks.ArityError
import io.kixi.ks.Callable
import io.kixi.ks.RuntimeError
import io.kixi.ks.SourceLocation
import io.kixi.ks.TypeError
import io.kixi.uom.Quantity
import io.kixi.uom.Time

/**
 * KS's built-in functions for concurrency: `async`, `attempt`, `await`,
 * `wait`, `scope`, `timeout` and `yield`. See [TaskDomain] for the model.
 *
 * They are found by name after a script's own variables and functions (see
 * `Interpreter.lookupIdentifier`), so a script that already uses one of these
 * names for something of its own keeps working.
 *
 * ```
 * let a = async { readPlate("P1") }
 * let b = async { readPlate("P2") }
 * say await(a) + await(b)
 *
 * wait(500ms)
 * let reading = timeout(30s) { instrument.read() }
 * ```
 */
internal object TaskBuiltins {

    private class Builtin(
        val name: String,
        val body: (Interpreter, List<Any?>, SourceLocation?) -> Any?
    ) : Callable {
        override fun call(interpreter: Interpreter, arguments: List<Any?>, location: SourceLocation?): Any? =
            body(interpreter, arguments, location)

        override fun toString(): String = "<built-in fun $name>"
    }

    /** The built-in called [name], or null. */
    fun find(name: String): Callable? = ALL[name]

    /** The built-ins' names, for tools. */
    val names: Set<String> get() = ALL.keys

    private val ALL: Map<String, Callable> = listOf(
        Builtin("async") { interp, args, loc ->
            val body = block("async", args, 1, loc)
            interp.withTasks { d, me -> d.spawn(me, loc, tolerant = false) { body.call(interp, emptyList(), loc) } }
        },
        Builtin("attempt") { interp, args, loc ->
            val body = block("attempt", args, 1, loc)
            interp.withTasks { d, me -> d.spawn(me, loc, tolerant = true) { body.call(interp, emptyList(), loc) } }
        },
        Builtin("await") { interp, args, loc ->
            if (args.size != 1) throw ArityError("await", 1, args.size, loc)
            when (val target = args[0]) {
                is KSTask -> interp.withTasks { d, me -> d.await(me, target, loc) }
                is Iterable<*> -> {
                    val tasks = target.map { it as? KSTask ?: throw notATask(it, loc) }
                    interp.withTasks { d, me -> tasks.map { d.await(me, it, loc) } }
                }
                else -> throw notATask(target, loc)
            }
        },
        Builtin("wait") { interp, args, loc ->
            if (args.size != 1) throw ArityError("wait", 1, args.size, loc)
            val nanos = nanos("wait", args[0], loc)
            interp.withTasks { d, me -> d.sleep(me, nanos, loc) }
            null
        },
        Builtin("scope") { interp, args, loc ->
            val body = block("scope", args, 1, loc)
            interp.withTasks { d, me -> d.scoped(me) { body.call(interp, emptyList(), loc) } }
        },
        Builtin("timeout") { interp, args, loc ->
            val body = block("timeout", args, 2, loc)
            val nanos = nanos("timeout", args[0], loc)
            val describe = interp.stringify(args[0])
            interp.withTasks { d, me -> d.timeout(me, nanos, describe, loc) { body.call(interp, emptyList(), loc) } }
        },
        Builtin("yield") { interp, args, loc ->
            if (args.isNotEmpty()) throw ArityError("yield", 0, args.size, loc)
            interp.withTasks { d, me -> d.yieldNow(me) }
            null
        }
    ).associateBy { it.name }

    /** The block a built-in runs: its last argument, of [count]. */
    private fun block(name: String, args: List<Any?>, count: Int, loc: SourceLocation?): Callable {
        if (args.size != count) throw ArityError(name, count, args.size, loc)
        return args.last() as? Callable ?: throw TypeError(
            "$name takes a block: $name${if (count == 2) "(30s)" else ""} { ... }", loc
        )
    }

    private fun notATask(value: Any?, loc: SourceLocation?) = TypeError(
        "await takes a task (what async or attempt gives) or a list of tasks, not ${value?.let { it::class.simpleName } ?: "nil"}", loc
    )

    /** A time quantity (`500ms`, `2s`, `5min`) or a `Duration`, in nanoseconds. */
    private fun nanos(name: String, value: Any?, loc: SourceLocation?): Long {
        val seconds: Double = when {
            value is Quantity<*> && value.unit is Time -> value.value.toDouble() * value.unit.factor.toDouble()
            value is java.time.Duration -> value.toNanos() / 1e9
            value is kotlin.time.Duration -> value.inWholeNanoseconds / 1e9
            else -> throw TypeError("$name takes a time, such as 500ms, 2s or 5min", loc)
        }
        if (seconds < 0 || seconds.isNaN()) throw RuntimeError("$name takes a time of zero or more", loc)
        val nanos = seconds * 1e9
        return if (nanos >= Long.MAX_VALUE / 2) Long.MAX_VALUE / 2 else Math.round(nanos)
    }
}
