package org.owntracks.android.location

import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ActivityUpdatesWatchdogTest {
  private val deliveries = MutableStateFlow(0L)
  private var reRegistrations = 0

  private var now = 0L

  private fun TestScope.watchdog() =
      ActivityUpdatesWatchdog(backgroundScope, deliveries, { reRegistrations++ }, { now })

  @Test
  fun `a delivery within the wait means no re-registration`() = runTest {
    watchdog().start(deliveries.value)
    advanceTimeBy(ActivityUpdatesWatchdog.INITIAL_WAIT - 1.seconds)
    deliveries.value++
    advanceTimeBy(24.hours)
    assertEquals(0, reRegistrations)
  }

  @Test
  fun `a delivery that arrived before the watchdog started counts`() = runTest {
    val before = deliveries.value
    deliveries.value++
    watchdog().start(before)
    advanceTimeBy(24.hours)
    assertEquals(0, reRegistrations)
  }

  @Test
  fun `silence re-registers with a growing wait until something is delivered`() = runTest {
    watchdog().start(deliveries.value)
    advanceTimeBy(ActivityUpdatesWatchdog.INITIAL_WAIT + 1.seconds)
    assertEquals(1, reRegistrations)
    // The second wait is twice as long as the first
    advanceTimeBy(ActivityUpdatesWatchdog.INITIAL_WAIT)
    assertEquals(1, reRegistrations)
    advanceTimeBy(ActivityUpdatesWatchdog.INITIAL_WAIT)
    assertEquals(2, reRegistrations)

    deliveries.value++
    advanceTimeBy(24.hours)
    assertEquals(2, reRegistrations)
  }

  @Test
  fun `the wait is capped so retries continue`() = runTest {
    watchdog().start(deliveries.value)
    advanceTimeBy(24.hours)
    val afterOneDay = reRegistrations
    advanceTimeBy(ActivityUpdatesWatchdog.MAX_WAIT)
    assertEquals(afterOneDay + 1, reRegistrations)
  }

  @Test
  fun `starting again while waiting does not reset the wait`() = runTest {
    val watchdog = watchdog()
    watchdog.start(deliveries.value)
    advanceTimeBy(ActivityUpdatesWatchdog.INITIAL_WAIT - 1.seconds)
    watchdog.start(deliveries.value)
    advanceTimeBy(2.seconds)
    assertEquals(1, reRegistrations)
  }

  @Test
  fun `stopping prevents re-registration`() = runTest {
    val watchdog = watchdog()
    watchdog.start(deliveries.value)
    runCurrent()
    watchdog.stop()
    advanceTimeBy(24.hours)
    assertEquals(0, reRegistrations)
  }

  @Test
  fun `a missed activity with no delivery during the grace period re-registers`() = runTest {
    watchdog().onActivityMissed("Driving")
    advanceTimeBy(ActivityUpdatesWatchdog.MISSED_ACTIVITY_GRACE - 1.seconds)
    assertEquals(0, reRegistrations)
    advanceTimeBy(2.seconds)
    assertEquals(1, reRegistrations)
  }

  @Test
  fun `a missed activity that AR then reports does not re-register`() = runTest {
    watchdog().onActivityMissed("Driving")
    advanceTimeBy(ActivityUpdatesWatchdog.MISSED_ACTIVITY_GRACE - 1.seconds)
    deliveries.value++
    advanceTimeBy(24.hours)
    assertEquals(0, reRegistrations)
  }

  @Test
  fun `missed activities re-register at most once per cooldown`() = runTest {
    val watchdog = watchdog()
    watchdog.onActivityMissed("Driving")
    advanceTimeBy(ActivityUpdatesWatchdog.MISSED_ACTIVITY_GRACE + 1.seconds)
    assertEquals(1, reRegistrations)
    // Another drive soon after, still silent: within the cooldown, so nothing.
    watchdog.onActivityMissed("Driving")
    advanceTimeBy(ActivityUpdatesWatchdog.MISSED_ACTIVITY_GRACE + 1.seconds)
    assertEquals(1, reRegistrations)
    // After the cooldown, a missed drive re-registers again.
    advanceTimeBy(ActivityUpdatesWatchdog.MISSED_ACTIVITY_COOLDOWN)
    watchdog.onActivityMissed("Driving")
    advanceTimeBy(ActivityUpdatesWatchdog.MISSED_ACTIVITY_GRACE + 1.seconds)
    assertEquals(2, reRegistrations)
  }

  @Test
  fun `stopping cancels a pending missed-activity re-registration`() = runTest {
    val watchdog = watchdog()
    watchdog.onActivityMissed("Driving")
    runCurrent()
    watchdog.stop()
    advanceTimeBy(24.hours)
    assertEquals(0, reRegistrations)
  }

  @Test
  fun `still before the registration is a day old does not re-register`() = runTest {
    val watchdog = watchdog()
    watchdog.start(deliveries.value)
    deliveries.value++
    runCurrent()
    now += (ActivityUpdatesWatchdog.PROACTIVE_INTERVAL - 1.hours).inWholeMilliseconds
    watchdog.onDeviceStill()
    assertEquals(0, reRegistrations)
  }

  @Test
  fun `still once the registration is a day old re-registers, once`() = runTest {
    val watchdog = watchdog()
    watchdog.start(deliveries.value)
    deliveries.value++
    runCurrent()
    now += ActivityUpdatesWatchdog.PROACTIVE_INTERVAL.inWholeMilliseconds
    watchdog.onDeviceStill()
    assertEquals(1, reRegistrations)
    // Another idle entry before the new registration is confirmed
    watchdog.onDeviceStill()
    assertEquals(1, reRegistrations)
    // The new registration is confirmed, and a day later it's renewed again
    watchdog.start(deliveries.value)
    deliveries.value++
    runCurrent()
    now += ActivityUpdatesWatchdog.PROACTIVE_INTERVAL.inWholeMilliseconds
    watchdog.onDeviceStill()
    assertEquals(2, reRegistrations)
  }

  @Test
  fun `still with no registration yet does nothing`() = runTest {
    now += 48.hours.inWholeMilliseconds
    watchdog().onDeviceStill()
    assertEquals(0, reRegistrations)
  }

  @Test
  fun `still while waiting on a missed activity leaves that check to it`() = runTest {
    val watchdog = watchdog()
    watchdog.start(deliveries.value)
    deliveries.value++
    runCurrent()
    watchdog.onActivityMissed("Walking")
    now += ActivityUpdatesWatchdog.PROACTIVE_INTERVAL.inWholeMilliseconds
    watchdog.onDeviceStill()
    assertEquals(0, reRegistrations)
  }
}
