package deckers.thibault.aves

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NewItemTrackerTest {
    @Test
    fun ignoresExistingAndProcessedItems() {
        val tracker = NewItemTracker(baseId = 10, sinceSecs = 100, doneIds = listOf(12))
        assertFalse(tracker.isNew(10, 100))
        assertTrue(tracker.isNew(11, 100))
        assertFalse(tracker.isNew(12, 100))
        // old file with a new ID
        assertFalse(tracker.isNew(13, 99))

        // published after a newer item was processed
        tracker.markDone(20)
        assertTrue(tracker.isNew(15, 100))
        assertFalse(tracker.isNew(20, 200))
    }

    @Test
    fun forgetsOldestProcessedItems() {
        val tracker = NewItemTracker(baseId = 0, sinceSecs = 0, doneIds = listOf())
        val count = NewItemTracker.MAX_DONE_IDS + 5L
        (1..count).forEach { tracker.markDone(it) }
        assertEquals(NewItemTracker.MAX_DONE_IDS, tracker.doneIds.size)
        assertEquals(5, tracker.baseId)
        assertTrue((1..count).none { tracker.isNew(it, 0) })
        assertTrue(tracker.isNew(count + 1, 0))
    }
}
