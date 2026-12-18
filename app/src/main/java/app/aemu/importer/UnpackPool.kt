/* NeoEmu, 2026-12-15: bounded parallel unpacking of independent firmware pieces. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.importer

import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/**
 * Unpacks independent pieces of one firmware at the same time: a zip that carries `system.img.lz4`, `vendor.img.lz4` and
 * `product.img.lz4` decodes one partition image per thread instead of one after the other, and the decode of the next
 * member runs while the member before it is already being read into the guest tree.
 *
 * A piece is handed in under a key and its result is taken later under the same key: submitting never blocks, [take] waits
 * for that one piece, so the caller keeps its own order and the disk peak is bounded by the number of workers rather than
 * by the size of the archive. An error in one piece is rethrown by [take] with its own cause, so the import stops with the
 * message of the file it failed on (the same as a piece unpacked one at a time).
 *
 * Leftovers (a piece that was submitted but never taken, because the pipeline picked another image of that partition)
 * are dropped by [close] through [drop], which is what deletes their temp files.
 */
internal class UnpackPool(
    /** How many pieces may be unpacked at once: at least 1, and no point above the phone's cores. */
    threads: Int = workers(),
    /** Called for a result that nobody took (a temp file to delete). */
    private val drop: (Any?) -> Unit = {},
) {
    private val workers = threads.coerceIn(1, 8)
    private var pool: ExecutorService? = if (workers > 1) Executors.newFixedThreadPool(workers) { r ->
        Thread(r, "neoemu-unpack").apply { isDaemon = true }
    } else null
    private val jobs = ConcurrentHashMap<String, Future<Any?>>()

    /** True when a piece runs on another thread; false means [take] is simply the call itself. */
    val parallel: Boolean get() = pool != null

    /**
     * Hands one piece over. [work] runs on another thread when the pool has more than one worker, right away otherwise.
     * A key that is already known is replaced (the older result, if any, is dropped).
     */
    fun submit(key: String, work: () -> Any?) {
        val p = pool
        if (p == null) {
            val value = try { work() } catch (t: Throwable) { jobs[key] = Failed(t); return }
            jobs[key] = Done(value)
            return
        }
        try {
            jobs[key] = p.submit(Callable { work() })
        } catch (e: RejectedExecutionException) {
            // closed while the archive was still being read: the piece is unpacked on this thread instead, never silently lost
            jobs[key] = Done(work())
        }
    }

    /**
     * Waits for the piece [key] and returns its result, or null when nothing was submitted under that key. An error is
     * rethrown as the [IOException] the import reports, carrying the original cause's message.
     *
     * NeoEmu (2026-12-16): the wait itself was silent. The import loop reached a member that was being
     * decoded ahead (a Samsung AP tar's `system.img.lz4`), blocked in [Future.get] until the worker
     * finished, and the screen kept showing the previous small member (`sboot.bin.lz4`) for minutes -
     * a hang as far as anyone watching could tell, and the cancel button did nothing until the decode
     * ended. [onWait] is now called every few hundred milliseconds while waiting, so the caller can
     * say what it is waiting for and poll its cancel flag; throwing from it (a cancel) leaves the job
     * in the pool for [close] to drop, instead of losing its temp file.
     */
    fun take(key: String, onWait: (() -> Unit)? = null): Any? {
        val job = jobs[key] ?: return null
        return try {
            val value = when (job) {
                is Done -> job.value
                is Failed -> throw job.error
                else -> awaitJob(job, onWait)
            }
            jobs.remove(key)
            value
        } catch (e: ExecutionException) {
            jobs.remove(key)
            throw (e.cause ?: e)
        }
    }

    /** [Future.get] in slices, so [onWait] can report the wait and poll a cancel flag between them. */
    private fun awaitJob(job: Future<Any?>, onWait: (() -> Unit)?): Any? {
        while (true) {
            try {
                return job.get(400, TimeUnit.MILLISECONDS)
            } catch (e: java.util.concurrent.TimeoutException) {
                onWait?.invoke()
            }
        }
    }

    /** Drops the pieces that were submitted and never taken (their temp files), and stops the workers. */
    fun close() {
        val leftover = ArrayList<Future<Any?>>()
        for ((k, job) in jobs) leftover.add(job.also { jobs.remove(k) })
        pool?.shutdownNow()
        pool?.let { runCatching { it.awaitTermination(5, TimeUnit.SECONDS) } }
        pool = null
        for (job in leftover) {
            val value = when (job) {
                is Done -> job.value
                is Failed -> null
                else -> if (job.isDone && !job.isCancelled) runCatching { job.get() }.getOrNull() else null
            }
            runCatching { drop(value) }
        }
        jobs.clear()
    }

    private class Done(val value: Any?) : Future<Any?> {
        override fun cancel(mayInterruptIfRunning: Boolean) = false
        override fun isCancelled() = false
        override fun isDone() = true
        override fun get(): Any? = value
        override fun get(timeout: Long, unit: TimeUnit): Any? = value
    }

    private class Failed(val error: Throwable) : Future<Any?> {
        override fun cancel(mayInterruptIfRunning: Boolean) = false
        override fun isCancelled() = false
        override fun isDone() = true
        override fun get(): Any? = throw error
        override fun get(timeout: Long, unit: TimeUnit): Any? = throw error
    }

    companion object {
        /** How many pieces a phone unpacks at once: its cores, never more than 4 (a firmware import is not a build). */
        fun workers(): Int = minOf(4, Runtime.getRuntime().availableProcessors()).coerceAtLeast(1)
    }
}
