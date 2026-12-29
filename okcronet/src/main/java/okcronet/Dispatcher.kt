package okcronet

import okcronet.RealCall.AsyncCall
import okcronet.http.Request
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Limits asynchronous calls by original host. Synchronous calls run on the caller's thread. */
class Dispatcher() {
    private var executor: ExecutorService? = null
    private val readyAsyncCalls = linkedMapOf<RealCall, AsyncCall>()
    private val runningAsyncCalls = mutableSetOf<AsyncCall>()
    private val runningSyncCalls = mutableSetOf<RealCall>()
    private val hostCounts = mutableMapOf<String, Int>()
    private val submitting = ThreadLocal<ArrayDeque<AsyncCall>>()
    // A delivered response no longer occupies an execution slot but is still cancelable.
    private val downloads = mutableMapOf<SourceCallback, Call>()
    // Subscriptions survive a Call's EOF and occupy no execution slot during backoff.
    private val subscriptions = mutableMapOf<() -> Unit, Request>()

    constructor(executorService: ExecutorService) : this() {
        executor = executorService
    }

    @get:Synchronized
    val executorService: ExecutorService
        get() = executor ?: ThreadPoolExecutor(
            0, Int.MAX_VALUE, 60L, TimeUnit.SECONDS, SynchronousQueue(), daemonFactory("Dispatcher")
        ).also { executor = it }

    @get:Synchronized
    var maxRequests = 64
        set(value) {
            require(value >= 1)
            promoteAndExecute { field = value }
        }

    @get:Synchronized
    var maxRequestsPerHost = 16
        set(value) {
            require(value >= 1)
            promoteAndExecute { field = value }
        }

    /** Runs when the last execute or asynchronous callback returns. */
    @Volatile
    var idleCallback: Runnable? = null

    @Synchronized
    fun queuedCalls(): List<Call> = readyAsyncCalls.keys.toList()

    @Synchronized
    fun runningCalls(): List<Call> = runningSyncCalls.toList() + runningAsyncCalls.map { it.call }

    @Synchronized
    fun queuedCallsCount(): Int = readyAsyncCalls.size

    @Synchronized
    fun runningCallsCount(): Int = runningSyncCalls.size + runningAsyncCalls.size

    @Synchronized
    internal fun add(call: RealCall) {
        runningSyncCalls.add(call)
    }

    internal fun enqueue(task: AsyncCall) = promoteAndExecute {
        readyAsyncCalls[task.call] = task
        if (task.call.isCanceled) readyAsyncCalls.remove(task.call)?.failQueued()
    }

    internal fun cancelQueued(call: RealCall) {
        synchronized(this) { readyAsyncCalls.remove(call) }?.failQueued()
    }

    internal fun finished(call: RealCall) = promoteAndExecute(checkIdle = true) {
        check(runningSyncCalls.remove(call))
    }

    internal fun finished(task: AsyncCall) = promoteAndExecute(checkIdle = true) {
        check(runningAsyncCalls.remove(task))
        val count = hostCounts.getValue(task.host) - 1
        if (count == 0) hostCounts.remove(task.host) else hostCounts[task.host] = count
    }

    private fun promoteAndExecute(checkIdle: Boolean = false, update: () -> Unit) {
        val promoted = ArrayDeque<AsyncCall>()
        val idle = synchronized(this) {
            update()
            val iterator = readyAsyncCalls.values.iterator()
            while (runningAsyncCalls.size < maxRequests && iterator.hasNext()) {
                val task = iterator.next()
                val count = hostCounts[task.host] ?: 0
                if (count >= maxRequestsPerHost || task.call.isCanceled) continue
                iterator.remove()
                runningAsyncCalls.add(task)
                hostCounts[task.host] = count + 1
                promoted += task
            }
            if (checkIdle && runningCallsCount() == 0) idleCallback else null
        }
        if (idle != null) notifySafely { idle.run() }
        if (promoted.isEmpty()) return

        // Inline execution and rejection can both finish a call during submission.
        // Append new work to this thread's batch instead of recursing past earlier calls.
        submitting.get()?.let {
            it.addAll(promoted)
            return
        }
        submitting.set(promoted)
        var failure: Throwable? = null
        try {
            while (promoted.isNotEmpty()) {
                try {
                    promoted.removeFirst().executeOn(executorService)
                } catch (e: Throwable) {
                    if (failure == null) failure = e
                }
            }
        } finally {
            submitting.remove()
        }
        failure?.let { throw it }
    }

    @Synchronized
    internal fun track(callback: SourceCallback, call: Call) {
        downloads[callback] = call
    }

    @Synchronized
    internal fun released(callback: SourceCallback) {
        downloads.remove(callback)
    }

    @Synchronized
    internal fun trackSubscription(request: Request, cancel: () -> Unit) {
        subscriptions[cancel] = request
    }

    @Synchronized
    internal fun releaseSubscription(cancel: () -> Unit) {
        subscriptions.remove(cancel)
    }

    internal fun cancelMatching(matches: (Request) -> Boolean) {
        // An arbitrary tag's equals() may re-enter the dispatcher. Snapshot queued calls
        // first so that canceling a running call cannot promote them ahead of cancellation.
        val calls: Set<Call>
        val sessions: List<Pair<() -> Unit, Request>>
        synchronized(this) {
            calls = readyAsyncCalls.keys.toSet() + runningCalls() + downloads.values
            sessions = subscriptions.toList()
        }
        sessions.forEach { (cancel, request) -> if (matches(request)) cancel() }
        calls.filter { matches(it.request()) }.forEach { it.cancel() }
    }

    fun cancelAll() {
        val queued: List<AsyncCall>
        val running: Set<Call>
        val sessions: List<() -> Unit>
        synchronized(this) {
            queued = readyAsyncCalls.values.toList()
            readyAsyncCalls.clear()
            running = runningCalls().toSet() + downloads.values
            sessions = subscriptions.keys.toList()
        }
        sessions.forEach { it() }
        queued.forEach {
            it.call.cancel()
            it.failQueued()
        }
        running.forEach { it.cancel() }
    }

    private fun AsyncCall.failQueued() {
        // Never run user callbacks on Okio's shared watchdog, even with an inline executor.
        failures.execute { notifySafely { notifyCanceled() } }
    }

    private inline fun notifySafely(block: () -> Unit) {
        try {
            block()
        } catch (_: Throwable) {
            // User code cannot break dispatch or prevent other cancellations from being delivered.
        }
    }

    private companion object {
        val failures: ExecutorService = Executors.newFixedThreadPool(2, daemonFactory("Failure"))

        private fun daemonFactory(name: String): ThreadFactory {
            val sequence = AtomicInteger()
            return ThreadFactory { task ->
                Thread(task, "OkCronet $name-${sequence.incrementAndGet()}").apply { isDaemon = true }
            }
        }
    }
}
