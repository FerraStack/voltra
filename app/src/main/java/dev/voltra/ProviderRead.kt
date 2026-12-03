package dev.voltra

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.InputStream
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resumeWithException

/**
 * Reads a document from a provider Voltra does not control. A provider can stall in `open` or `read` (a pipe whose
 * writer never finishes, a provider that hangs), and a blocking read cannot be interrupted, so the read runs on its
 * own short-lived daemon thread and the caller waits on it with a deadline and can be cancelled.
 *
 * What a give-up (timeout or cancellation) does, and what bounds it:
 *  - the provider is told: the [Cancellation] handed to `open` fires, so a provider that supports cancellation (a
 *    `CancellationSignal` given to the content resolver) can stop the work itself;
 *  - the stream is closed on a separate thread (a close can block too);
 *  - a provider that ignores both leaves its thread blocked, and that thread keeps its slot in [Operations] until it
 *    really ends. Once every slot is taken, a new read is refused at once instead of starting yet another thread, so
 *    repeated attempts against a stuck provider can never accumulate more than [MAX_OUTSTANDING] workers and as many
 *    closers. A late result is discarded.
 * Nothing here touches the history database.
 */
object ProviderRead {
    /** Reading a local file of at most 8 Mi characters takes well under a second; this is only a stall bound. */
    const val TIMEOUT_MS = 20_000L

    /** Most provider reads (and, separately, closes) that may be blocked in provider code at one time. */
    const val MAX_OUTSTANDING = 2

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

    /** The slots that bound outstanding provider operations. [shared] is the one the app uses. */
    class Operations(val max: Int) {
        private val workerSlots = Semaphore(max)
        private val closerSlots = Semaphore(max)

        /** Reads that are still inside provider code, including ones whose caller already gave up. */
        val running: Int get() = max - workerSlots.availablePermits()

        /** Closes that are still inside provider code. */
        val closing: Int get() = max - closerSlots.availablePermits()

        internal fun tryStartWorker(): Boolean = workerSlots.tryAcquire()

        internal fun finishWorker() = workerSlots.release()

        internal fun tryStartCloser(): Boolean = closerSlots.tryAcquire()

        internal fun finishCloser() = closerSlots.release()
    }

    val shared = Operations(MAX_OUTSTANDING)

    suspend fun <T : Any> read(
        timeoutMs: Long = TIMEOUT_MS,
        operations: Operations = shared,
        open: (Cancellation) -> InputStream?,
        parse: (InputStream) -> T,
    ): T {
        if (!operations.tryStartWorker()) {
            throw BackupException(BackupError.TIMED_OUT, 0, "Earlier reads of provider files are still stuck")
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
                            operations.finishWorker()
                        }
                    }, "voltra-import-read")
                    worker.isDaemon = true
                    continuation.invokeOnCancellation {
                        abandoned.set(true)
                        cancellation.cancel()
                        val stream = opened.get()
                        if (stream != null && operations.tryStartCloser()) {
                            Thread({
                                try {
                                    closeQuietly(stream)
                                } finally {
                                    operations.finishCloser()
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
            if (!started) operations.finishWorker()
        }
    }

    private fun closeQuietly(stream: InputStream) {
        try {
            stream.close()
        } catch (_: Exception) {
        }
    }
}
