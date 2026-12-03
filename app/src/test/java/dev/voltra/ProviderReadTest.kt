package dev.voltra

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.io.StringWriter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A document provider can stall (a pipe whose writer never finishes, a provider that hangs in open). These tests use
 * real threads with short, bounded waits and never touch a database: abandoning a read must leave history alone by
 * construction, because nothing on this path can reach it.
 */
class ProviderReadTest {
    /** Serves [data], then blocks until closed, like a pipe whose writer keeps it open. */
    private class StallingStream(private val data: ByteArray) : InputStream() {
        private var position = 0
        val closed = CountDownLatch(1)

        override fun available(): Int = if (closed.count == 0L) 0 else data.size - position

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (position < data.size) {
                val count = minOf(length, data.size - position)
                System.arraycopy(data, position, buffer, offset, count)
                position += count
                return count
            }
            closed.await(30, TimeUnit.SECONDS)
            throw IOException("closed")
        }

        override fun close() = closed.countDown()
    }

    private fun backupBytes(): ByteArray {
        val sample = Observation(1_700_000_000_000L, 80, false, false, null, null, true, 0, null, 3900)
        val out = StringWriter()
        HistoryBackup.write(out, BackupContents(1, HistoryStore.SCHEMA_VERSION, "test", 1L, 30, listOf(sample)))
        return out.toString().toByteArray(Charsets.UTF_8)
    }

    private fun parse(stream: InputStream) = HistoryBackup.readAndClose(stream.bufferedReader())

    @Test
    fun aValidBackupIsReadEvenIfTheProviderNeverSignalsTheEnd() = runBlocking {
        val stream = StallingStream(backupBytes())
        val contents = ProviderRead.read(timeoutMs = 10_000, open = { stream }, parse = ::parse)
        assertEquals(1, contents.samples.size)
    }

    @Test
    fun aProviderThatStallsMidFileTimesOutAndIsClosed() {
        val bytes = backupBytes()
        val stream = StallingStream(bytes.copyOf(bytes.size / 2))
        val e = assertThrows(BackupException::class.java) {
            runBlocking { ProviderRead.read(timeoutMs = 300, open = { stream }, parse = ::parse) }
        }
        assertEquals(BackupError.TIMED_OUT, e.error)
        assertTrue("the abandoned stream is closed", stream.closed.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun aProviderThatStallsInOpenTimesOutAndItsLateStreamIsClosed() {
        val gate = CountDownLatch(1)
        val stream = StallingStream(backupBytes())
        val e = assertThrows(BackupException::class.java) {
            runBlocking {
                ProviderRead.read(timeoutMs = 300, open = { gate.await(30, TimeUnit.SECONDS); stream }, parse = ::parse)
            }
        }
        assertEquals(BackupError.TIMED_OUT, e.error)
        gate.countDown() // the provider finally answers: nobody is waiting, so the stream must not leak
        assertTrue(stream.closed.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun theUserCanAbandonAStalledImport() = runBlocking {
        val stream = StallingStream(backupBytes().copyOf(40))
        val started = CountDownLatch(1)
        val job = launch(Dispatchers.Default) {
            ProviderRead.read(timeoutMs = 60_000, open = { started.countDown(); stream }, parse = ::parse)
        }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        withTimeout(5_000) { job.cancelAndJoin() }
        assertTrue(job.isCancelled)
        assertTrue(stream.closed.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun failuresKeepTheirReason() {
        val garbage = StallingStream("not a backup\n".toByteArray())
        val notBackup = assertThrows(BackupException::class.java) {
            runBlocking { ProviderRead.read(timeoutMs = 5_000, open = { garbage }, parse = ::parse) }
        }
        assertEquals(BackupError.NOT_A_BACKUP, notBackup.error)
        val missing = assertThrows(BackupException::class.java) {
            runBlocking { ProviderRead.read<String>(timeoutMs = 5_000, open = { null }, parse = { "unused" }) }
        }
        assertEquals(BackupError.UNREADABLE, missing.error)
    }
}
