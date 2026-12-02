package pl.wspa.filum.app.work

import pl.wspa.filum.sync.Deadline
import pl.wspa.filum.sync.InterruptReason
import java.util.concurrent.atomic.AtomicInteger

/**
 * The person's requests to stop the running cycle, from the home screen or the notification.
 *
 * Kept in memory, because both live in the process the cycle runs in. Cancelling the work
 * through WorkManager would not do: for the periodic work that removes the schedule, and a
 * cancelled cycle ends in an exception instead of at a point it chooses.
 */
class CycleStop {

    private val requests = AtomicInteger()

    fun request() {
        requests.incrementAndGet()
    }

    /**
     * The deadline of a cycle starting now: reached once the budget runs out at
     * [budgetEndsAtMillis] or the person asks to stop. Only a request made from now on counts,
     * so one left from an earlier cycle does not stop this one.
     */
    fun deadline(budgetEndsAtMillis: Long): CycleDeadline = CycleDeadline(budgetEndsAtMillis, requests.get())

    inner class CycleDeadline(
        private val budgetEndsAtMillis: Long,
        private val requestsBefore: Int,
    ) : Deadline {

        val stopRequested: Boolean get() = requests.get() != requestsBefore

        override fun reached() = stopRequested || System.currentTimeMillis() >= budgetEndsAtMillis

        override fun reason() = if (stopRequested) InterruptReason.STOPPED else InterruptReason.BUDGET
    }
}
