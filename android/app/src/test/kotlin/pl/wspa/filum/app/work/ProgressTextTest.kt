package pl.wspa.filum.app.work

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import pl.wspa.filum.data.SyncSessionEntity

/**
 * The text of the notification that stays up for the whole cycle.
 *
 * It is all the person sees of a cycle that runs for hours, so it has to tell the stages apart:
 * a notification stuck on looking for the server reads as a cycle that cannot find it.
 */
class ProgressTextTest {

    private val runStartedAt = 1_000_000L

    private fun session(startedAt: Long = runStartedAt + 500, endedAt: Long? = null) =
        SyncSessionEntity(id = "session", mode = "full", startedAt = startedAt, endedAt = endedAt)

    // Below 1024 bytes formatBytes prints whole bytes, so these texts do not depend on the locale.

    @Test
    fun `without a session the worker is still looking for the server, whatever the queue holds`() {
        assertEquals(
            "Looking for the server…",
            progressText(session = null, runStartedAt = runStartedAt, waitingFiles = 3, remainingBytes = 512, stopRequested = false),
        )
    }

    @Test
    fun `a session from an earlier run does not count as reaching the server`() {
        val earlier = session(startedAt = runStartedAt - 60_000, endedAt = runStartedAt - 1_000)

        assertEquals(
            "Looking for the server…",
            progressText(session = earlier, runStartedAt = runStartedAt, waitingFiles = 3, remainingBytes = 512, stopRequested = false),
        )
    }

    @Test
    fun `with the server reached and nothing queued the files are being compared`() {
        assertEquals(
            "Comparing files with the server…",
            progressText(session = session(), runStartedAt = runStartedAt, waitingFiles = 0, remainingBytes = 0, stopRequested = false),
        )
    }

    @Test
    fun `queued files show their count and the bytes still to send`() {
        assertEquals(
            "3 files queued, 512 B to send",
            progressText(session = session(), runStartedAt = runStartedAt, waitingFiles = 3, remainingBytes = 512, stopRequested = false),
        )
    }

    @Test
    fun `a single queued file is named in the singular`() {
        assertEquals(
            "1 file queued, 512 B to send",
            progressText(session = session(), runStartedAt = runStartedAt, waitingFiles = 1, remainingBytes = 512, stopRequested = false),
        )
    }

    @Test
    fun `once the session is closed the cycle is finishing, even with files left for the next one`() {
        assertEquals(
            "Finishing…",
            progressText(
                session = session(endedAt = runStartedAt + 9_000),
                runStartedAt = runStartedAt,
                waitingFiles = 2,
                remainingBytes = 512,
                stopRequested = false,
            ),
        )
    }

    @Test
    fun `once the person asks to stop the cycle is stopping, whatever stage it is at`() {
        for (session in listOf(null, session(), session(endedAt = runStartedAt + 9_000))) {
            assertEquals(
                "Stopping…",
                progressText(session = session, runStartedAt = runStartedAt, waitingFiles = 3, remainingBytes = 512, stopRequested = true),
            )
        }
    }
}
