package dev.voltra

import dev.voltra.ui.importErrorText
import dev.voltra.ui.importRefusedText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The words the user reads when a picked file cannot be read: every cause has its own, and the busy ones say what to do. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ImportMessagesTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Test
    fun everyReadErrorHasItsOwnNonEmptyMessage() {
        val texts = BackupError.values().associateWith { importErrorText(app, BackupException(it, 3)) }
        texts.forEach { (error, text) -> assertTrue("$error has a message", text.isNotBlank()) }
        // Some causes share a message on purpose (corrupt file); the two busy causes and the timeout never do.
        val busy = texts.getValue(BackupError.PROVIDER_BUSY)
        val all = texts.getValue(BackupError.READERS_BUSY)
        assertNotEquals(busy, all)
        assertNotEquals(busy, texts.getValue(BackupError.TIMED_OUT))
        assertNotEquals(all, texts.getValue(BackupError.TIMED_OUT))
    }

    @Test
    fun aBusyProviderIsToldToUseAnotherLocationAndAFullReaderPoolIsNot() {
        val busy = importErrorText(app, BackupException(BackupError.PROVIDER_BUSY))
        val all = importErrorText(app, BackupException(BackupError.READERS_BUSY))
        assertTrue(busy, busy.contains("another location"))
        assertTrue(all, !all.contains("Pick the file from another location"))
        assertTrue(all, all.contains("will not help"))
        // Both say the file was not opened and that closing Voltra completely is a way out.
        for (text in listOf(busy, all)) {
            assertTrue(text, text.contains("was not opened"))
            assertTrue(text, text.contains("close Voltra completely"))
        }
    }

    @Test
    fun aRefusedFileSaysTheHistoryWasNotChanged() {
        val text = importRefusedText(app, BackupException(BackupError.READERS_BUSY))
        assertTrue(text, text.endsWith("Your history was not changed."))
        assertEquals(text, app.getString(R.string.msg_import_refused, importErrorText(app, BackupException(BackupError.READERS_BUSY))))
    }
}
