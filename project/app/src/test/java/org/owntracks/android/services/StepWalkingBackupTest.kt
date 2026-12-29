package org.owntracks.android.services

import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StepWalkingBackupTest {
  private class FakeSteps : StepSource {
    override var available = true
    var started = false
    var count = 1000L
    // Whether the counter reports anything at all (a silent sensor hub reports nothing).
    var reporting = true

    override val total: Long?
      get() = if (started && reporting) count else null

    override fun start() {
      started = true
    }

    override fun stop() {
      started = false
    }
  }

  private val steps = FakeSteps()
  private var onFootBoosted = false
  private var drivingBoosted = false
  private var walkingReports = 0
  private var stopReports = 0
  private var awakeFor: Duration? = null

  private fun TestScope.backup() =
      StepWalkingBackup(
          backgroundScope,
          steps,
          isBoosted = { onFootBoosted || drivingBoosted },
          isOnFootBoosted = { onFootBoosted },
          keepAwake = { awakeFor = it },
          onWalking = {
            walkingReports++
            onFootBoosted = true
          },
          onStopped = {
            stopReports++
            onFootBoosted = false
          },
          timeSource = testScheduler.timeSource,
      )

  /** Takes [stepsPerSecond] steps a second for [duration], in one-second ticks. */
  private fun TestScope.walk(duration: Duration, stepsPerSecond: Int) {
    repeat(duration.inWholeSeconds.toInt()) {
      steps.count += stepsPerSecond
      advanceTimeBy(1.seconds)
    }
    runCurrent()
  }

  @Test
  fun `walking pace after motion applies the boost`() = runTest {
    backup().onMotion()
    runCurrent()
    walk(StepWalkingBackup.CHECK_WINDOW, 2)
    assertEquals(1, walkingReports)
  }

  @Test
  fun `motion without steps, as in a car, is not walking`() = runTest {
    backup().onMotion()
    runCurrent()
    walk(StepWalkingBackup.CHECK_WINDOW, 0)
    assertEquals(0, walkingReports)
    assertFalse(steps.started)
    assertNull(awakeFor)
  }

  @Test
  fun `a few steps around the room are not walking`() = runTest {
    backup().onMotion()
    runCurrent()
    walk(10.seconds, 1)
    walk(StepWalkingBackup.CHECK_WINDOW - 10.seconds, 0)
    assertEquals(0, walkingReports)
  }

  @Test
  fun `a silent step counter never reports walking`() = runTest {
    steps.reporting = false
    backup().onMotion()
    runCurrent()
    walk(StepWalkingBackup.CHECK_WINDOW, 2)
    assertEquals(0, walkingReports)
  }

  @Test
  fun `no check while already boosted`() = runTest {
    drivingBoosted = true
    backup().onMotion()
    runCurrent()
    assertFalse(steps.started)
  }

  @Test
  fun `no report if Activity Recognition boosted during the check`() = runTest {
    backup().onMotion()
    runCurrent()
    walk(10.seconds, 2)
    onFootBoosted = true // AR got there first
    walk(StepWalkingBackup.CHECK_WINDOW, 2)
    assertEquals(0, walkingReports)
  }

  @Test
  fun `checks are rate limited`() = runTest {
    val backup = backup()
    backup.onMotion()
    runCurrent()
    walk(StepWalkingBackup.CHECK_WINDOW, 0)
    backup.onMotion()
    runCurrent()
    assertFalse(steps.started)
    advanceTimeBy(StepWalkingBackup.MIN_TIME_BETWEEN_CHECKS)
    backup.onMotion()
    runCurrent()
    assertTrue(steps.started)
  }

  @Test
  fun `the walk ends once the steps stop, and not before`() = runTest {
    backup().onMotion()
    runCurrent()
    walk(StepWalkingBackup.CHECK_WINDOW, 2)
    walk(5.minutes, 2)
    assertEquals(0, stopReports)
    assertTrue(awakeFor != null)
    walk(2.minutes, 0)
    assertEquals(1, stopReports)
    assertFalse(steps.started)
    assertNull(awakeFor)
  }

  @Test
  fun `stops following when the on-foot boost goes off`() = runTest {
    backup().onMotion()
    runCurrent()
    walk(StepWalkingBackup.CHECK_WINDOW, 2)
    onFootBoosted = false // e.g. a drive overrode it, or no GNSS fix suspended it
    walk(2.minutes, 2)
    assertEquals(0, stopReports)
    assertFalse(steps.started)
    assertNull(awakeFor)
  }

  @Test
  fun `stop cancels the check and lets the CPU sleep`() = runTest {
    val backup = backup()
    backup.onMotion()
    runCurrent()
    walk(10.seconds, 2)
    backup.stop()
    walk(StepWalkingBackup.CHECK_WINDOW, 2)
    assertEquals(0, walkingReports)
    assertFalse(steps.started)
    assertNull(awakeFor)
  }

  @Test
  fun `no step counter means no check`() = runTest {
    steps.available = false
    backup().onMotion()
    runCurrent()
    assertFalse(steps.started)
  }
}
