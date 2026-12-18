package dev.t3talk.direct

import dev.t3talk.Problem
import dev.t3talk.direct.SettlePolicy.Decision
import org.json.JSONArray
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Runs in this process only. An encrypted queue of IDs survives Android process death.
 * A fresh, independent read is required after a restart and before the final write. */
internal class DirectSettler(
    private val store: DirectStore,
    private val mcp: DirectTransport,
    private val records: T3Records,
    private val now: () -> Long = System::currentTimeMillis,
    private val schedule: (Long, () -> Unit) -> Unit = { delay, task ->
        workers.schedule(task, delay, TimeUnit.MILLISECONDS)
    },
) {
    private class Ticket(val thread: String, val run: String, val mode: String, val since: Long) {
        var pass = 0
        var checking = false
        var notified = false
        var failures = 0
        var wait = 1000L
        var verifying = false
    }
    private var restored = false
    private var stopped = false
    private val tasks = linkedMapOf<String, Ticket>()

    @Synchronized fun restore(mains: Collection<String>) {
        if (stopped || restored) return
        val raw = store.read("pending")
        val list = runCatching { JSONArray(raw ?: "[]") }.getOrNull()
        if (list != null) for (i in 0 until minOf(list.length(), 64)) {
            val item = list.optJSONObject(i) ?: continue
            val thread = item.string("thread") ?: continue
            val run = item.string("run") ?: continue
            val mode = item.string("mode") ?: continue
            val since = item.optLong("since", -1)
            if (thread in mains || mode !in setOf("lookups", "all") || now() - since !in 0L..MAX_AGE) continue
            tasks[thread] = Ticket(thread, run, mode, since)
        }
        restored = true
        if (raw != null) save()
        tasks.values.toList().forEach { arm(it, 500L) }
    }

    @Synchronized fun watch(thread: String, run: String?, mode: String, message: String): Boolean {
        if (stopped || run.isNullOrBlank() || tasks.size >= 64 || thread in tasks ||
            !SettlePolicy.eligible(message, mode)) return false
        val task = Ticket(thread, run, mode, now())
        tasks[thread] = task
        save()
        arm(task, task.wait)
        return true
    }

    @Synchronized fun cancel(thread: String) {
        if (!stopped && tasks.remove(thread) != null) save()
    }

    @Synchronized fun completed(thread: String, run: String?) {
        val task = tasks[thread] ?: return
        if (run != task.run || task.verifying || task.notified) return
        task.notified = true
        if (!task.checking) arm(task, 0)
    }

    @Synchronized fun stop() {
        stopped = true
        tasks.clear()
    }

    private fun save() {
        val data = JSONArray()
        for (t in tasks.values) data.put(obj("thread" to t.thread, "run" to t.run, "mode" to t.mode, "since" to t.since))
        // A storage failure after T3 accepted an order must never make that order look unsent.
        runCatching { store.write("pending", if (tasks.isEmpty()) null else data.toString()) }
    }

    private fun arm(task: Ticket, delay: Long) {
        val ticket = ++task.pass
        schedule(delay) { tick(task, ticket) }
    }

    private fun inspect(task: Ticket): Decision {
        val activity = records.read(task.thread, "activity", 40, 6000)
        if (activity.optJSONObject("thread")?.string("threadId") != task.thread) return Decision.KEEP
        val decision = SettlePolicy.inspect(activity, task.run, task.mode)
        if (decision != Decision.NEED_MESSAGES) return decision
        // The activity read already checked for file edits and interaction requests.
        val messages = records.read(task.thread, "messages", 16, 20000)
        if (messages.optJSONObject("thread")?.string("threadId") != task.thread) return Decision.KEEP
        return SettlePolicy.inspect(messages, task.run, task.mode).takeUnless { it == Decision.NEED_MESSAGES } ?: Decision.KEEP
    }

    private fun tick(t: Ticket, ticket: Int) {
        synchronized(this) {
            if (tasks[t.thread] !== t || t.pass != ticket || t.checking) return
            if (now() - t.since !in 0L..MAX_AGE) return cancel(t.thread)
            t.checking = true
        }
        val result = runCatching { inspect(t) }
        synchronized(this) {
            if (tasks[t.thread] !== t || t.pass != ticket) return
            t.checking = false
            if (now() - t.since !in 0L..MAX_AGE) return cancel(t.thread)
            val decision = result.getOrElse { return retry(t, it) }
            when (decision) {
                Decision.WAIT -> {
                    t.verifying = false
                    t.failures = 0
                    t.wait = minOf(t.wait * 2, 30_000L)
                    arm(t, if (t.notified) 900 else t.wait)
                    t.notified = false
                }
                Decision.READY -> if (!t.verifying) {
                    t.verifying = true
                    arm(t, 400)
                } else {
                    // Serialise the final mutation with a new send/pin for this thread.
                    runCatching {
                        mcp.call("t3_thread_organize", obj("threadId" to t.thread, "action" to "settle"))
                    }.onFailure { return retry(t, it) }
                    cancel(t.thread)
                }
                else -> cancel(t.thread)
            }
        }
    }

    private fun retry(t: Ticket, error: Throwable) {
        if (++t.failures > 10 || error is Problem && error.code in setOf(
            "unpaired", "t3_forbidden", "t3_not_found", "forbidden", "not_found", "invalid_request",
        )) return cancel(t.thread)
        t.verifying = false
        arm(t, minOf(30_000L, 1000L shl t.failures))
    }

    private companion object {
        const val MAX_AGE = 86_400_000L
        val workers by lazy {
            ScheduledThreadPoolExecutor(2) { task ->
                Thread(task, "Purple Prompt settle").apply { isDaemon = true }
            }.apply {
                setKeepAliveTime(45L, TimeUnit.SECONDS)
                allowCoreThreadTimeOut(true)
            }
        }
    }
}
