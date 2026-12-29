package org.owntracks.android.services

/**
 * Speed-tiered sampling interval for the driving locator boost. The interval is derived from the
 * vehicle's current speed (already carried on every `Location.getSpeed()`), so the GPS can
 * duty-cycle at high speed — a longer interval still gives good spatial coverage when you're
 * covering ground fast — while slow/city driving keeps a tighter interval to capture turns.
 *
 * Bands are sticky: [HYSTERESIS_KMH] of margin is required to cross a boundary, so steady driving
 * near a threshold doesn't churn the location request.
 */
object DrivingSpeedTier {
  // (exclusive upper speed bound in km/h) to (sampling interval in seconds), ascending by speed.
  // Intervals must stay distinct: intervalSecondsForSpeed recovers the current band by matching on
  // the interval value, so a duplicate would resolve to the wrong band and break the hysteresis.
  private val BANDS =
      listOf(
          30 to 6, // city / traffic: tight, capture turns
          70 to 9, // arterial roads
          110 to 12, // highway
          Int.MAX_VALUE to 16,
      ) // motorway: coarse, let the GPS sleep between fixes

  private const val HYSTERESIS_KMH = 8

  /**
   * GPS-speed thresholds for engaging/disengaging the driving boost when Activity Recognition
   * misses it (AR is accelerometer-based and reports STILL during smooth constant-velocity
   * cruising, so speed is the only reliable vehicle signal there). [DRIVING_ENTER_KMH] sits above
   * running and typical cycling so those aren't misread as driving; the gap down to
   * [DRIVING_EXIT_KMH] is hysteresis so a stop-and-go crawl doesn't flap the boost.
   */
  const val DRIVING_ENTER_KMH = 36f

  const val DRIVING_EXIT_KMH = 9f

  /**
   * Consecutive vehicular-speed fixes required before GPS speed will override an *already active*
   * on-foot / cycling boost (switching it straight to the driving profile). One fix is enough to
   * engage from no boost; overriding AR's on-foot classification demands sustained speed so a brief
   * fast downhill on a bike isn't misread as driving.
   */
  const val DRIVING_OVERRIDE_CONFIRMATION_FIXES = 2

  /**
   * Average-speed threshold for engaging the driving boost from the distance between two
   * consecutive unboosted fixes (see [derivedSpeedKmh]). Unboosted fixes come about a minute apart
   * and their instantaneous speed often reads low on slow neighborhood streets, so a drive could go
   * minutes without one fix reaching [DRIVING_ENTER_KMH]. The average is a conservative lower bound
   * (straight-line distance, less both fixes' accuracy, over a minute), so it can use a lower
   * threshold that is still above sustained running speed.
   */
  const val DERIVED_SPEED_ENTER_KMH = 30f

  /** Shortest gap between fixes worth averaging over; shorter gaps are dominated by fix noise. */
  const val DERIVED_SPEED_MIN_SECONDS = 15.0

  /**
   * Longest gap between fixes worth averaging over; past this the previous fix is from before the
   * trip (e.g. parked at home for hours) and says nothing about current speed.
   */
  const val DERIVED_SPEED_MAX_SECONDS = 150.0

  /**
   * Average speed in km/h between two fixes [distanceMetres] apart and [elapsedSeconds] apart,
   * discounting the distance by both fixes' accuracy radii so a jump between imprecise (e.g. wifi)
   * positions isn't read as movement. Returns null when the gap is outside
   * [DERIVED_SPEED_MIN_SECONDS]..[DERIVED_SPEED_MAX_SECONDS], so it can't be trusted.
   */
  fun derivedSpeedKmh(
      distanceMetres: Float,
      accuracyMetres: Float,
      previousAccuracyMetres: Float,
      elapsedSeconds: Double,
  ): Float? {
    if (elapsedSeconds < DERIVED_SPEED_MIN_SECONDS || elapsedSeconds > DERIVED_SPEED_MAX_SECONDS) {
      return null
    }
    val certainMetres = (distanceMetres - accuracyMetres - previousAccuracyMetres).coerceAtLeast(0f)
    return mpsToKmh((certainMetres / elapsedSeconds).toFloat())
  }

  /** The interval the boost starts at before any speed is observed. */
  val DEFAULT_INTERVAL_SECONDS = BANDS.last().second

  fun mpsToKmh(speedMetresPerSecond: Float): Float = speedMetresPerSecond * 3.6f

  /**
   * The sampling interval to use for [speedKmh], given the [currentIntervalSeconds] currently in
   * effect. Crossing a band boundary requires [HYSTERESIS_KMH] of margin, so the band is sticky.
   */
  fun intervalSecondsForSpeed(speedKmh: Float, currentIntervalSeconds: Int): Int {
    var band =
        BANDS.indexOfFirst { it.second == currentIntervalSeconds }
            .let { if (it < 0) BANDS.lastIndex else it }
    // Move to faster bands (higher index) only once speed clears the upper bound by the margin.
    while (band < BANDS.lastIndex && speedKmh >= BANDS[band].first + HYSTERESIS_KMH) band++
    // Move to slower bands only once speed drops below the lower boundary by the margin.
    while (band > 0 && speedKmh < BANDS[band - 1].first - HYSTERESIS_KMH) band--
    return BANDS[band].second
  }
}
