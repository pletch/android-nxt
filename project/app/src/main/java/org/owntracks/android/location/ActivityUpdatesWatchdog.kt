package org.owntracks.android.location

import android.os.SystemClock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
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
 * It also notices when updates stop after working for a while, which a first-delivery check can't
 * see: when a backup (GPS speed, the step counter) catches an activity that Activity Recognition
 * hasn't reported, see [onActivityMissed]. And because neither check can see a silent AR when no
 * backup catches anything, it also registers again once a day while the phone is still, see
 * [onDeviceStill].
 *
 * @param deliveries changes whenever an activity broadcast is received
 * @param reRegister drops the current registration and requests a new one
 * @param elapsedRealtime milliseconds since boot, counting deep sleep (so a day is a real day)
 */
class ActivityUpdatesWatchdog(
    private val scope: CoroutineScope,
    private val deliveries: StateFlow<Long>,
    private val reRegister: () -> Unit,
    private val elapsedRealtime: () -> Long = SystemClock::elapsedRealtime,
) {
  private var job: Job? = null
  private var missedVehicleJob: Job? = null
  private var cooldownJob: Job? = null
  // When the current registration was confirmed (elapsedRealtime), or null before the first.
  private var registeredAt: Long? = null

  /**
   * Starts waiting for the first delivery. Does nothing if already waiting, so that the successful
   * re-registrations this causes don't reset the backoff.
   *
   * @param deliveriesBeforeRegistering the value of [deliveries] when the registration was
   *   requested, so that a delivery that beats the registration callback still counts
   */
  fun start(deliveriesBeforeRegistering: Long) {
    registeredAt = elapsedRealtime()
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

  /**
   * A backup (GPS speed, the step counter) caught an activity, e.g. a drive or a walk, that
   * Activity Recognition hasn't reported. A working AR reports something within a few minutes of
   * it, so if nothing at all is delivered within [MISSED_ACTIVITY_GRACE], registers again: Play
   * Services can go silent after days of working, until a re-registration or a reboot. Waiting
   * first, rather than registering again at once, avoids resetting a working transition detector
   * just as it is about to report. Does this at most once per [MISSED_ACTIVITY_COOLDOWN], since a
   * re-registration that doesn't help won't help any better a few minutes later.
   *
   * @param activity what was caught, for the log, e.g. "Driving"
   */
  fun onActivityMissed(activity: String) {
    if (missedVehicleJob?.isActive == true || cooldownJob?.isActive == true) return
    val deliveriesBefore = deliveries.value
    missedVehicleJob = scope.launch {
      val delivered =
          withTimeoutOrNull(MISSED_ACTIVITY_GRACE) { deliveries.first { it != deliveriesBefore } }
      if (delivered != null) return@launch
      Timber.w(
          "$activity for $MISSED_ACTIVITY_GRACE with no activity updates at all; registering " +
              "again. If this keeps happening, restarting the device may be needed",
      )
      cooldownJob = scope.launch { delay(MISSED_ACTIVITY_COOLDOWN) }
      reRegister()
    }
  }

  /**
   * The phone is still (it has just entered deep Doze, which Android only does once it judges the
   * phone stationary) and no boost is on. Registers again if the current registration is at least
   * [PROACTIVE_INTERVAL] old. Play Services can go silent after days of working, and this limits
   * that to about a day even when no backup catches a missed activity. Registering again resets
   * AR's transition detector, which drops any transition it was about to report; while the phone is
   * still there is none to lose.
   */
  fun onDeviceStill() {
    val registeredAt = registeredAt ?: return
    // A re-registration is already in progress, from one of the other checks.
    if (job?.isActive == true || missedVehicleJob?.isActive == true) return
    val age = (elapsedRealtime() - registeredAt).milliseconds
    if (age < PROACTIVE_INTERVAL) return
    Timber.i("Registering for activity updates again while still; the registration is $age old")
    // Reset now, so another idle entry before the callback doesn't register a second time.
    this.registeredAt = elapsedRealtime()
    reRegister()
  }

  fun stop() {
    job?.cancel()
    job = null
    missedVehicleJob?.cancel()
    missedVehicleJob = null
  }

  companion object {
    val INITIAL_WAIT: Duration = 5.minutes
    val MAX_WAIT: Duration = 1.hours
    val MISSED_ACTIVITY_GRACE: Duration = 5.minutes
    val MISSED_ACTIVITY_COOLDOWN: Duration = 1.hours

    /**
     * Under a day, so the re-registration doesn't drift later each day, waiting for the phone to be
     * still: it happens at the first still moment after this.
     */
    val PROACTIVE_INTERVAL: Duration = 20.hours
  }
}
