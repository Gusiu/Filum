package pl.wspa.filum.app.work

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import pl.wspa.filum.sync.Deadline
import pl.wspa.filum.sync.InterruptReason
import java.util.concurrent.atomic.AtomicInteger

/** What the home screen offers for the cycles running in this process. */
enum class StopOffer {
    /** No cycle has begun, so a request would reach nothing. */
    NONE,

    /** A cycle runs that has not been asked to stop. */
    STOP,

    /** Every running cycle has been asked to stop and is finishing what it started. */
    STOPPING,
}

/**
 * The person's requests to stop the running cycle, from the home screen or the notification.
 *
 * Kept in memory, because both live in the process the cycle runs in. Cancelling the work
 * through WorkManager would not do: for the periodic work that removes the schedule, and a
 * cancelled cycle ends in an exception instead of at a point it chooses.
 *
 * A request reaches the cycles that have begun, not one that begins after it. "Stop" is
 * therefore offered from [offer], which counts a cycle only from [begin] to [end]: WorkManager
 * reports a cycle started by hand as running before it begins, and a request made then would
 * be lost.
 */
class CycleStop {

    private val requests = AtomicInteger()
    private val running = mutableListOf<CycleDeadline>()
    private val _offer = MutableStateFlow(StopOffer.NONE)

    val offer: StateFlow<StopOffer> = _offer.asStateFlow()

    @Synchronized
    fun request() {
        requests.incrementAndGet()
        publish()
    }

    /**
     * The deadline of a cycle beginning now: reached once the budget runs out at
     * [budgetEndsAtMillis] or the person asks to stop. Only a request made from now on counts,
     * so one left from an earlier cycle does not stop this one. The cycle [end]s it when done.
     */
    @Synchronized
    fun begin(budgetEndsAtMillis: Long): CycleDeadline =
        CycleDeadline(budgetEndsAtMillis, requests.get()).also {
            running += it
            publish()
        }

    @Synchronized
    fun end(deadline: CycleDeadline) {
        running -= deadline
        publish()
    }

    private fun publish() {
        _offer.value = when {
            running.isEmpty() -> StopOffer.NONE
            running.all { it.stopRequested } -> StopOffer.STOPPING
            else -> StopOffer.STOP
        }
    }

    inner class CycleDeadline(
        private val budgetEndsAtMillis: Long,
        private val requestsBefore: Int,
    ) : Deadline {

        val stopRequested: Boolean get() = requests.get() != requestsBefore

        override fun reached() = stopRequested || System.currentTimeMillis() >= budgetEndsAtMillis

        override fun reason() = if (stopRequested) InterruptReason.STOPPED else InterruptReason.BUDGET
    }
}
