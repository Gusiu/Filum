package pl.wspa.filum.app.work

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pl.wspa.filum.sync.InterruptReason

/** The deadline of a cycle: the budget, and the person's request to stop. */
class CycleStopTest {

    private val stop = CycleStop()

    @Test
    fun `a stop asked for during the cycle reaches its deadline with its own reason`() {
        val deadline = stop.begin(budgetEndsAtMillis = Long.MAX_VALUE)
        assertFalse(deadline.reached())

        stop.request()

        assertTrue(deadline.reached())
        assertTrue(deadline.stopRequested)
        assertEquals(InterruptReason.STOPPED, deadline.reason())
    }

    @Test
    fun `a stop asked for before the cycle began does not stop it`() {
        // A request left over from an earlier cycle; the next one must still run.
        stop.request()

        val deadline = stop.begin(budgetEndsAtMillis = Long.MAX_VALUE)

        assertFalse(deadline.reached())
        assertFalse(deadline.stopRequested)
    }

    @Test
    fun `stop is offered only from the beginning of a cycle to its end`() {
        // Before the cycle begins a request would not reach it.
        assertEquals(StopOffer.NONE, stop.offer.value)

        val deadline = stop.begin(budgetEndsAtMillis = Long.MAX_VALUE)
        assertEquals(StopOffer.STOP, stop.offer.value)

        stop.request()
        assertTrue(deadline.stopRequested)
        assertEquals(StopOffer.STOPPING, stop.offer.value)

        stop.end(deadline)
        assertEquals(StopOffer.NONE, stop.offer.value)
    }

    @Test
    fun `a cycle that begins while another is stopping is offered its own stop`() {
        // The scheduled cycle and one started by hand may run side by side.
        val first = stop.begin(budgetEndsAtMillis = Long.MAX_VALUE)
        stop.request()
        val second = stop.begin(budgetEndsAtMillis = Long.MAX_VALUE)
        assertEquals(StopOffer.STOP, stop.offer.value)

        stop.end(first)
        stop.request()

        assertTrue(second.stopRequested)
        assertEquals(StopOffer.STOPPING, stop.offer.value)
    }

    @Test
    fun `a spent budget reaches the deadline as a budget stop`() {
        val deadline = stop.begin(budgetEndsAtMillis = 0)

        assertTrue(deadline.reached())
        assertFalse(deadline.stopRequested)
        assertEquals(InterruptReason.BUDGET, deadline.reason())
    }
}
