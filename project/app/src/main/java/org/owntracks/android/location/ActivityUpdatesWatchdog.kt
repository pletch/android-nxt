package org.owntracks.android.location

import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/**
 * Process-wide count of activity broadcasts received, whatever they contained. Counted at the
 * receiver rather than at the service, because a low-confidence sample or an EXIT transition is
 * never forwarded to the service but still proves that delivery works.
 */
object ActivityUpdateDeliveries {
  private val mutableCount = MutableStateFlow(0L)
  val count: StateFlow<Long> = mutableCount

  fun record() = mutableCount.update { it + 1 }
}

/**
 * Notices when activity updates were registered successfully but nothing is ever delivered.
 *
 * Registering also requests a sample of the current activity, so a healthy registration produces a
 * delivery soon afterwards even if the device never moves. Play Services can get into a state where
 * it accepts the registration and then stays silent, which otherwise looks exactly like a device
 * that is sitting still. This logs a warning and registers again, backing off between attempts, and
 * stops at the first delivery.
 *
 * @param deliveries changes whenever an activity broadcast is received
 * @param reRegister drops the current registration and requests a new one
 */
class ActivityUpdatesWatchdog(
    private val scope: CoroutineScope,
    private val deliveries: StateFlow<Long>,
    private val reRegister: () -> Unit,
) {
  private var job: Job? = null

  /**
   * Starts waiting for the first delivery. Does nothing if already waiting, so that the successful
   * re-registrations this causes don't reset the backoff.
   *
   * @param deliveriesBeforeRegistering the value of [deliveries] when the registration was
   *   requested, so that a delivery that beats the registration callback still counts
   */
  fun start(deliveriesBeforeRegistering: Long) {
    if (job?.isActive == true) return
    job = scope.launch {
      var wait = INITIAL_WAIT
      while (
          withTimeoutOrNull(wait) { deliveries.first { it != deliveriesBeforeRegistering } } == null
      ) {
        Timber.w(
            "No activity updates received within $wait of registering; registering again. " +
                "If this keeps happening, restarting the device may be needed",
        )
        reRegister()
        wait = (wait * 2).coerceAtMost(MAX_WAIT)
      }
      Timber.d("Activity updates are being delivered")
    }
  }

  fun stop() {
    job?.cancel()
    job = null
  }

  companion object {
    val INITIAL_WAIT: Duration = 5.minutes
    val MAX_WAIT: Duration = 1.hours
  }
}
