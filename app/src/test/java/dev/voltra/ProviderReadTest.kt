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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.io.StringWriter
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A document provider can stall (a pipe whose writer never finishes, a provider that hangs in open). These tests use
 * real threads but no real-time deadlines and no polling: every "the provider is stuck right now" is a latch the stuck
 * code counts down; a stuck provider stays stuck until the test releases it (there is no self-release timer); a give-up
 * is either a cancellation sent after that latch or a virtual-time deadline advanced after it; and "the slot came back"
 * is a wait on the slots' own monitor ([ProviderRead.Operations.awaitSlots]). The only real-time values left (20 s) are
 * hang guards. Whatever a test created is released in [release], so a failed assertion cannot leave a thread blocked.
 * Nothing here touches a database: abandoning a read leaves history alone by construction.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProviderReadTest {
    private val cleanups = ConcurrentLinkedQueue<() -> Unit>()

    @After
    fun release() {
        while (true) {
            val cleanup = cleanups.poll() ?: break
            runCatching(cleanup)
        }
    }

    private fun CountDownLatch.releasedAtTheEnd(): CountDownLatch = also { cleanups.add { countDown() } }

    /** Serves [data], then blocks until closed, like a pipe whose writer keeps it open. */
    private inner class StallingStream(private val data: ByteArray) : InputStream() {
        private var position = 0
        val closed = CountDownLatch(1)

        /** Counted down when a read has used up the data and is waiting for the provider. */
        val blocked = CountDownLatch(1)

        init {
            cleanups.add { close() }
        }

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
            closed.await()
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

    private fun awaitSlots(operations: ProviderRead.Operations, reads: Int, closes: Int, what: String) =
        assertTrue("timed out waiting for $what", operations.awaitSlots(reads, closes, 20_000))

    private fun providerThreads(): Int =
        Thread.getAllStackTraces().keys.count { it.isAlive && it.name.startsWith("voltra-import-") }

    /** Reads a valid backup of [key]'s provider; every call of the provider's opener is counted in [opens]. */
    private fun readOnce(
        key: String,
        operations: ProviderRead.Operations,
        opens: AtomicInteger = AtomicInteger(),
    ): BackupContents = runBlocking {
        val bytes = backupBytes()
        ProviderRead.read(
            key,
            timeoutMs = 3_600_000L,
            operations = operations,
            open = {
                opens.incrementAndGet()
                bytes.inputStream()
            },
            parse = ::parse,
        )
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
        awaitSlots(operations, 0, 0, "the worker to return its slot")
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
        awaitSlots(operations, 0, 0, "the stalled worker to end once its stream is closed")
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
        /** Closes that reached this stream. */
        val closes = AtomicInteger()

        override fun read(): Int {
            readEntered.countDown()
            hold.await()
            throw IOException("released")
        }

        override fun close() {
            closes.incrementAndGet()
            closeEntered.countDown()
            hold.await()
        }
    }

    /**
     * A provider that holds what the caller gave up on until [hold] is counted down (by [release] if the test did not):
     * the first read never leaves `open`, the second's stream blocks in `read` and then in `close`.
     */
    private inner class StuckProvider {
        val hold = CountDownLatch(1).releasedAtTheEnd()
        val opens = AtomicInteger(0)
        val firstInOpen = CountDownLatch(1)
        val secondRead = CountDownLatch(1)
        val secondClose = CountDownLatch(1)

        /** The one stream this provider handed out (the second open); null before that. */
        @Volatile
        var stream: HeldStream? = null

        fun open(): InputStream? {
            if (opens.incrementAndGet() == 1) {
                firstInOpen.countDown()
                hold.await()
                return null
            }
            return HeldStream(hold, secondRead, secondClose).also { stream = it }
        }
    }

    /** Leaves two abandoned reads of [key] and one blocked close inside the provider; returns once all are provable. */
    private fun abandonTwoOperations(provider: StuckProvider, operations: ProviderRead.Operations, key: String) {
        abandonAfter(key, operations, provider.firstInOpen) { provider.open() }
        abandonAfter(key, operations, provider.secondRead) { provider.open() }
        await(provider.secondClose, "the abandoned stream's close to block")
        assertEquals(2, operations.running(key))
        assertEquals(1, operations.closing(key))
    }

    @Test
    fun repeatedGiveUpsAgainstAProviderThatHoldsOpenReadAndCloseCannotAccumulateWorkers() {
        val operations = ProviderRead.Operations(2)
        val provider = StuckProvider()
        val threadsBefore = providerThreads()
        abandonTwoOperations(provider, operations, "stuck")

        // Every further attempt is refused before any thread starts: the file is never opened, so the opener of the
        // refused attempts (counted here, not the stuck provider's own) is never called.
        val attempts = AtomicInteger()
        repeat(23) {
            val refused = assertThrows(BackupException::class.java) { readOnce("stuck", operations, attempts) }
            assertEquals("attempt $it", BackupError.PROVIDER_BUSY, refused.error)
        }
        assertEquals("a refused read never calls its opener", 0, attempts.get())
        assertEquals(2, provider.opens.get())
        assertEquals(2, operations.running)
        assertEquals("only the one close that was ever started", 1, operations.closing)
        assertTrue("threads: ${providerThreads()} vs $threadsBefore", providerThreads() <= threadsBefore + 3)

        // The provider lets go: the slots come back and reads of it work again.
        provider.hold.countDown()
        awaitSlots(operations, 0, 0, "all provider operations to end")
        assertEquals(1, readOnce("stuck", operations, attempts).samples.size)
        assertEquals(1, attempts.get())
    }

    @Test
    fun twoAbandonedReadsDoNotBlockAHealthyFileFromAnotherProviderAndTheBusyProviderIsNamedAsBusy() {
        val operations = ProviderRead.Operations(2, ProviderRead.MAX_TOTAL_OUTSTANDING)
        val provider = StuckProvider()
        abandonTwoOperations(provider, operations, "com.example.stuck")

        // A healthy local file (another provider) reads normally while two reads of the stuck provider are abandoned.
        val healthyOpens = AtomicInteger()
        assertEquals(1, readOnce("com.android.externalstorage.documents", operations, healthyOpens).samples.size)
        assertEquals(1, healthyOpens.get())

        // A file of the stuck provider is not opened and is reported as this provider being busy, not as a timeout.
        val stuckOpens = AtomicInteger()
        val busy = assertThrows(BackupException::class.java) { readOnce("com.example.stuck", operations, stuckOpens) }
        assertEquals(BackupError.PROVIDER_BUSY, busy.error)
        assertEquals(0, stuckOpens.get())

        provider.hold.countDown()
        awaitSlots(operations, 0, 0, "the stuck provider's slots to return")
        assertEquals(1, readOnce("com.example.stuck", operations, stuckOpens).samples.size)
        assertEquals(1, stuckOpens.get())
    }

    @Test
    fun whenTheTotalIsUsedUpByOtherProvidersAHealthyLocationIsRefusedForTheRealCauseAndWorksAgainOnceASlotReturns() {
        val operations = ProviderRead.Operations(2, 4)
        val a = StuckProvider()
        val b = StuckProvider()
        abandonTwoOperations(a, operations, "com.example.a")
        abandonTwoOperations(b, operations, "com.example.b")
        assertEquals(4, operations.running)

        // C is healthy and has no stuck read of its own, but every reader slot is used by A and B: C is refused without
        // being opened, and the reason is the total, not C.
        val opens = AtomicInteger()
        val refused = assertThrows(BackupException::class.java) { readOnce("com.android.externalstorage.documents", operations, opens) }
        assertEquals(BackupError.READERS_BUSY, refused.error)
        assertEquals("the refused file is never opened", 0, opens.get())
        assertEquals(4, operations.running)

        // A has two stuck reads of its own, but "pick another location" would not help while the total is used up, so a
        // retry from A is told the same as C: the total is what is reported.
        val own = assertThrows(BackupException::class.java) { readOnce("com.example.a", operations, opens) }
        assertEquals(BackupError.READERS_BUSY, own.error)
        assertEquals(0, opens.get())

        // A lets go: two slots return (B's two reads remain), and the same healthy file now opens and reads.
        a.hold.countDown()
        awaitSlots(operations, reads = 2, closes = 1, what = "provider A's slots to return")
        assertEquals(1, readOnce("com.android.externalstorage.documents", operations, opens).samples.size)
        assertEquals(1, opens.get())
        // B is still stuck and still refused on its own account.
        val stillStuck = assertThrows(BackupException::class.java) { readOnce("com.example.b", operations, opens) }
        assertEquals(BackupError.PROVIDER_BUSY, stillStuck.error)
        assertEquals(1, opens.get())
    }

    @Test
    fun theTotalNumberOfStuckReadsAcrossProvidersIsBoundedToo() {
        val operations = ProviderRead.Operations(1, 2)
        val holds = (1..2).map { CountDownLatch(1).releasedAtTheEnd() }
        val keys = listOf("a", "b")
        keys.forEachIndexed { index, key ->
            val entered = CountDownLatch(1)
            abandonAfter(key, operations, entered) {
                entered.countDown()
                holds[index].await()
                null
            }
        }
        assertEquals(2, operations.running)
        val opens = AtomicInteger()
        val refused = assertThrows(BackupException::class.java) { readOnce("c", operations, opens) }
        assertEquals(BackupError.READERS_BUSY, refused.error)
        assertEquals(0, opens.get())
        holds.forEach { it.countDown() }
        awaitSlots(operations, 0, 0, "the slots to return")
        assertEquals(1, readOnce("c", operations, opens).samples.size)
    }

    @Test
    fun closesAreBoundedPerProviderAndInTotalLikeReads() {
        val operations = ProviderRead.Operations(2, 3)
        assertTrue(operations.tryStartCloser("a"))
        assertTrue(operations.tryStartCloser("a"))
        assertFalse("a third close of one provider is refused", operations.tryStartCloser("a"))
        assertTrue("another provider still has room", operations.tryStartCloser("b"))
        assertFalse("the total is used up", operations.tryStartCloser("c"))
        assertEquals(2, operations.closing("a"))
        assertEquals(3, operations.closing)

        operations.finishCloser("a")
        assertEquals(1, operations.closing("a"))
        assertTrue("a returned slot is usable again", operations.tryStartCloser("c"))
        assertFalse(operations.tryStartCloser("a"))
        listOf("a", "b", "c").forEach { operations.finishCloser(it) }
        assertEquals(0, operations.closing)
        assertTrue(operations.awaitSlots(0, 0, 20_000))
    }

    @Test
    fun admissionNamesWhichLimitRefusedTheRead() {
        val operations = ProviderRead.Operations(2, 3)
        assertEquals(ProviderRead.Admission.ADMITTED, operations.tryStartWorker("a"))
        assertEquals(ProviderRead.Admission.ADMITTED, operations.tryStartWorker("a"))
        assertEquals(ProviderRead.Admission.PROVIDER_FULL, operations.tryStartWorker("a"))
        assertEquals(ProviderRead.Admission.ADMITTED, operations.tryStartWorker("b"))
        // Both limits are reached for "a"; the total is the one that is named, because no other location would be
        // admitted either. "c" has no reads of its own and is told the same.
        assertEquals(ProviderRead.Admission.TOTAL_FULL, operations.tryStartWorker("a"))
        assertEquals(ProviderRead.Admission.TOTAL_FULL, operations.tryStartWorker("c"))
        assertEquals(3, operations.running)
        // With room in the total again, "a" is told about its own limit.
        operations.finishWorker("b")
        assertEquals(ProviderRead.Admission.PROVIDER_FULL, operations.tryStartWorker("a"))
        assertEquals(ProviderRead.Admission.ADMITTED, operations.tryStartWorker("b"))
        repeat(2) { operations.finishWorker("a") }
        operations.finishWorker("b")
        assertEquals(0, operations.running)
    }

    @Test
    fun aGiveUpWhileOpenIsBlockedClosesTheLateStreamAndFreesTheSlot() {
        val operations = ProviderRead.Operations(1)
        val gate = CountDownLatch(1).releasedAtTheEnd()
        val inOpen = CountDownLatch(1)
        val stream = StallingStream(backupBytes())
        val e = failWhenTheDeadlinePasses(operations = operations, entered = inOpen, open = {
            inOpen.countDown()
            gate.await()
            stream
        })
        assertEquals(BackupError.TIMED_OUT, e.error)
        assertEquals(1, operations.running)
        gate.countDown()
        await(stream.closed, "the late stream to be closed")
        awaitSlots(operations, 0, 0, "the slot to be returned")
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
        val gate = CountDownLatch(1).releasedAtTheEnd()
        val inOpen = CountDownLatch(1)
        val stream = StallingStream(backupBytes())
        val e = failWhenTheDeadlinePasses(entered = inOpen, open = {
            inOpen.countDown()
            gate.await()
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

    /** Serves [data]; counts the closes that reach it, and with [hold] stays inside the first one until released. */
    private class CountingStream(data: ByteArray, private val hold: CountDownLatch? = null) : InputStream() {
        private val bytes = data.inputStream()
        val closes = AtomicInteger()
        val closeEntered = CountDownLatch(1)

        override fun read(): Int = bytes.read()

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = bytes.read(buffer, offset, length)

        override fun close() {
            closes.incrementAndGet()
            closeEntered.countDown()
            hold?.await()
        }
    }

    /**
     * Reads [stream] with [parse] while its close blocks: the close has to show in the slots' count while it is inside
     * the provider, and the stream has to be closed exactly once whoever else would close it afterwards.
     */
    private fun <T : Any> closeIsCountedAndHappensOnce(stream: CountingStream, hold: CountDownLatch, parse: (InputStream) -> T) =
        runBlocking {
            val operations = ProviderRead.Operations(2)
            val read = async(Dispatchers.Default) {
                ProviderRead.read("provider", timeoutMs = 3_600_000L, operations = operations, open = { stream }, parse = parse)
            }
            await(stream.closeEntered, "the close to reach the provider")
            assertEquals("the close inside the provider is counted", 1, operations.closing("provider"))
            hold.countDown()
            withTimeout(20_000) { read.await() }
            awaitSlots(operations, 0, 0, "the read and its close to end")
            assertEquals("closes that reached the stream", 1, stream.closes.get())
        }

    @Test
    fun theCloseMadeByTheParserIsCountedAndTheWorkerDoesNotCloseAgain() {
        val hold = CountDownLatch(1).releasedAtTheEnd()
        closeIsCountedAndHappensOnce(CountingStream(backupBytes(), hold), hold, ::parse)
    }

    @Test
    fun theCloseMadeByTheWorkerIsCountedWhenTheParserLeavesTheStreamOpen() {
        val hold = CountDownLatch(1).releasedAtTheEnd()
        closeIsCountedAndHappensOnce(CountingStream(backupBytes(), hold), hold) { it.read() }
    }

    @Test
    fun anAbandonedReadClosesItsStreamOnceAlthoughThreePlacesWouldCloseIt() {
        // The give-up closes the stream, the parser closes it when its read fails, and the worker closes it last.
        val closes = AtomicInteger()
        val closed = CountDownLatch(1).releasedAtTheEnd()
        val blocked = CountDownLatch(1)
        val stream = object : InputStream() {
            override fun read(): Int {
                blocked.countDown()
                closed.await()
                throw IOException("closed")
            }

            override fun close() {
                closes.incrementAndGet()
                closed.countDown()
            }
        }
        val operations = ProviderRead.Operations(2)
        abandonAfter("provider", operations, blocked) { stream }
        awaitSlots(operations, 0, 0, "the abandoned read and its close to end")
        assertEquals("closes that reached the stream", 1, closes.get())
    }

    @Test
    fun afterRecoveryEveryStreamWasClosedExactlyOnce() {
        val operations = ProviderRead.Operations(2, 4)
        val a = StuckProvider()
        val b = StuckProvider()
        abandonTwoOperations(a, operations, "com.example.a")
        abandonTwoOperations(b, operations, "com.example.b")
        assertEquals("one blocked close per provider", 2, operations.closing)

        a.hold.countDown()
        b.hold.countDown()
        awaitSlots(operations, 0, 0, "both providers to let go")
        assertEquals(1, a.stream!!.closes.get())
        assertEquals(1, b.stream!!.closes.get())

        val healthy = CountingStream(backupBytes())
        val contents = runBlocking {
            ProviderRead.read("com.example.a", timeoutMs = 3_600_000L, operations = operations, open = { healthy }, parse = ::parse)
        }
        assertEquals(1, contents.samples.size)
        awaitSlots(operations, 0, 0, "the healthy read to return its slot")
        assertEquals(1, healthy.closes.get())
        assertEquals(0, operations.closing)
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
