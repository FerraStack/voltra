package dev.voltra

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * A document provider can stall (a pipe whose writer never finishes, a provider that hangs in open). These tests use
 * real threads but no real-time deadlines: every "the provider is stuck right now" is a latch the stuck code counts
 * down, a give-up is either a cancellation sent after that latch or a virtual-time deadline advanced after it, and the
 * waits that remain (20 s) only guard against a hang. Nothing here touches a database: abandoning a read leaves
 * history alone by construction.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProviderReadTest {
    /** Serves [data], then blocks until closed, like a pipe whose writer keeps it open. */
    private class StallingStream(private val data: ByteArray) : InputStream() {
        private var position = 0
        val closed = CountDownLatch(1)

        /** Counted down when a read has used up the data and is waiting for the provider. */
        val blocked = CountDownLatch(1)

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
            blocked.countDown()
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

    private fun await(latch: CountDownLatch, what: String) =
        assertTrue("timed out waiting for $what", latch.await(20, TimeUnit.SECONDS))

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!condition()) {
            assertTrue("timed out waiting until $what", System.nanoTime() < deadline)
            Thread.sleep(10)
        }
    }

    private fun providerThreads(): Int =
        Thread.getAllStackTraces().keys.count { it.isAlive && it.name.startsWith("voltra-import-") }

    private fun readOnce(key: String, operations: ProviderRead.Operations, bytes: ByteArray = backupBytes()): BackupContents =
        runBlocking {
            ProviderRead.read(key, timeoutMs = 3_600_000L, operations = operations, open = { bytes.inputStream() }, parse = ::parse)
        }

    /**
     * Starts a read, waits (on [entered], counted down by the code under test) until the provider code is running, then
     * moves a controlled clock past the deadline. Returns what the read failed with.
     */
    private fun failWhenTheDeadlinePasses(
        key: String = "provider",
        operations: ProviderRead.Operations = ProviderRead.Operations(2),
        entered: CountDownLatch,
        open: (ProviderRead.Cancellation) -> InputStream?,
    ): BackupException {
        var failure: Throwable? = null
        runTest {
            val outcome = async {
                runCatching { ProviderRead.read(key, ProviderRead.TIMEOUT_MS, operations, open, ::parse) }
            }
            runCurrent()
            await(entered, "the provider code to start")
            advanceTimeBy(ProviderRead.TIMEOUT_MS + 1)
            failure = outcome.await().exceptionOrNull()
        }
        return failure as? BackupException ?: throw AssertionError("expected a BackupException, got $failure")
    }

    /** Starts a read, waits until [entered], then cancels it (the user gives up). The provider is not told to stop. */
    private fun abandonAfter(
        key: String,
        operations: ProviderRead.Operations,
        entered: CountDownLatch,
        open: (ProviderRead.Cancellation) -> InputStream?,
    ) = runBlocking {
        val job = launch(Dispatchers.Default) {
            ProviderRead.read(key, timeoutMs = 3_600_000L, operations = operations, open = open, parse = ::parse)
        }
        await(entered, "the provider code to start")
        withTimeout(20_000) { job.cancelAndJoin() }
    }

    @Test
    fun aValidBackupWhoseStreamNeverEndsIsRefusedAsStalledBecauseTheEndCannotBeChecked() {
        // The reader checks the real end of the file (nothing may follow the trailer), so a provider that never ends
        // the stream does not complete validation before the deadline: the file is refused and the stream closed.
        val stream = StallingStream(backupBytes())
        val e = failWhenTheDeadlinePasses(entered = stream.blocked, open = { stream })
        assertEquals(BackupError.TIMED_OUT, e.error)
        await(stream.closed, "the abandoned stream to be closed")
    }

    @Test
    fun aValidBackupThatEndsIsReadAndItsSlotIsReturned() {
        val operations = ProviderRead.Operations(2)
        assertEquals(1, readOnce("provider", operations).samples.size)
        waitUntil("the worker returns its slot") { operations.running == 0 }
    }

    @Test
    fun cancellingTheReadTellsTheProvider() = runBlocking {
        val operations = ProviderRead.Operations(2)
        val started = CountDownLatch(1)
        val told = CountDownLatch(1)
        val stream = StallingStream(backupBytes().copyOf(40))
        val job = launch(Dispatchers.Default) {
            ProviderRead.read(
                "provider",
                timeoutMs = 3_600_000L,
                operations = operations,
                open = { cancellation ->
                    cancellation.onCancel { told.countDown() }
                    started.countDown()
                    stream
                },
                parse = ::parse,
            )
        }
        await(started, "the provider code to start")
        assertEquals(1L, told.count)
        withTimeout(20_000) { job.cancelAndJoin() }
        await(told, "the provider to be told the caller gave up")
        await(stream.closed, "the stream to be closed")
        waitUntil("the stalled worker ends once its stream is closed") { operations.running == 0 }
    }

    @Test
    fun aTimeoutAlsoTellsTheProvider() {
        val told = CountDownLatch(1)
        val stream = StallingStream(backupBytes().copyOf(40))
        val e = failWhenTheDeadlinePasses(entered = stream.blocked, open = { it.onCancel { told.countDown() }; stream })
        assertEquals(BackupError.TIMED_OUT, e.error)
        await(told, "the provider to be told")
    }

    private class HeldStream(private val hold: CountDownLatch, val readEntered: CountDownLatch, val closeEntered: CountDownLatch) : InputStream() {
        override fun read(): Int {
            readEntered.countDown()
            hold.await(30, TimeUnit.SECONDS)
            throw IOException("released")
        }

        override fun close() {
            closeEntered.countDown()
            hold.await(30, TimeUnit.SECONDS)
        }
    }

    /**
     * Two reads of provider "stuck" that the caller gave up on and the provider never ends: the first never leaves
     * `open`, the second's stream blocks in `read` and then in `close`. Returns once both are provably blocked.
     */
    private class StuckProvider {
        val hold = CountDownLatch(1)
        val opens = AtomicInteger(0)
        val firstInOpen = CountDownLatch(1)
        val secondRead = CountDownLatch(1)
        val secondClose = CountDownLatch(1)

        fun open(): InputStream? {
            if (opens.incrementAndGet() == 1) {
                firstInOpen.countDown()
                hold.await(30, TimeUnit.SECONDS)
                return null
            }
            return HeldStream(hold, secondRead, secondClose)
        }
    }

    private fun abandonTwoOperations(provider: StuckProvider, operations: ProviderRead.Operations, key: String) {
        abandonAfter(key, operations, provider.firstInOpen) { provider.open() }
        abandonAfter(key, operations, provider.secondRead) { provider.open() }
        await(provider.secondClose, "the abandoned stream's close to block")
        assertEquals(2, operations.running(key))
    }

    @Test
    fun repeatedGiveUpsAgainstAProviderThatHoldsOpenReadAndCloseCannotAccumulateWorkers() {
        val operations = ProviderRead.Operations(2)
        val provider = StuckProvider()
        val threadsBefore = providerThreads()
        abandonTwoOperations(provider, operations, "stuck")

        // Every further attempt is refused before any thread starts: the provider is never opened again.
        repeat(23) {
            val refused = assertThrows(BackupException::class.java) { readOnce("stuck", operations) }
            assertEquals("attempt $it", BackupError.READER_BUSY, refused.error)
        }
        assertEquals(2, provider.opens.get())
        assertEquals(2, operations.running)
        assertTrue("closers are bounded too (${operations.closing})", operations.closing in 0..2)
        assertTrue("threads: ${providerThreads()} vs $threadsBefore", providerThreads() <= threadsBefore + 4)

        // The provider lets go: the slots come back and reads of it work again.
        provider.hold.countDown()
        waitUntil("all provider operations ended") { operations.running == 0 && operations.closing == 0 }
        assertEquals(1, readOnce("stuck", operations).samples.size)
    }

    @Test
    fun twoAbandonedReadsDoNotBlockAHealthyFileFromAnotherProviderAndTheBusyReaderIsNamedAsBusy() {
        val operations = ProviderRead.Operations(2, ProviderRead.MAX_TOTAL_OUTSTANDING)
        val provider = StuckProvider()
        abandonTwoOperations(provider, operations, "com.example.stuck")

        // A healthy local file (another provider) reads normally while two reads of the stuck provider are abandoned.
        val healthy = readOnce("com.android.externalstorage.documents", operations)
        assertEquals(1, healthy.samples.size)

        // A file of the stuck provider is not opened and is reported as a busy reader, not as this file timing out.
        val opensBefore = provider.opens.get()
        val busy = assertThrows(BackupException::class.java) { readOnce("com.example.stuck", operations) }
        assertEquals(BackupError.READER_BUSY, busy.error)
        assertEquals(opensBefore, provider.opens.get())

        provider.hold.countDown()
        waitUntil("the stuck provider's slots return") { operations.running == 0 && operations.closing == 0 }
        assertEquals(1, readOnce("com.example.stuck", operations).samples.size)
    }

    @Test
    fun theTotalNumberOfStuckReadsAcrossProvidersIsBoundedToo() {
        val operations = ProviderRead.Operations(1, 2)
        val holds = (1..2).map { CountDownLatch(1) }
        val keys = listOf("a", "b")
        keys.forEachIndexed { index, key ->
            val entered = CountDownLatch(1)
            abandonAfter(key, operations, entered) {
                entered.countDown()
                holds[index].await(30, TimeUnit.SECONDS)
                null
            }
        }
        assertEquals(2, operations.running)
        val refused = assertThrows(BackupException::class.java) { readOnce("c", operations) }
        assertEquals(BackupError.READER_BUSY, refused.error)
        holds.forEach { it.countDown() }
        waitUntil("slots return") { operations.running == 0 }
        assertEquals(1, readOnce("c", operations).samples.size)
    }

    @Test
    fun aGiveUpWhileOpenIsBlockedClosesTheLateStreamAndFreesTheSlot() {
        val operations = ProviderRead.Operations(1)
        val gate = CountDownLatch(1)
        val inOpen = CountDownLatch(1)
        val stream = StallingStream(backupBytes())
        val e = failWhenTheDeadlinePasses(operations = operations, entered = inOpen, open = {
            inOpen.countDown()
            gate.await(30, TimeUnit.SECONDS)
            stream
        })
        assertEquals(BackupError.TIMED_OUT, e.error)
        assertEquals(1, operations.running)
        gate.countDown()
        await(stream.closed, "the late stream to be closed")
        waitUntil("the slot is returned") { operations.running == 0 }
    }

    @Test
    fun aProviderThatStallsMidFileTimesOutAndIsClosed() {
        val bytes = backupBytes()
        val stream = StallingStream(bytes.copyOf(bytes.size / 2))
        val e = failWhenTheDeadlinePasses(entered = stream.blocked, open = { stream })
        assertEquals(BackupError.TIMED_OUT, e.error)
        await(stream.closed, "the abandoned stream to be closed")
    }

    @Test
    fun aProviderThatStallsInOpenTimesOutAndItsLateStreamIsClosed() {
        val gate = CountDownLatch(1)
        val inOpen = CountDownLatch(1)
        val stream = StallingStream(backupBytes())
        val e = failWhenTheDeadlinePasses(entered = inOpen, open = {
            inOpen.countDown()
            gate.await(30, TimeUnit.SECONDS)
            stream
        })
        assertEquals(BackupError.TIMED_OUT, e.error)
        gate.countDown() // the provider finally answers: nobody is waiting, so the stream must not leak
        await(stream.closed, "the late stream to be closed")
    }

    @Test
    fun theUserCanAbandonAStalledImport() {
        val stream = StallingStream(backupBytes().copyOf(40))
        abandonAfter("provider", ProviderRead.Operations(2), stream.blocked) { stream }
        await(stream.closed, "the abandoned stream to be closed")
    }

    @Test
    fun failuresKeepTheirReason() {
        val garbage = StallingStream("not a backup\n".toByteArray())
        val notBackup = assertThrows(BackupException::class.java) {
            runBlocking { ProviderRead.read("provider", timeoutMs = 3_600_000L, open = { garbage }, parse = ::parse) }
        }
        assertEquals(BackupError.NOT_A_BACKUP, notBackup.error)
        val missing = assertThrows(BackupException::class.java) {
            runBlocking { ProviderRead.read<String>("provider", timeoutMs = 3_600_000L, open = { null }, parse = { "unused" }) }
        }
        assertEquals(BackupError.UNREADABLE, missing.error)
    }
}
