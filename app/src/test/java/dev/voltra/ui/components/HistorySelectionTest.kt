package dev.voltra.ui.components

import dev.voltra.Observation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HistorySelectionTest {
    @Test
    fun selectionResolvesToCurrentReadingUntilItLeavesTheWindow() {
        val oldest = sample(time = 100L, level = 84)
        val newer = sample(time = 200L, level = 82)
        val newest = sample(time = 300L, level = 81)
        val refreshed = listOf(oldest.copy() to 84f, newer to 82f, newest to 81f)
        assertEquals(oldest to 84f, refreshed.resolveSelection(oldest))
        val expired = refreshed.drop(1)
        assertNull(expired.resolveSelection(oldest))
        assertEquals(newer to 82f, expired.resolveSelection(newer))
        assertNull(expired.resolveSelection(null))
    }

    @Test
    fun aDifferentSampleAtTheSameTimestampDoesNotTakeOverTheSelection() {
        val selected = sample(time = 100L, level = 84)
        val different = sample(time = 100L, level = 83)
        val latest = sample(time = 200L, level = 82)
        assertNull(listOf(different to 83f, latest to 82f).resolveSelection(selected))
        assertEquals(selected to 84f, listOf(different to 83f, selected.copy() to 84f).resolveSelection(selected))
    }

    private fun sample(time: Long, level: Int) = Observation(
        time = time,
        level = level,
        plugged = false,
        charging = false,
        counter = null,
        temperature = null,
    )
}
