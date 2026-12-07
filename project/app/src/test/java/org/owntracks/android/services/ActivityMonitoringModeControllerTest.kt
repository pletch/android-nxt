package org.owntracks.android.services

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.owntracks.android.preferences.InMemoryPreferencesStore
import org.owntracks.android.preferences.Preferences
import org.owntracks.android.preferences.types.MonitoringMode
import org.owntracks.android.test.SimpleIdlingResource

@OptIn(ExperimentalCoroutinesApi::class)
class ActivityMonitoringModeControllerTest {
  private lateinit var preferences: Preferences

  @Before
  fun setup() {
    preferences = Preferences(InMemoryPreferencesStore(), SimpleIdlingResource("mock", true))
    preferences.autoMonitoringByActivity = true
    preferences.activityRevertDelaySeconds = REVERT_DELAY_SECONDS
    // Most tests are about what happens once boosted, so boost at once unless a test says otherwise
    preferences.activityEntryDelaySeconds = 0
    preferences.monitoring = MonitoringMode.Significant
    preferences.locatorInterval = BASE_INTERVAL
    preferences.locatorDisplacement = BASE_DISPLACEMENT
    preferences.locatorPriority = null
  }

  /** The whole point of the boost flag: the user's stored locator config is never mutated. */
  private fun assertConfiguredLocatorSettingsUntouched() {
    assertNull(preferences.locatorPriority)
    assertEquals(BASE_INTERVAL, preferences.locatorInterval)
    assertEquals(BASE_DISPLACEMENT, preferences.locatorDisplacement)
  }

  @Test
  fun `on-foot detection sets the boost flag without mutating stored locator settings`() = runTest {
    val controller = ActivityMonitoringModeController(preferences, backgroundScope)

    controller.onActivityChange(DetectedActivityChange.ON_FOOT)
    runCurrent()

    assertTrue(preferences.locatorBoostedByActivity)
    assertEquals(MonitoringMode.Significant, preferences.monitoring)
    assertConfiguredLocatorSettingsUntouched()
  }

  @Test
  fun `boost is cleared only after the revert delay`() = runTest {
    val controller = ActivityMonitoringModeController(preferences, backgroundScope)
    controller.onGnssFixChanged(true) // outdoors, so the boost isn't suspended

    controller.onActivityChange(DetectedActivityChange.ON_FOOT)
    controller.onActivityChange(DetectedActivityChange.STILL)

    advanceTimeBy((REVERT_DELAY_SECONDS - 1) * 1000L)
    runCurrent()
    assertTrue(preferences.locatorBoostedByActivity) // not yet

    advanceTimeBy(2_000L)
    runCurrent()
    assertFalse(preferences.locatorBoostedByActivity)
    assertConfiguredLocatorSettingsUntouched()
  }

  @Test
  fun `renewed on-foot before the delay cancels the pending revert`() = runTest {
    val controller = ActivityMonitoringModeController(preferences, backgroundScope)
    controller.onGnssFixChanged(true) // outdoors, so the boost isn't suspended

    controller.onActivityChange(DetectedActivityChange.ON_FOOT)
    controller.onActivityChange(DetectedActivityChange.STILL)
    advanceTimeBy((REVERT_DELAY_SECONDS / 2) * 1000L)
    controller.onActivityChange(DetectedActivityChange.ON_FOOT) // e.g. a pause at a crosswalk
    advanceTimeBy(REVERT_DELAY_SECONDS * 1000L)
    runCurrent()

    assertTrue(preferences.locatorBoostedByActivity)
  }

  @Test
  fun `no boost is applied when already in Move mode`() = runTest {
    preferences.monitoring = MonitoringMode.Move
    val controller = ActivityMonitoringModeController(preferences, backgroundScope)

    controller.onActivityChange(DetectedActivityChange.ON_FOOT)

    assertFalse(preferences.locatorBoostedByActivity)
  }

  @Test
  fun `no boost is applied when Precise location is not granted`() = runTest {
    val controller =
        ActivityMonitoringModeController(
            preferences,
            backgroundScope,
            hasPreciseLocation = { false },
        )

    controller.onActivityChange(DetectedActivityChange.ON_FOOT)

    assertFalse(preferences.locatorBoostedByActivity)
    assertConfiguredLocatorSettingsUntouched()
  }

  @Test
  fun `disabling the feature while boosted clears the boost immediately`() = runTest {
    val controller = ActivityMonitoringModeController(preferences, backgroundScope)

    controller.onActivityChange(DetectedActivityChange.ON_FOOT)
    assertTrue(preferences.locatorBoostedByActivity)

    controller.onFeatureDisabled()
    assertFalse(preferences.locatorBoostedByActivity)
  }

  @Test
  fun `onServiceStart clears a stale boost left by a previous process`() = runTest {
    preferences.locatorBoostedByActivity = true // simulate a process killed mid-walk

    ActivityMonitoringModeController(preferences, backgroundScope).onServiceStart()

    assertFalse(preferences.locatorBoostedByActivity)
  }

  @Test
  fun `a manual monitoring change clears the boost and backs off`() = runTest {
    val controller = ActivityMonitoringModeController(preferences, backgroundScope)

    controller.onActivityChange(DetectedActivityChange.ON_FOOT)
    preferences.monitoring = MonitoringMode.Quiet
    controller.onMonitoringModeChangedExternally(MonitoringMode.Quiet)

    assertFalse(preferences.locatorBoostedByActivity)

    // suppressed: on-foot alone (no still since the override) must not re-boost
    controller.onActivityChange(DetectedActivityChange.ON_FOOT)
    assertFalse(preferences.locatorBoostedByActivity)
  }

  @Test
  fun `auto-boost resumes only after a clean still then on-foot cycle following an override`() =
      runTest {
        val controller = ActivityMonitoringModeController(preferences, backgroundScope)

        controller.onActivityChange(DetectedActivityChange.ON_FOOT)
        preferences.monitoring = MonitoringMode.Quiet
        controller.onMonitoringModeChangedExternally(MonitoringMode.Quiet) // suppress

        controller.onActivityChange(DetectedActivityChange.ON_FOOT) // no still yet -> ignored
        assertFalse(preferences.locatorBoostedByActivity)

        controller.onActivityChange(DetectedActivityChange.STILL) // the "still" half
        controller.onActivityChange(DetectedActivityChange.ON_FOOT) // resume + boost

        assertTrue(preferences.locatorBoostedByActivity)
      }

  @Test
  fun `a manual monitoring change cancels a pending revert without leaving a boost`() = runTest {
    val controller = ActivityMonitoringModeController(preferences, backgroundScope)

    controller.onActivityChange(DetectedActivityChange.ON_FOOT)
    controller.onActivityChange(DetectedActivityChange.STILL) // revert pending

    preferences.monitoring = MonitoringMode.Quiet
    controller.onMonitoringModeChangedExternally(MonitoringMode.Quiet) // clears + cancels revert

    advanceTimeBy(REVERT_DELAY_SECONDS * 1000L + 1000L)
    runCurrent()

    assertFalse(preferences.locatorBoostedByActivity)
  }

  @Test
  fun `in-vehicle detection sets the driving boost flag, not the on-foot one`() = runTest {
    val controller = ActivityMonitoringModeController(preferences, backgroundScope)

    controller.onActivityChange(DetectedActivityChange.IN_VEHICLE)
    runCurrent()

    assertTrue(preferences.locatorBoostedByDriving)
    assertFalse(preferences.locatorBoostedByActivity)
    assertConfiguredLocatorSettingsUntouched()
  }

  @Test
  fun `switching from walking to driving moves the boost between flags`() = runTest {
    val controller = ActivityMonitoringModeController(preferences, backgroundScope)

    controller.onActivityChange(DetectedActivityChange.ON_FOOT)
    runCurrent()
    assertTrue(preferences.locatorBoostedByActivity)

    controller.onActivityChange(DetectedActivityChange.IN_VEHICLE)
    runCurrent()
    assertFalse(preferences.locatorBoostedByActivity)
    assertTrue(preferences.locatorBoostedByDriving)
  }

  @Test
  fun `becoming still reverts the driving boost after the delay`() = runTest {
    val controller = ActivityMonitoringModeController(preferences, backgroundScope)

    controller.onActivityChange(DetectedActivityChange.IN_VEHICLE)
    controller.onActivityChange(DetectedActivityChange.STILL)
    assertTrue(preferences.locatorBoostedByDriving) // still boosted during the slow-out window

    advanceTimeBy(REVERT_DELAY_SECONDS * 1000L + 1000L)
    runCurrent()

    assertFalse(preferences.locatorBoostedByDriving)
  }

  @Test
  fun `with an entry delay the boost waits for sustained activity`() = runTest {
    preferences.activityEntryDelaySeconds = ENTRY_DELAY_SECONDS
    val controller = ActivityMonitoringModeController(preferences, backgroundScope)

    controller.onActivityChange(DetectedActivityChange.ON_FOOT)
    runCurrent()
    assertFalse(preferences.locatorBoostedByActivity) // dwell not elapsed yet

    advanceTimeBy(ENTRY_DELAY_SECONDS * 1000L + 1000L)
    runCurrent()
    assertTrue(preferences.locatorBoostedByActivity)
  }

  @Test
  fun `a brief activity that stops before the entry delay never boosts`() = runTest {
    preferences.activityEntryDelaySeconds = ENTRY_DELAY_SECONDS
    val controller = ActivityMonitoringModeController(preferences, backgroundScope)

    controller.onActivityChange(DetectedActivityChange.ON_FOOT) // e.g. a walk to the kitchen
    advanceTimeBy(10_000L) // less than the entry delay
    controller.onActivityChange(DetectedActivityChange.STILL) // stopped before the dwell elapsed

    advanceTimeBy(ENTRY_DELAY_SECONDS * 1000L + 1000L)
    runCurrent()
    assertFalse(preferences.locatorBoostedByActivity) // never boosted
  }

  @Test
  fun `entry delay does not re-apply once boosted - transport switch is immediate`() = runTest {
    preferences.activityEntryDelaySeconds = ENTRY_DELAY_SECONDS
    val controller = ActivityMonitoringModeController(preferences, backgroundScope)

    controller.onActivityChange(DetectedActivityChange.ON_FOOT)
    advanceTimeBy(ENTRY_DELAY_SECONDS * 1000L + 1000L)
    runCurrent()
    assertTrue(preferences.locatorBoostedByActivity)

    // Already boosted: switching to driving applies immediately, no second dwell.
    controller.onActivityChange(DetectedActivityChange.IN_VEHICLE)
    runCurrent()
    assertFalse(preferences.locatorBoostedByActivity)
    assertTrue(preferences.locatorBoostedByDriving)
  }

  @Test
  fun `a driving entry dwell does not boost after the driving toggle is switched off`() = runTest {
    preferences.activityEntryDelaySeconds = ENTRY_DELAY_SECONDS
    val controller = ActivityMonitoringModeController(preferences, backgroundScope)

    controller.onActivityChange(DetectedActivityChange.IN_VEHICLE) // dwell armed
    preferences.boostLocatorWhileDriving = false // user opts out mid-dwell
    controller.onDrivingBoostFeatureDisabled() // what the preference-change handler calls

    advanceTimeBy(ENTRY_DELAY_SECONDS * 1000L + 1000L)
    runCurrent()
    assertFalse(preferences.locatorBoostedByDriving)
  }

  @Test
  fun `the driving toggle does not affect a pending on-foot entry dwell`() = runTest {
    preferences.activityEntryDelaySeconds = ENTRY_DELAY_SECONDS
    val controller = ActivityMonitoringModeController(preferences, backgroundScope)

    controller.onActivityChange(DetectedActivityChange.ON_FOOT) // dwell armed
    preferences.boostLocatorWhileDriving = false
    controller.onDrivingBoostFeatureDisabled()

    advanceTimeBy(ENTRY_DELAY_SECONDS * 1000L + 1000L)
    runCurrent()
    assertTrue(preferences.locatorBoostedByActivity)
  }

  @Test
  fun `an on-foot boost with no GNSS fix is suspended after the first-fix timeout`() = runTest {
    val controller = ActivityMonitoringModeController(preferences, backgroundScope)

    controller.onActivityChange(DetectedActivityChange.ON_FOOT)
    advanceTimeBy(FIRST_FIX_TIMEOUT_MS - 1000L)
    runCurrent()
    assertTrue(preferences.locatorBoostedByActivity)

    advanceTimeBy(2000L)
    runCurrent()
    assertFalse(preferences.locatorBoostedByActivity)
  }

  @Test
  fun `an on-foot boost that gets a fix stays on`() = runTest {
    val controller = ActivityMonitoringModeController(preferences, backgroundScope)

    controller.onActivityChange(DetectedActivityChange.ON_FOOT)
    advanceTimeBy(10_000L)
    controller.onGnssFixChanged(true)
    advanceTimeBy(60 * 60_000L)
    runCurrent()
    assertTrue(preferences.locatorBoostedByActivity)
  }

  @Test
  fun `a fix lost for longer than the timeout suspends the boost, a brief loss doesn't`() =
      runTest {
        val controller = ActivityMonitoringModeController(preferences, backgroundScope)
        controller.onGnssFixChanged(true)
        controller.onActivityChange(DetectedActivityChange.ON_FOOT)

        controller.onGnssFixChanged(false)
        advanceTimeBy(FIX_LOST_TIMEOUT_MS - 1000L)
        controller.onGnssFixChanged(true)
        advanceTimeBy(FIX_LOST_TIMEOUT_MS * 2)
        runCurrent()
        assertTrue(preferences.locatorBoostedByActivity)

        controller.onGnssFixChanged(false)
        advanceTimeBy(FIX_LOST_TIMEOUT_MS + 1000L)
        runCurrent()
        assertFalse(preferences.locatorBoostedByActivity)
      }

  @Test
  fun `while suspended, on-foot detections don't re-boost`() = runTest {
    val controller = ActivityMonitoringModeController(preferences, backgroundScope)
    controller.onActivityChange(DetectedActivityChange.ON_FOOT)
    advanceTimeBy(FIRST_FIX_TIMEOUT_MS + 1000L)
    runCurrent()

    controller.onActivityChange(DetectedActivityChange.ON_FOOT)
    runCurrent()
    assertFalse(preferences.locatorBoostedByActivity)
  }

  @Test
  fun `a probe re-boosts after a growing delay and resumes if it gets a fix`() = runTest {
    val controller = ActivityMonitoringModeController(preferences, backgroundScope)
    controller.onActivityChange(DetectedActivityChange.ON_FOOT)
    advanceTimeBy(FIRST_FIX_TIMEOUT_MS + 1000L)
    runCurrent()
    assertFalse(preferences.locatorBoostedByActivity)

    // First probe after the initial delay; it fails
    advanceTimeBy(INITIAL_PROBE_DELAY_MS)
    runCurrent()
    assertTrue(preferences.locatorBoostedByActivity)
    advanceTimeBy(PROBE_TIMEOUT_MS + 1000L)
    runCurrent()
    assertFalse(preferences.locatorBoostedByActivity)

    // The next probe waits twice as long
    advanceTimeBy(INITIAL_PROBE_DELAY_MS + 1000L)
    runCurrent()
    assertFalse(preferences.locatorBoostedByActivity)
    advanceTimeBy(INITIAL_PROBE_DELAY_MS)
    runCurrent()
    assertTrue(preferences.locatorBoostedByActivity)

    // Walked outside: this probe gets a fix, and the boost stays on
    controller.onGnssFixChanged(true)
    advanceTimeBy(60 * 60_000L)
    runCurrent()
    assertTrue(preferences.locatorBoostedByActivity)
  }

  @Test
  fun `probes keep going at the maximum delay`() = runTest {
    val controller = ActivityMonitoringModeController(preferences, backgroundScope)
    controller.onActivityChange(DetectedActivityChange.ON_FOOT)
    advanceTimeBy(60 * 60_000L)
    runCurrent()
    assertFalse(preferences.locatorBoostedByActivity)

    // Somewhere within the next maximum delay (plus a probe's timeout) a probe boosts again
    var probed = false
    repeat(((MAX_PROBE_DELAY_MS + PROBE_TIMEOUT_MS) / 1000L).toInt()) {
      advanceTimeBy(1000L)
      runCurrent()
      probed = probed || preferences.locatorBoostedByActivity
    }
    assertTrue(probed)
  }

  @Test
  fun `a fix from another app's GNSS use resumes a suspended boost at once`() = runTest {
    val controller = ActivityMonitoringModeController(preferences, backgroundScope)
    controller.onActivityChange(DetectedActivityChange.ON_FOOT)
    advanceTimeBy(FIRST_FIX_TIMEOUT_MS + 1000L)
    runCurrent()
    assertFalse(preferences.locatorBoostedByActivity)

    controller.onGnssFixChanged(true)
    runCurrent()
    assertTrue(preferences.locatorBoostedByActivity)
  }

  @Test
  fun `still ends the suspension, so the next walk boosts afresh`() = runTest {
    val controller = ActivityMonitoringModeController(preferences, backgroundScope)
    controller.onActivityChange(DetectedActivityChange.ON_FOOT)
    advanceTimeBy(FIRST_FIX_TIMEOUT_MS + 1000L)
    runCurrent()

    controller.onActivityChange(DetectedActivityChange.STILL)
    // No probe while still
    advanceTimeBy(MAX_PROBE_DELAY_MS * 2)
    runCurrent()
    assertFalse(preferences.locatorBoostedByActivity)

    controller.onActivityChange(DetectedActivityChange.ON_FOOT)
    runCurrent()
    assertTrue(preferences.locatorBoostedByActivity)
  }

  @Test
  fun `the driving boost is never suspended for want of a fix`() = runTest {
    preferences.boostLocatorWhileDriving = true
    val controller = ActivityMonitoringModeController(preferences, backgroundScope)
    controller.onActivityChange(DetectedActivityChange.IN_VEHICLE)
    advanceTimeBy(60 * 60_000L)
    runCurrent()
    assertTrue(preferences.locatorBoostedByDriving)
  }

  @Test
  fun `driving while suspended on foot boosts for driving and ends the suspension`() = runTest {
    preferences.boostLocatorWhileDriving = true
    val controller = ActivityMonitoringModeController(preferences, backgroundScope)
    controller.onActivityChange(DetectedActivityChange.ON_FOOT)
    advanceTimeBy(FIRST_FIX_TIMEOUT_MS + 1000L)
    runCurrent()

    controller.onActivityChange(DetectedActivityChange.IN_VEHICLE)
    runCurrent()
    assertTrue(preferences.locatorBoostedByDriving)
    advanceTimeBy(MAX_PROBE_DELAY_MS * 2)
    runCurrent()
    assertTrue(preferences.locatorBoostedByDriving)
    assertFalse(preferences.locatorBoostedByActivity)
  }

  @Test
  fun `driving detected from speed boosts at once despite the entry delay`() = runTest {
    preferences.activityEntryDelaySeconds = ENTRY_DELAY_SECONDS
    preferences.boostLocatorWhileDriving = true
    val controller = ActivityMonitoringModeController(preferences, backgroundScope)

    controller.onVehicleSpeedDetected()
    runCurrent()
    assertTrue(preferences.locatorBoostedByDriving)
  }

  @Test
  fun `driving from Activity Recognition still waits for the entry delay`() = runTest {
    preferences.activityEntryDelaySeconds = ENTRY_DELAY_SECONDS
    preferences.boostLocatorWhileDriving = true
    val controller = ActivityMonitoringModeController(preferences, backgroundScope)

    controller.onActivityChange(DetectedActivityChange.IN_VEHICLE)
    runCurrent()
    assertFalse(preferences.locatorBoostedByDriving)
    advanceTimeBy(ENTRY_DELAY_SECONDS * 1000L + 1000L)
    runCurrent()
    assertTrue(preferences.locatorBoostedByDriving)
  }

  @Test
  fun `speed detection during a pending entry delay boosts at once`() = runTest {
    preferences.activityEntryDelaySeconds = ENTRY_DELAY_SECONDS
    preferences.boostLocatorWhileDriving = true
    val controller = ActivityMonitoringModeController(preferences, backgroundScope)

    controller.onActivityChange(DetectedActivityChange.IN_VEHICLE)
    advanceTimeBy(5_000L)
    controller.onVehicleSpeedDetected()
    runCurrent()
    assertTrue(preferences.locatorBoostedByDriving)
  }

  @Test
  fun `speed detection respects a manual monitoring override`() = runTest {
    preferences.boostLocatorWhileDriving = true
    val controller = ActivityMonitoringModeController(preferences, backgroundScope)
    controller.onMonitoringModeChangedExternally(MonitoringMode.Significant)

    controller.onVehicleSpeedDetected()
    runCurrent()
    assertFalse(preferences.locatorBoostedByDriving)
  }

  @Test
  fun `detected activity maps to the OwnTracks motionactivities vocabulary`() {
    assertEquals(listOf("walking"), DetectedActivityChange.ON_FOOT.toMotionActivities())
    assertEquals(listOf("automotive"), DetectedActivityChange.IN_VEHICLE.toMotionActivities())
    assertEquals(listOf("stationary"), DetectedActivityChange.STILL.toMotionActivities())
  }

  companion object {
    private const val REVERT_DELAY_SECONDS = 180
    private const val ENTRY_DELAY_SECONDS = 30
    private const val BASE_INTERVAL = 60
    private const val BASE_DISPLACEMENT = 500
    private val FIRST_FIX_TIMEOUT_MS =
        ActivityMonitoringModeController.FIRST_FIX_TIMEOUT.inWholeMilliseconds
    private val FIX_LOST_TIMEOUT_MS =
        ActivityMonitoringModeController.FIX_LOST_TIMEOUT.inWholeMilliseconds
    private val PROBE_TIMEOUT_MS =
        ActivityMonitoringModeController.PROBE_TIMEOUT.inWholeMilliseconds
    private val INITIAL_PROBE_DELAY_MS =
        ActivityMonitoringModeController.INITIAL_PROBE_DELAY.inWholeMilliseconds
    private val MAX_PROBE_DELAY_MS =
        ActivityMonitoringModeController.MAX_PROBE_DELAY.inWholeMilliseconds
  }
}
