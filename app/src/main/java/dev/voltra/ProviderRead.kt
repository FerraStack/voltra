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
 * own short-lived daemon thread and the caller waits on it with a deadline and can be cancelled. When it is cancelled
 * or runs out of time the stream is closed (on another thread, since a close can block too), the thread is left to
 * finish on its own and its result is discarded. Nothing here touches the history database.
 */
object ProviderRead {
    /** Reading a local file of at most 8 Mi characters takes well under a second; this is only a stall bound. */
    const val TIMEOUT_MS = 20_000L

    suspend fun <T : Any> read(
        timeoutMs: Long = TIMEOUT_MS,
        open: () -> InputStream?,
        parse: (InputStream) -> T,
    ): T = withTimeoutOrNull(timeoutMs) {
        suspendCancellableCoroutine<T> { continuation ->
            val abandoned = AtomicBoolean(false)
            val opened = AtomicReference<InputStream?>()
            val worker = Thread({
                try {
                    val stream = open() ?: throw BackupException(BackupError.UNREADABLE, 0, "Could not open the file")
                    opened.set(stream)
                    // The caller may have given up while open() was blocked; then nobody wants this stream.
                    if (abandoned.get()) {
                        closeQuietly(stream)
                        return@Thread
                    }
                    val value = parse(stream)
                    if (continuation.isActive) continuation.resumeWith(Result.success(value))
                } catch (e: Throwable) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }
            }, "voltra-import-read")
            worker.isDaemon = true
            continuation.invokeOnCancellation {
                abandoned.set(true)
                val stream = opened.get()
                if (stream != null) {
                    Thread({ closeQuietly(stream) }, "voltra-import-close").apply { isDaemon = true }.start()
                }
            }
            worker.start()
        }
    } ?: throw BackupException(BackupError.TIMED_OUT, 0, "The file provider did not respond in time")

    private fun closeQuietly(stream: InputStream) {
        try {
            stream.close()
        } catch (_: Exception) {
        }
    }
}
