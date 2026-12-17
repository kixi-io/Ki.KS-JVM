package io.kixi.ks.interp

import io.kixi.ks.CancelledError
import io.kixi.ks.DeadlockError
import io.kixi.ks.KSMembers
import io.kixi.ks.RuntimeError
import io.kixi.ks.SourceLocation
import io.kixi.ks.TimeoutError
import java.util.PriorityQueue
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

// ============================================================================
// Signals: how a cancelled task unwinds. Not errors, and never seen by a script.
// ============================================================================

/**
 * Unwinds a cancelled task. An [Error], not a [RuntimeError], so a script's
 * `catch` never takes it and the interpreter's own `catch (e: Exception)`
 * blocks let it through; `finally` blocks run as it passes.
 */
internal class CancelSignal : Error("task cancelled", null, false, false)

/** Unwinds a scope's owner to the frame of [scope], which has failed or timed out. */
internal class ScopeAbortSignal(val scope: TaskScope) : Error("scope aborted", null, false, false)

// ============================================================================
// Scope and task
// ============================================================================

/**
 * A group of tasks that end together: a script, a task's body, a `scope { }`
 * or a `timeout(t) { }`. Guarded by the domain's lock.
 */
internal class TaskScope(val owner: KSTask) {
    /** The scope's tasks that have not ended. */
    val children = LinkedHashSet<KSTask>()

    /** Children that have not ended. */
    var live = 0

    /** Why the scope was aborted: a child's error or a [TimeoutError]. */
    var failure: Throwable? = null

    /** True once its owner has left it. */
    var closed = false
}

/**
 * A task: what `async { ... }` gives a script. Members for scripts: `cancel()`,
 * `isDone`, `isCancelled`, `isFailed`.
 */
class KSTask internal constructor(
    private val domain: TaskDomain,
    /** 0 for the script's own (root) task; tasks are numbered in the order they start. */
    val id: Int,
    internal val parentScope: TaskScope?
) : KSMembers {

    internal enum class State { READY, RUNNING, PARKED, BLOCKING, DONE }

    /** Held (one permit) when the scheduler has given this task the baton. */
    internal val gate = Semaphore(0)
    internal var state = State.READY

    /** The task's open scopes, outermost first. Changed only under the domain's lock. */
    internal val scopes = ArrayList<TaskScope>()

    /** Tasks parked in `await` on this one. */
    internal val joiners = ArrayList<KSTask>()

    /** The task this one is parked in `await` on. */
    internal var awaiting: KSTask? = null

    /** True while parked at the end of a scope, where a cancellation is not delivered. */
    internal var inJoin = false

    /** The thread the task runs on: its own, or for the root task the script's caller's. */
    @Volatile internal var thread: Thread? = null

    /** Set when the task has something to notice at its next checkpoint. */
    @Volatile internal var signalled = false
    @Volatile internal var cancelled = false
    internal var pendingError: RuntimeError? = null

    @Volatile internal var done = false
    internal var result: Any? = null
    internal var error: Throwable? = null

    // The interpreter's per-run fields, kept here while another task has the baton.
    internal var env: Environment? = null
    internal var depth = 0
    internal var enumContext: KSEnum? = null

    /** True once the task has ended, however it ended. */
    val isDone: Boolean get() = done

    /** True once the task has been asked to stop. */
    val isCancelled: Boolean get() = cancelled

    /** True when the task ended with an error. */
    val isFailed: Boolean get() = done && !cancelled && error != null

    /** Asks the task, and every task it started, to stop where it next waits. */
    fun cancel() = domain.cancel(this)

    override fun ksMember(name: String): Any? = when (name) {
        "cancel" -> NativeCallable("cancel") { _, _ -> cancel(); null }
        "isDone" -> isDone
        "isCancelled" -> isCancelled
        "isFailed" -> isFailed
        "id" -> id
        else -> null
    }

    override fun toString(): String = "<task $id: " + when {
        !done -> "running"
        cancelled -> "cancelled"
        error != null -> "failed"
        else -> "done"
    } + ">"
}

internal class TaskTimer(val deadline: Long, val seq: Long, val action: () -> Unit) {
    var active = true
    var future: ScheduledFuture<*>? = null
}

// ============================================================================
// The domain
// ============================================================================

/**
 * The tasks of one [Interpreter]: KS's concurrency.
 *
 * ## The model
 *
 * A script and its tasks take turns on one logical thread. Each task has a
 * thread of its own, but runs only while it holds the domain's
 * baton, and hands the baton on only where it waits: `wait`, `await`,
 * `yield`, the end of a scope, or a host call made through [blocking]. So
 * script code never runs in parallel with other script code, the interpreter
 * needs no locks of its own, and a script has no data races.
 *
 * Ready tasks get the baton in the order they became ready, so a script's
 * interleaving is the same on every run (given the same timing of what it
 * waits for; with [virtualTime], exactly the same).
 *
 * ## Scopes
 *
 * Every task belongs to a [TaskScope]: the script's, a task body's, or a
 * `scope { }` / `timeout(t) { }` block's. A scope's owner leaves it only when
 * every task in it has ended. A task that fails aborts its scope: the other
 * tasks in it are cancelled and the owner gets the error (at its next wait,
 * or when it reaches the scope's end).
 *
 * ## Threads
 *
 * [lock] guards the scheduler's own state for a few instructions at a time;
 * it is never held while script code runs. The baton is a [Semaphore] per
 * task: releasing a task's gate is what lets its thread run, which also
 * publishes the interpreter's plain fields from one thread to the next.
 *
 * Every [Interpreter] has one ([Interpreter.concurrency]). A script that
 * starts no task runs on its caller's thread and costs a lock at its start
 * and end and a volatile read per loop turn.
 */
class TaskDomain internal constructor(private val interp: Interpreter) {

    private val lock = ReentrantLock()

    /** The task that holds the baton, or null when no script code is running. */
    @Volatile internal var current: KSTask? = null

    /** The script's own task: whichever host thread is running the script. */
    internal val root = KSTask(this, 0, null)

    private val ready = ArrayDeque<KSTask>()
    private val parked = LinkedHashSet<KSTask>()
    private var nextId = 1
    private var blockingCount = 0
    private var realTimers = 0
    private var timerSeq = 0L
    private val virtualTimers = PriorityQueue<TaskTimer>(compareBy<TaskTimer>({ it.deadline }, { it.seq }))
    private var virtualNow = 0L

    /**
     * With virtual time, `wait` and `timeout` use a clock that stands still
     * while any task can run and jumps to the next deadline when every task
     * is waiting. A script that waits an hour ends at once, and tasks wake in
     * exactly the order of their deadlines. For tests and simulation; set it
     * before the script runs.
     */
    @Volatile var virtualTime: Boolean = false

    /**
     * The stack, in bytes, of each task's thread. The interpreter recurses
     * once per nested call in a script, so a task needs a deep stack to
     * recurse as far as the script's own thread can. Only as much as a task
     * uses is ever committed.
     */
    @Volatile var stackSize: Long = 16L * 1024 * 1024

    /**
     * The most tasks that may be running at once. Each task has a thread of
     * its own (parked while another task has the baton), and an operating
     * system allows a process only some thousands.
     */
    @Volatile var maxTasks: Int = 2000

    /** The domain's clock, in nanoseconds: virtual time's reading, or `System.nanoTime()`. */
    val nanoTime: Long get() = if (virtualTime) lock.withLock { virtualNow } else System.nanoTime()

    /** How many tasks (not counting the script's own) have not ended. For hosts and tests. */
    val liveTasks: Int get() = lock.withLock { liveCount }
    private var liveCount = 0

    /** How many tasks this interpreter's scripts have started so far. */
    val tasksStarted: Int get() = lock.withLock { nextId - 1 }

    /** True from when a script's run begins until its tasks have all ended. */
    @Volatile private var rootActive = false

    /** A [cancelAll] that came before the script it is for had started. */
    private var cancelNext = false

    // ------------------------------------------------------------------
    // The root task
    // ------------------------------------------------------------------

    /**
     * Runs [body] as the script's own task, with the scope every top-level
     * task belongs to, and returns only when those tasks have ended.
     */
    internal fun <T> rootRun(body: () -> T): T {
        enterRoot()
        var result: T? = null
        var failure: Throwable? = null
        try {
            checkpoint(root)        // cancelled before it started (cancelAll(orNext = true))
            result = body()
        } catch (t: Throwable) {
            failure = t
        }
        @Suppress("UNCHECKED_CAST")
        return leaveRoot(result, failure) as T
    }

    /**
     * The task running on the calling thread, or null when no script is
     * running. Script code runs only on the thread that holds the baton, so
     * any other caller is a host using one interpreter from two threads.
     */
    internal fun runningHere(): KSTask? {
        val task = current
        if (task == null) {
            if (rootActive) throw busy()
            return null
        }
        if (task.thread !== Thread.currentThread()) throw busy()
        return task
    }

    private fun busy() = IllegalStateException(
        "A script is already running in this interpreter: an Interpreter runs one script at a time, " +
            "and host code reaches it only from the script's own calls"
    )

    /** Makes the calling thread the root task and gives it the baton. */
    private fun enterRoot() = lock.withLock {
        if (rootActive || current != null) throw busy()
        rootActive = true
        root.thread = Thread.currentThread()
        root.cancelled = cancelNext
        root.signalled = cancelNext
        cancelNext = false
        root.pendingError = null
        root.inJoin = false
        root.awaiting = null
        root.scopes.clear()
        root.scopes.add(TaskScope(root))
        root.state = KSTask.State.RUNNING
        current = root
    }

    /**
     * Ends the root's scope: waits for (or, after a [failure], cancels and
     * waits for) every task, gives up the baton, and returns [result] or
     * throws what the script failed with.
     */
    private fun leaveRoot(result: Any?, failure: Throwable?): Any? {
        try {
            return finishScope(root, root.scopes.first(), result, failure)
        } catch (c: CancelSignal) {
            throw CancelledError("The script was cancelled")
        } finally {
            lock.withLock {
                root.scopes.clear()
                root.state = KSTask.State.DONE
                root.thread = null
                if (current === root) current = null
                rootActive = false
            }
        }
    }

    // ------------------------------------------------------------------
    // What the built-in functions do. Each is called by the task that holds
    // the baton, passed as `me`.
    // ------------------------------------------------------------------

    /** `async { }`: starts a task in [me]'s innermost scope. It first runs when [me] next waits. */
    internal fun spawn(me: KSTask, location: SourceLocation?, body: () -> Any?): KSTask {
        checkpoint(me)
        val scope = me.scopes.last()
        val task = lock.withLock {
            if (liveCount >= maxTasks) throw RuntimeError(
                "More than $maxTasks tasks are running at once", location,
                suggestion = "Start them in batches and await each batch before the next"
            )
            KSTask(this, nextId++, scope).also { it.env = interp.environment }
        }
        val thread = Thread(null, { runTask(task, body) }, "ks-task-${task.id}", stackSize).apply { isDaemon = true }
        try {
            thread.start()      // it waits at its gate until the scheduler gives it the baton
        } catch (e: OutOfMemoryError) {
            throw RuntimeError("This computer cannot run another task now (${e.message})", location, e)
        }
        lock.withLock {
            scope.children.add(task)
            scope.live++
            liveCount++
            ready.addLast(task)
        }
        return task
    }

    private fun runTask(task: KSTask, body: () -> Any?) {
        resume(task)
        val scope = TaskScope(task)
        lock.withLock { task.scopes.add(scope) }
        var result: Any? = null
        var failure: Throwable? = null
        try {
            checkpoint(task)        // cancelled before it ever ran
            result = body()
        } catch (t: Throwable) {
            failure = t
        }
        try {
            result = finishScope(task, scope, result, failure)
            failure = null
        } catch (t: Throwable) {
            failure = t
        }
        lock.withLock {
            task.result = result
            task.error = failure
            task.state = KSTask.State.DONE
            task.done = true
            liveCount--
            for (j in task.joiners) wakeLocked(j)
            task.joiners.clear()
            val parent = task.parentScope!!
            parent.live--
            parent.children.remove(task)
            if (failure != null && !task.cancelled) abortLocked(parent, failure)
            if (parent.live == 0) wakeLocked(parent.owner)
            dispatchNextLocked()
        }
    }

    /** `await(task)`: [target]'s value, once it has ended; throws its error. */
    internal fun await(me: KSTask, target: KSTask, location: SourceLocation?): Any? {
        checkpoint(me)
        while (true) {
            val parked = lock.withLock {
                if (target.done) return@withLock null
                target.joiners.add(me)
                me.awaiting = target
                parkLocked(me, interruptible = true)
            } ?: break
            if (parked) resume(me)
            lock.withLock {
                target.joiners.remove(me)
                me.awaiting = null
            }
            checkpoint(me)
        }
        if (target.cancelled) throw CancelledError("The awaited task was cancelled", location)
        target.error?.let { throw it }
        return target.result
    }

    /** `wait(time)`: gives up the baton for [nanos]. */
    internal fun sleep(me: KSTask, nanos: Long) {
        if (nanos <= 0L) return yieldNow(me)
        checkpoint(me)
        var fired = false
        val timer = lock.withLock { addTimerLocked(nanos) { fired = true; wakeLocked(me) } }
        try {
            while (true) {
                val parked = lock.withLock { if (fired) null else parkLocked(me, interruptible = true) } ?: break
                if (parked) resume(me)
                checkpoint(me)
            }
        } finally {
            lock.withLock { cancelTimerLocked(timer) }
        }
    }

    /** `yield()`: lets every task that is ready now run, then continues. */
    internal fun yieldNow(me: KSTask) {
        checkpoint(me)
        val wait = lock.withLock {
            if (ready.isEmpty()) false
            else {
                saveState(me)
                me.state = KSTask.State.READY
                ready.addLast(me)
                dispatchNextLocked()
                true
            }
        }
        if (wait) {
            resume(me)
            checkpoint(me)
        }
    }

    /** `scope { }`: runs [body] and returns when every task it started has ended. */
    internal fun scoped(me: KSTask, body: () -> Any?): Any? {
        checkpoint(me)
        val scope = TaskScope(me)
        lock.withLock { me.scopes.add(scope) }
        var result: Any? = null
        var failure: Throwable? = null
        try {
            result = body()
        } catch (t: Throwable) {
            failure = t
        }
        return finishScope(me, scope, result, failure)
    }

    /** `timeout(time) { }`: a scope that is aborted with a [TimeoutError] after [nanos]. */
    internal fun timeout(me: KSTask, nanos: Long, describe: String, location: SourceLocation?, body: () -> Any?): Any? {
        checkpoint(me)
        val scope = TaskScope(me)
        val timer = lock.withLock {
            me.scopes.add(scope)
            addTimerLocked(nanos) { abortLocked(scope, TimeoutError("Timed out after $describe", location)) }
        }
        var result: Any? = null
        var failure: Throwable? = null
        try {
            result = body()
        } catch (t: Throwable) {
            failure = t
        } finally {
            lock.withLock { cancelTimerLocked(timer) }
        }
        return finishScope(me, scope, result, failure)
    }

    /**
     * Runs a host call that blocks (a device move, a network read) for the
     * task [me], on the task's own thread, with the baton given up so other
     * tasks run meanwhile. [block] must not touch the interpreter. If the task
     * is cancelled while it runs, its thread is interrupted.
     */
    internal fun <T> blocking(me: KSTask, block: () -> T): T {
        while (true) {
            checkpoint(me)
            val out = lock.withLock {
                if (me.signalled) return@withLock false     // signalled since the checkpoint: go back to it
                saveState(me)
                me.state = KSTask.State.BLOCKING
                blockingCount++
                dispatchNextLocked()
                true
            }
            if (out) break
        }
        var result: T? = null
        var failure: Throwable? = null
        try {
            result = block()
        } catch (t: Throwable) {
            failure = t
        }
        lock.withLock {
            blockingCount--
            me.state = KSTask.State.READY
            if (current == null) runLocked(me) else ready.addLast(me)
        }
        resume(me)
        Thread.interrupted()        // a cancellation's interrupt has done its work
        checkpoint(me)
        failure?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    /**
     * Stops the script that is running: cancels its own task and every task
     * it started. `finally` blocks run, and [Interpreter.execute] throws
     * [CancelledError]. For a host's Stop button; callable from any thread.
     *
     * With no script running this does nothing, unless [orNext] is true: then
     * the next script to start is cancelled as it starts. A host whose Stop
     * can arrive while a run is still starting passes true, so that the stop
     * is never lost between the two.
     */
    fun cancelAll(orNext: Boolean = false) = lock.withLock {
        if (rootActive) cancelLocked(root) else if (orNext) cancelNext = true
    }

    /** Asks [task] and every task it started to stop. Callable from any thread. */
    internal fun cancel(task: KSTask) = lock.withLock { cancelLocked(task) }

    /**
     * Where a running task notices that it was cancelled, that a scope it is
     * in was aborted, or that it was part of a deadlock. Costs one volatile
     * read when there is nothing to notice.
     */
    internal fun checkpoint(me: KSTask) {
        if (!me.signalled) return
        lock.withLock {
            me.pendingError?.let {
                me.pendingError = null
                throw it
            }
            if (me.cancelled) throw CancelSignal()
            for (s in me.scopes) if (s.failure != null) throw ScopeAbortSignal(s)   // outermost first
            me.signalled = false
        }
    }

    /** A checkpoint for each turn of a script's loop, so a loop that never waits can still be stopped. */
    internal fun loopCheckpoint() {
        val me = current ?: return
        if (me.signalled) checkpoint(me)
    }

    // ------------------------------------------------------------------
    // Scopes
    // ------------------------------------------------------------------

    /**
     * [me] leaves [scope], whose body gave [result] or threw [failure]:
     * cancels the scope's tasks if the body failed, waits for all of them,
     * and returns [result] or throws the error the scope ends with.
     */
    private fun finishScope(me: KSTask, scope: TaskScope, result: Any?, failure: Throwable?): Any? {
        lock.withLock {
            if (failure != null) for (c in scope.children.toList()) cancelLocked(c)
            me.inJoin = true
        }
        while (true) {
            lock.withLock { if (scope.live == 0) null else parkLocked(me, interruptible = false) } ?: break
            resume(me)
        }
        lock.withLock {
            me.inJoin = false
            scope.closed = true
            me.scopes.remove(scope)
        }
        if (failure is ScopeAbortSignal && failure.scope === scope) throw scope.failure!!
        if (failure != null) throw failure
        scope.failure?.let { throw it }
        return result
    }

    /** Fails [scope] with [error]: cancels its tasks and has its owner unwind to it. */
    private fun abortLocked(scope: TaskScope, error: Throwable) {
        if (scope.failure != null || scope.closed) return
        scope.failure = error
        val owner = scope.owner
        // The tasks of this scope and of every scope the owner has opened inside it.
        val from = owner.scopes.indexOf(scope)
        if (from >= 0) for (i in from until owner.scopes.size) {
            for (c in owner.scopes[i].children.toList()) cancelLocked(c)
        }
        owner.signalled = true
        nudgeLocked(owner)
    }

    private fun cancelLocked(task: KSTask) {
        if (task.done || task.cancelled) return
        task.cancelled = true
        task.signalled = true
        nudgeLocked(task)
        for (s in task.scopes) for (c in s.children.toList()) cancelLocked(c)
    }

    /** Gets a waiting task to its next checkpoint. */
    private fun nudgeLocked(task: KSTask) {
        when (task.state) {
            KSTask.State.PARKED -> if (!task.inJoin) wakeLocked(task)
            KSTask.State.BLOCKING -> task.thread?.interrupt()
            else -> {}
        }
    }

    // ------------------------------------------------------------------
    // The scheduler
    // ------------------------------------------------------------------

    private fun saveState(me: KSTask) {
        me.env = interp.environment
        me.depth = interp.recursionDepth
        me.enumContext = interp.currentEnumContext
    }

    /** Waits for the baton, then puts [me]'s state back into the interpreter. */
    private fun resume(me: KSTask) {
        me.gate.acquireUninterruptibly()
        me.thread = Thread.currentThread()
        interp.environment = me.env!!
        interp.recursionDepth = me.depth
        interp.currentEnumContext = me.enumContext
    }

    /**
     * [me] gives up the baton until something wakes it; follow with [resume],
     * outside the lock. An [interruptible] park is refused (false) when the
     * task has been signalled since its last checkpoint, by a timer or a host
     * thread: it must go to its checkpoint instead of sleeping through it.
     */
    private fun parkLocked(me: KSTask, interruptible: Boolean): Boolean {
        if (interruptible && me.signalled) return false
        saveState(me)
        me.state = KSTask.State.PARKED
        parked.add(me)
        dispatchNextLocked()
        return true
    }

    private fun wakeLocked(task: KSTask) {
        if (task.state != KSTask.State.PARKED) return
        parked.remove(task)
        task.state = KSTask.State.READY
        if (current == null) runLocked(task) else ready.addLast(task)
    }

    private fun runLocked(task: KSTask) {
        current = task
        task.state = KSTask.State.RUNNING
        task.gate.release()
    }

    /** The task with the baton has given it up: pass it to the next ready task. */
    private fun dispatchNextLocked() {
        val next = ready.removeFirstOrNull()
        if (next != null) return runLocked(next)
        current = null
        idleLocked()
    }

    /** Nothing is ready: advance virtual time, or see that nothing ever will be. */
    private fun idleLocked() {
        if (blockingCount > 0) return
        while (current == null && virtualTime) {
            val timer = virtualTimers.poll() ?: break
            if (!timer.active) continue
            timer.active = false
            if (timer.deadline > virtualNow) virtualNow = timer.deadline
            timer.action()
        }
        if (current != null || realTimers > 0) return
        // Every task is waiting on another task. Tell the ones that wait in a circle;
        // a task that only waits for one of those hears of it when that one fails.
        val stuck = parked.filter { !it.inJoin }
        val circle = stuck.filter { inCircle(it) }
        for (t in circle.ifEmpty { stuck }) {
            t.pendingError = DeadlockError("Deadlock: this task and the task it awaits are waiting for each other")
            t.signalled = true
            wakeLocked(t)
        }
    }

    /** True when [task] waits, directly or through other tasks, for itself. */
    private fun inCircle(task: KSTask): Boolean {
        val seen = HashSet<KSTask>()
        val todo = ArrayDeque(waitsFor(task))
        while (todo.isNotEmpty()) {
            val t = todo.removeFirst()
            if (t === task) return true
            if (seen.add(t)) todo.addAll(waitsFor(t))
        }
        return false
    }

    /** The tasks [task] cannot go on without: the one it awaits, or those of the scope it is ending. */
    private fun waitsFor(task: KSTask): Collection<KSTask> = when {
        task.awaiting != null -> listOf(task.awaiting!!)
        task.inJoin -> task.scopes.lastOrNull()?.children ?: emptyList()
        else -> emptyList()
    }

    // ------------------------------------------------------------------
    // Timers
    // ------------------------------------------------------------------

    private fun addTimerLocked(delayNanos: Long, action: () -> Unit): TaskTimer {
        val delay = delayNanos.coerceAtLeast(0L)
        if (virtualTime) {
            return TaskTimer(virtualNow + delay, timerSeq++, action).also { virtualTimers.add(it) }
        }
        val timer = TaskTimer(System.nanoTime() + delay, timerSeq++, action)
        realTimers++
        timer.future = TIMERS.schedule({
            lock.withLock {
                if (timer.active) {
                    timer.active = false
                    realTimers--
                    timer.action()
                }
            }
        }, delay, TimeUnit.NANOSECONDS)
        return timer
    }

    private fun cancelTimerLocked(timer: TaskTimer) {
        if (!timer.active) return
        timer.active = false
        val future = timer.future
        if (future != null) {
            realTimers--
            future.cancel(false)
        } else {
            virtualTimers.remove(timer)
        }
    }

    private companion object {
        /** One daemon thread for every interpreter's real-time timers; it ends when unused. */
        val TIMERS: ScheduledThreadPoolExecutor by lazy {
            ScheduledThreadPoolExecutor(1) { r -> Thread(r, "ks-timers").apply { isDaemon = true } }.apply {
                removeOnCancelPolicy = true
                setKeepAliveTime(10, TimeUnit.SECONDS)
                allowCoreThreadTimeOut(true)
            }
        }
    }
}
