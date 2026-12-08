package dev.voltra

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resumeWithException

/**
 * Reads a document from a provider Voltra does not control. A provider can stall in `open` or `read` (a pipe whose
 * writer never finishes, a provider that hangs), and a blocking read cannot be interrupted, so the read runs on its
 * own short-lived daemon thread and the caller waits on it with a deadline and can be cancelled.
 *
 * What a give-up (timeout or cancellation) does, and what it does not:
 *  - the [Cancellation] handed to `open` fires. The app wires it to the `CancellationSignal` it passes to the content
 *    resolver, which can interrupt a provider that is still *opening* the file. Once the descriptor has been returned
 *    Android detaches that signal from the remote provider, so it says nothing to a provider whose stream stalls later:
 *    that case is handled by the next point, not by the signal;
 *  - the stream is closed on a separate thread (a close can block too);
 *  - a provider that ignores both leaves its thread blocked. Voltra cannot stop it, so the thread keeps its slot in
 *    [Operations] until it really ends. Slots are counted per provider ([key]) and in total, so a provider that
 *    stalls cannot accumulate more than [MAX_OUTSTANDING] workers (and as many closers), and several of them cannot
 *    exceed [MAX_TOTAL_OUTSTANDING] of either. A read that finds no free slot is refused at once and never reported as
 *    the new file timing out: [BackupError.PROVIDER_BUSY] when that provider's own slots are used up (pick a file from
 *    another location), [BackupError.READERS_BUSY] when the total is used up by other providers (no location can be
 *    opened until a stuck read ends). Files from a provider whose slots are free still read normally while another
 *    provider is stuck, as long as the total has room. A late result is discarded.
 * Nothing here touches the history database.
 */
object ProviderRead {
    /** Reading a local file of at most 8 Mi characters takes well under a second; this is only a stall bound. */
    const val TIMEOUT_MS = 20_000L

    /** Most reads (and, separately, closes) of one provider that may be blocked in provider code at one time. */
    const val MAX_OUTSTANDING = 2

    /** Most reads blocked in provider code at one time across all providers. */
    const val MAX_TOTAL_OUTSTANDING = 4

    /** Lets a provider learn that the caller gave up. Idempotent: the registered action may run more than once. */
    class Cancellation {
        private val cancelled = AtomicBoolean(false)
        private val action = AtomicReference<(() -> Unit)?>(null)

        /** Registers what to do on give-up; runs it at once if the caller already gave up. */
        fun onCancel(block: () -> Unit) {
            action.set(block)
            if (cancelled.get()) runQuietly(block)
        }

        internal fun cancel() {
            cancelled.set(true)
            action.get()?.let { runQuietly(it) }
        }

        private fun runQuietly(block: () -> Unit) {
            try {
                block()
            } catch (_: Exception) {
            }
        }
    }

    /** Why an operation was admitted or refused (see [Operations.tryStartWorker]). */
    internal enum class Admission { ADMITTED, PROVIDER_FULL, TOTAL_FULL }

    /**
     * The slots that bound outstanding provider operations: reads and, separately, closes, each counted per provider
     * (at most [max] of one provider) and in total (at most [maxTotal]). [shared] is the one the app uses.
     */
    class Operations(val max: Int, val maxTotal: Int = max * 2) {
        private class Slots {
            val perKey = HashMap<String, Int>()
            var total = 0

            fun tryStart(key: String, max: Int, maxTotal: Int): Admission {
                val own = perKey[key] ?: 0
                return when {
                    own >= max -> Admission.PROVIDER_FULL
                    total >= maxTotal -> Admission.TOTAL_FULL
                    else -> {
                        perKey[key] = own + 1
                        total++
                        Admission.ADMITTED
                    }
                }
            }

            fun finish(key: String) {
                val own = perKey[key] ?: return
                if (own <= 1) perKey.remove(key) else perKey[key] = own - 1
                total--
            }
        }

        // A plain monitor (not Kotlin's Any) because [awaitSlots] waits on it and [finishWorker]/[finishCloser] notify it.
        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
        private val lock = java.lang.Object()
        private val workers = Slots()
        private val closers = Slots()

        /** Reads that are still inside provider code, including ones whose caller already gave up. */
        val running: Int get() = synchronized(lock) { workers.total }

        /** Reads of [key]'s provider that are still inside provider code. */
        fun running(key: String): Int = synchronized(lock) { workers.perKey[key] ?: 0 }

        /** Closes that are still inside provider code. */
        val closing: Int get() = synchronized(lock) { closers.total }

        /** Closes of [key]'s provider that are still inside provider code. */
        fun closing(key: String): Int = synchronized(lock) { closers.perKey[key] ?: 0 }

        internal fun tryStartWorker(key: String): Admission = synchronized(lock) { workers.tryStart(key, max, maxTotal) }

        internal fun finishWorker(key: String) = synchronized(lock) {
            workers.finish(key)
            lock.notifyAll()
        }

        internal fun tryStartCloser(key: String): Boolean =
            synchronized(lock) { closers.tryStart(key, max, maxTotal) } == Admission.ADMITTED

        internal fun finishCloser(key: String) = synchronized(lock) {
            closers.finish(key)
            lock.notifyAll()
        }

        /**
         * Blocks until at most [reads] reads and [closes] closes are inside provider code, and returns true; false when
         * [timeoutMs] passed first. It waits on the slots' own monitor, so it returns the moment the last slot is
         * returned and needs no polling (used by tests; nothing in the app waits on it).
         */
        internal fun awaitSlots(reads: Int, closes: Int, timeoutMs: Long): Boolean {
            val deadline = System.nanoTime() + timeoutMs * 1_000_000L
            synchronized(lock) {
                while (workers.total > reads || closers.total > closes) {
                    val left = (deadline - System.nanoTime()) / 1_000_000L
                    if (left <= 0) return false
                    lock.wait(left)
                }
                return true
            }
        }
    }

    val shared = Operations(MAX_OUTSTANDING, MAX_TOTAL_OUTSTANDING)

    /**
     * Reads one document of the provider named [key] (for a content URI, its authority). Fails with
     * [BackupError.PROVIDER_BUSY] without opening anything when earlier reads of that provider are still stuck,
     * [BackupError.READERS_BUSY] when the total across providers is used up, with
     * [BackupError.TIMED_OUT] when this file did not finish within [timeoutMs].
     */
    suspend fun <T : Any> read(
        key: String,
        timeoutMs: Long = TIMEOUT_MS,
        operations: Operations = shared,
        open: (Cancellation) -> InputStream?,
        parse: (InputStream) -> T,
    ): T {
        when (operations.tryStartWorker(key)) {
            Admission.ADMITTED -> Unit
            Admission.PROVIDER_FULL ->
                throw BackupException(BackupError.PROVIDER_BUSY, 0, "Earlier reads from this provider are still stuck")
            Admission.TOTAL_FULL ->
                throw BackupException(BackupError.READERS_BUSY, 0, "Earlier reads from several providers are still stuck")
        }
        var started = false
        try {
            val result = withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine<T> { continuation ->
                    val abandoned = AtomicBoolean(false)
                    val opened = AtomicReference<InputStream?>()
                    val cancellation = Cancellation()
                    val worker = Thread({
                        try {
                            val stream = open(cancellation)
                                ?: throw BackupException(BackupError.UNREADABLE, 0, "Could not open the file")
                            opened.set(stream)
                            // The caller may have given up while open() was blocked; then nobody wants this stream.
                            if (abandoned.get()) return@Thread
                            val value = parse(stream)
                            if (continuation.isActive) continuation.resumeWith(Result.success(value))
                        } catch (e: Throwable) {
                            if (continuation.isActive) continuation.resumeWithException(e)
                        } finally {
                            opened.get()?.let { closeQuietly(it) }
                            operations.finishWorker(key)
                        }
                    }, "voltra-import-read")
                    worker.isDaemon = true
                    continuation.invokeOnCancellation {
                        abandoned.set(true)
                        cancellation.cancel()
                        val stream = opened.get()
                        if (stream != null && operations.tryStartCloser(key)) {
                            Thread({
                                try {
                                    closeQuietly(stream)
                                } finally {
                                    operations.finishCloser(key)
                                }
                            }, "voltra-import-close").apply { isDaemon = true }.start()
                        }
                    }
                    worker.start()
                    started = true
                }
            }
            return result ?: throw BackupException(BackupError.TIMED_OUT, 0, "The file provider did not respond in time")
        } finally {
            // If the worker could not even be started nobody else will return its slot.
            if (!started) operations.finishWorker(key)
        }
    }

    private fun closeQuietly(stream: InputStream) {
        try {
            stream.close()
        } catch (_: Exception) {
        }
    }
}
