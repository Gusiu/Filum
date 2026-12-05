package pl.wspa.filum.app.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import pl.wspa.filum.app.SessionRecords
import pl.wspa.filum.data.SyncSessionEntity
import pl.wspa.filum.sync.InterruptReason
import pl.wspa.filum.sync.SyncOutcome

/**
 * The line about the last cycle on the home screen, read from the session row as the runner
 * writes it - so the two cannot drift apart unnoticed.
 */
class DescribeTest {

    private val started = SyncSessionEntity(id = "session", mode = "full", startedAt = 1_000)

    private fun interrupted(reason: InterruptReason) = SessionRecords.finished(
        started,
        SyncOutcome.Interrupted(reason, filesSent = 3, bytesSent = 512, filesQueued = 10, filesFailed = 0),
        usedDelta = false,
        endedAt = 2_000,
    )

    // Below 1024 bytes formatBytes prints whole bytes, so these texts do not depend on the locale.

    @Test
    fun `a cycle the person stopped reads as stopped, not as cut short`() {
        assertEquals("Stopped after 3 files, 512 B.", describe(interrupted(InterruptReason.STOPPED)))
    }

    @Test
    fun `a cycle the budget cut short reads as interrupted`() {
        assertEquals("Interrupted after 3 files, 512 B.", describe(interrupted(InterruptReason.BUDGET)))
    }
}
