package org.owntracks.android.services

import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.owntracks.android.preferences.Preferences
import org.owntracks.android.preferences.types.MonitoringMode
import timber.log.Timber

enum class DetectedActivityChange {
  ON_FOOT,
  IN_VEHICLE,
  STILL,
  // Appended last so existing ordinals (used for the IntArray IPC to BackgroundService) stay
  // stable.
  CYCLING,
}

/**
 * Maps a detected activity onto the OwnTracks `motionactivities` vocabulary (stationary / walking /
 * running / automotive / cycling / unknown) for publishing. The controller collapses Google's
 * richer set to three states, so we emit the closest spec term for each.
 */
fun DetectedActivityChange.toMotionActivities(): List<String> =
    when (this) {
      DetectedActivityChange.ON_FOOT -> listOf("walking")
      DetectedActivityChange.IN_VEHICLE -> listOf("automotive")
      DetectedActivityChange.STILL -> listOf("stationary")
      DetectedActivityChange.CYCLING -> listOf("cycling")
    }

/**
 * Decision engine for activity-triggered adaptive monitoring
 * ([Preferences.autoMonitoringByActivity]).
 *
 * On an active transition it sets a high-accuracy boost flag the location request reads (via
 * [effectiveLocatorSettings]) without changing the user's stored config: on foot ->
 * [Preferences.locatorBoostedByActivity] (fixed on-foot interval); driving ->
 * [Preferences.locatorBoostedByDriving] (speed-tiered interval, see [DrivingSpeedTier]). The two
 * are mutually exclusive. Hysteresis: boost only after an optional entry dwell
 * ([Preferences.activityEntryDelaySeconds]; 0 = immediate) so brief bursts the Activity Recognition
 * API reports don't flap the locator, and revert only after a sustained still period
 * ([Preferences.activityRevertDelaySeconds]). A manual monitoring-mode change clears the boost and
 * suppresses it until the next clean still -> active cycle.
 *
 * The on-foot boost is suspended while the GNSS receiver can't get a fix (see [onGnssFixChanged]),
 * which mostly means walking around indoors: there the receiver runs at full power searching for
 * satellites it can't see, and the fused provider falls back on wifi positions anyway. While
 * suspended, it probes again with a growing delay in between, and resumes at once if another app's
 * GNSS use shows that a fix is available. A still transition ends the suspension, so the next walk
 * starts afresh.
 *
 * Entry points are `@Synchronized`: a remote `setConfiguration` change can arrive on a background
 * thread while transitions are handled on the main thread.
 */
class ActivityMonitoringModeController(
    private val preferences: Preferences,
    private val scope: CoroutineScope,
    private val hasPreciseLocation: () -> Boolean = { true },
) {
  private var revertJob: Job? = null
  private var entryJob: Job? = null

  private var suppressedByManualOverride = false
  private var sawStillSinceOverride = false

  // Whether the GNSS receiver has a fix right now, as last reported by onGnssFixChanged.
  private var gnssHasFix = false
  // Runs while the on-foot boost is on without a fix; suspends the boost if none arrives in time.
  private var noFixJob: Job? = null
  // Set while the on-foot boost is suspended for want of a fix; probeJob turns it back on to retry.
  private var onFootBoostSuspended = false
  private var probeJob: Job? = null
  private var probeDelay = INITIAL_PROBE_DELAY

  /**
   * Clears a boost left stale by a previous process (e.g. killed mid-trip) so it can't drain power.
   */
  @Synchronized
  fun onServiceStart() {
    if (preferences.locatorBoostedByActivity || preferences.locatorBoostedByDriving) {
      Timber.i("Clearing stale activity locator boost on service start")
      clearBoost()
    }
  }

  @Synchronized
  fun onActivityChange(change: DetectedActivityChange) {
    when (change) {
      DetectedActivityChange.ON_FOOT -> onActiveDetected(onFoot = true)
      DetectedActivityChange.IN_VEHICLE -> onActiveDetected(onFoot = false)
      DetectedActivityChange.STILL -> stillDetected()
      // Cycling is active but slower/stop-start like walking, so use the fixed on-foot boost
      // rather than the speed-tiered driving profile.
      DetectedActivityChange.CYCLING -> onActiveDetected(onFoot = true)
    }
  }

  /**
   * Driving detected from GPS speed rather than Activity Recognition. Boosts like
   * [onActivityChange] with [DetectedActivityChange.IN_VEHICLE], but without the entry delay: the
   * delay is there to filter out brief bursts of activity, and a fix at vehicle speed already
   * confirms the drive.
   */
  @Synchronized
  fun onVehicleSpeedDetected() {
    onActiveDetected(onFoot = false, skipEntryDelay = true)
  }

  private fun onActiveDetected(onFoot: Boolean, skipEntryDelay: Boolean = false) {
    if (!proceedWithActiveDetection()) return
    cancelPendingRevert()
    if (preferences.monitoring == MonitoringMode.Move) {
      Timber.d("Active detected but already in Move mode; nothing to boost")
      return
    }
    if (!hasPreciseLocation()) {
      // Without Precise location, high accuracy is silently downgraded to coarse, so a boost gains
      // nothing.
      Timber.i("Active detected but Precise location isn't granted; skipping locator boost")
      return
    }
    if (onFoot && onFootBoostSuspended) {
      Timber.d("On foot, but the boost is suspended until a GNSS fix is available")
      return
    }
    val alreadyBoosted = preferences.locatorBoostedByActivity || preferences.locatorBoostedByDriving
    val entryDelaySeconds = preferences.activityEntryDelaySeconds
    if (alreadyBoosted || entryDelaySeconds <= 0 || skipEntryDelay) {
      // Already high accuracy (just switch transport profile if needed), no entry dwell set, or
      // the caller has already confirmed the activity.
      cancelPendingEntry()
      applyBoost(onFoot)
    } else {
      // Gate fast-in behind a dwell: only boost once we've stayed active for the delay, so brief
      // bursts the Activity Recognition API reports aggressively (e.g. a short walk to the kitchen)
      // don't flap the locator. Going STILL before the dwell elapses cancels it.
      Timber.i("Active detected; arming locator boost in ${entryDelaySeconds}s (entry dwell)")
      cancelPendingEntry()
      entryJob = scope.launch {
        delay(entryDelaySeconds.seconds)
        onEntryDwellElapsed(onFoot)
      }
    }
  }

  @Synchronized
  private fun onEntryDwellElapsed(onFoot: Boolean) {
    entryJob = null
    // State may have changed during the dwell (mode change, permission revoked, or the driving
    // toggle switched off — onDrivingBoostFeatureDisabled can't cancel a pending entry because it
    // only acts once a boost flag is set, so re-check here).
    if (preferences.monitoring == MonitoringMode.Move || !hasPreciseLocation()) return
    if (!onFoot && !preferences.boostLocatorWhileDriving) return
    Timber.i("Entry dwell elapsed; boosting locator to high accuracy")
    applyBoost(onFoot)
  }

  /** Sets the appropriate boost flag; the two are mutually exclusive, so clear the other. */
  private fun applyBoost(onFoot: Boolean) {
    if (onFoot) {
      if (preferences.locatorBoostedByDriving) preferences.locatorBoostedByDriving = false
      if (preferences.locatorBoostedByActivity) {
        Timber.d("On-foot; locator is already boosted")
      } else {
        Timber.i("Boosting locator to high accuracy (on foot)")
        preferences.locatorBoostedByActivity = true
        if (!gnssHasFix) armNoFixTimer(FIRST_FIX_TIMEOUT)
      }
    } else {
      endOnFootSuspension()
      if (preferences.locatorBoostedByActivity) preferences.locatorBoostedByActivity = false
      if (preferences.locatorBoostedByDriving) {
        Timber.d("Driving; locator is already boosted")
      } else {
        Timber.i("Boosting locator to high accuracy (driving, speed-tiered)")
        preferences.locatorBoostedByDriving = true
      }
    }
  }

  /** Returns whether to act on an active (on-foot / driving) detection given the override state. */
  private fun proceedWithActiveDetection(): Boolean {
    if (suppressedByManualOverride) {
      if (!sawStillSinceOverride) {
        Timber.d("Active detected but suppressed by manual override (no still yet); ignoring")
        return false
      }
      Timber.i("Clean still -> active cycle seen; resuming activity-based monitoring")
      suppressedByManualOverride = false
    }
    return true
  }

  private fun stillDetected() {
    // A brief active burst that never dwelled long enough to boost: drop the pending entry.
    cancelPendingEntry()
    if (onFootBoostSuspended) {
      Timber.i("Still detected; ending the on-foot boost suspension")
      endOnFootSuspension()
    }
    if (suppressedByManualOverride) {
      sawStillSinceOverride = true
      Timber.d("Still detected while suppressed; arming resume on the next active transition")
      return
    }
    if (!preferences.locatorBoostedByActivity && !preferences.locatorBoostedByDriving) {
      Timber.d("Still detected but locator wasn't boosted; nothing to revert")
      return
    }
    val delaySeconds = preferences.activityRevertDelaySeconds
    Timber.i("Still detected; arming locator-boost revert in ${delaySeconds}s")
    cancelPendingRevert()
    revertJob = scope.launch {
      delay(delaySeconds.seconds)
      onRevertTimerElapsed()
    }
  }

  /** Clears the boost immediately, e.g. when the feature is switched off. */
  @Synchronized
  fun onFeatureDisabled() {
    cancelPendingEntry()
    cancelPendingRevert()
    clearBoost()
  }

  /**
   * Clears an active driving boost immediately, e.g. when [Preferences.boostLocatorWhileDriving] is
   * switched off mid-drive. Unlike [onFeatureDisabled], leaves an active on-foot/cycling boost
   * untouched, since that boost may be unrelated to the driving toggle.
   */
  @Synchronized
  fun onDrivingBoostFeatureDisabled() {
    if (preferences.locatorBoostedByDriving) {
      cancelPendingRevert()
      Timber.i("Reverting driving locator boost (feature disabled)")
      preferences.locatorBoostedByDriving = false
    }
  }

  /**
   * The controller never changes [Preferences.monitoring] itself, so any change is the user's:
   * clear the boost and back off until the next clean still -> active cycle.
   */
  @Synchronized
  fun onMonitoringModeChangedExternally(newMode: MonitoringMode) {
    Timber.i("Manual monitoring change to $newMode detected; backing off activity-based switching")
    cancelPendingEntry()
    cancelPendingRevert()
    clearBoost()
    suppressedByManualOverride = true
    sawStillSinceOverride = false
  }

  @Synchronized
  private fun onRevertTimerElapsed() {
    clearBoost()
  }

  /**
   * Called when the GNSS receiver gains or loses a fix (see
   * [org.owntracks.android.location.GnssFixMonitor]). Losing the fix during an on-foot boost
   * suspends the boost if it isn't regained within [FIX_LOST_TIMEOUT]; gaining one while suspended
   * resumes the boost at once, which covers both a probe that succeeds and another app's GNSS use.
   */
  @Synchronized
  fun onGnssFixChanged(hasFix: Boolean) {
    gnssHasFix = hasFix
    if (hasFix) {
      cancelNoFixTimer()
      probeDelay = INITIAL_PROBE_DELAY
      if (onFootBoostSuspended) {
        endOnFootSuspension()
        if (preferences.monitoring != MonitoringMode.Move && hasPreciseLocation()) {
          Timber.i("GNSS fix available; resuming the on-foot locator boost")
          preferences.locatorBoostedByActivity = true
        }
      }
    } else if (preferences.locatorBoostedByActivity) {
      armNoFixTimer(FIX_LOST_TIMEOUT)
    }
  }

  private fun armNoFixTimer(timeout: Duration) {
    cancelNoFixTimer()
    noFixJob = scope.launch {
      delay(timeout)
      onNoFixTimerElapsed(timeout)
    }
  }

  @Synchronized
  private fun onNoFixTimerElapsed(timeout: Duration) {
    noFixJob = null
    if (!preferences.locatorBoostedByActivity || gnssHasFix) return
    val nextProbe = probeDelay
    Timber.i(
        "No GNSS fix within $timeout of boosting on foot (probably indoors); suspending the " +
            "boost and trying again in $nextProbe",
    )
    preferences.locatorBoostedByActivity = false
    onFootBoostSuspended = true
    probeDelay = (probeDelay * 2).coerceAtMost(MAX_PROBE_DELAY)
    probeJob?.cancel()
    probeJob = scope.launch {
      delay(nextProbe)
      onProbeDue()
    }
  }

  @Synchronized
  private fun onProbeDue() {
    probeJob = null
    if (!onFootBoostSuspended) return
    if (preferences.monitoring == MonitoringMode.Move || !hasPreciseLocation()) {
      endOnFootSuspension()
      return
    }
    Timber.i("Boosting locator on foot again to check for a GNSS fix")
    onFootBoostSuspended = false
    preferences.locatorBoostedByActivity = true
    if (!gnssHasFix) armNoFixTimer(PROBE_TIMEOUT)
  }

  private fun cancelNoFixTimer() {
    noFixJob?.cancel()
    noFixJob = null
  }

  private fun endOnFootSuspension() {
    onFootBoostSuspended = false
    probeJob?.cancel()
    probeJob = null
    cancelNoFixTimer()
    probeDelay = INITIAL_PROBE_DELAY
  }

  private fun clearBoost() {
    endOnFootSuspension()
    if (preferences.locatorBoostedByActivity) {
      Timber.i("Reverting on-foot locator boost")
      preferences.locatorBoostedByActivity = false
    }
    if (preferences.locatorBoostedByDriving) {
      Timber.i("Reverting driving locator boost")
      preferences.locatorBoostedByDriving = false
    }
  }

  private fun cancelPendingRevert() {
    revertJob?.cancel()
    revertJob = null
  }

  private fun cancelPendingEntry() {
    entryJob?.cancel()
    entryJob = null
  }

  companion object {
    /** How long a new on-foot boost has to get a first fix, allowing for a cold start. */
    val FIRST_FIX_TIMEOUT: Duration = 60.seconds

    /** How long a lost fix may stay lost during an on-foot boost, e.g. under trees or in a lane. */
    val FIX_LOST_TIMEOUT: Duration = 60.seconds

    /** How long a probe has: the receiver was used recently, so outdoors a fix comes quickly. */
    val PROBE_TIMEOUT: Duration = 30.seconds

    /** Delay before the first probe after suspending; doubles after each failed probe. */
    val INITIAL_PROBE_DELAY: Duration = 2.minutes
    val MAX_PROBE_DELAY: Duration = 8.minutes
  }
}
