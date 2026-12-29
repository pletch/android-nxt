package org.owntracks.android.services

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.os.PowerManager
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber

/** The phone's cumulative step count, read only while [start]ed. */
interface StepSource {
  /** Whether the device has a step counter at all. */
  val available: Boolean

  /** The latest cumulative step count reported since [start], or null if none has arrived yet. */
  val total: Long?

  fun start()

  fun stop()
}

/**
 * Detects walking (or running) from the step counter, as a backup for Activity Recognition, which
 * on some phones goes silent for days until it is registered again or the phone is rebooted. The
 * step counter runs on the low-power sensor hub, not in Play Services, so it keeps working when AR
 * doesn't.
 *
 * Nothing runs until the significant-motion sensor (a one-shot wake-up sensor, so it fires even in
 * Doze) reports that the phone has started moving; see [onMotion]. Then it counts steps for
 * [CHECK_WINDOW], keeping the CPU awake for that long, and reports walking if the count reaches
 * walking pace ([WALKING_STEPS_PER_CHECK]). A vehicle's motion gives no steps, so it isn't mistaken
 * for walking.
 *
 * Once it has reported walking it keeps counting, and reports a stop when the steps over the last
 * [STOP_WINDOW] fall below [STOPPED_STEPS_PER_WINDOW]. It also gives up the walk when the on-foot
 * boost isn't (or is no longer) on, e.g. Activity Recognition took over, a drive overrode it, or it
 * was suspended for want of a GNSS fix, since there's then nothing left for it to end.
 *
 * Not thread-safe: call it from the scope's thread.
 *
 * @param isBoosted whether any activity/driving locator boost is on right now
 * @param isOnFootBoosted whether the on-foot boost is on right now
 * @param keepAwake keeps the CPU awake for the given time (replacing any earlier time), or with
 *   null lets it sleep again. Coroutine delays don't count time the CPU spends asleep, so without
 *   this a check or a stop could be held up for minutes with the screen off.
 * @param onWalking walking detected: apply the on-foot boost as Activity Recognition would
 * @param onStopped the walk this reported has ended
 */
class StepWalkingBackup(
    private val scope: CoroutineScope,
    private val steps: StepSource,
    private val isBoosted: () -> Boolean,
    private val isOnFootBoosted: () -> Boolean,
    private val keepAwake: (Duration?) -> Unit,
    private val onWalking: () -> Unit,
    private val onStopped: () -> Unit,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
  private var job: Job? = null
  private var lastCheckMark: TimeMark? = null

  /** The phone has started moving: check whether it's walking, unless already boosted or busy. */
  fun onMotion() {
    if (job?.isActive == true) return
    if (isBoosted()) {
      Timber.d("Motion detected but the locator is already boosted; no step check needed")
      return
    }
    val last = lastCheckMark
    if (last != null && last.elapsedNow() < MIN_TIME_BETWEEN_CHECKS) {
      Timber.d("Motion detected but a step check ran recently; skipping")
      return
    }
    if (!steps.available) {
      Timber.d("Motion detected but there is no step counter")
      return
    }
    lastCheckMark = timeSource.markNow()
    job = scope.launch { checkThenFollowWalk() }
  }

  fun stop() {
    job?.cancel()
    job = null
    steps.stop()
    keepAwake(null)
  }

  private suspend fun checkThenFollowWalk() {
    steps.start()
    try {
      keepAwake(CHECK_WINDOW + AWAKE_MARGIN)
      // Give the counter a moment to report its current total, as a baseline.
      delay(BASELINE_WAIT)
      val baseline = steps.total
      delay(CHECK_WINDOW - BASELINE_WAIT)
      val stepsTaken = stepsSince(baseline)
      Timber.i(
          "Step check: $stepsTaken steps in ${CHECK_WINDOW - BASELINE_WAIT}" +
              if (baseline == null) " (the step counter reported nothing)" else "",
      )
      if (stepsTaken < WALKING_STEPS_PER_CHECK || isBoosted()) return

      Timber.i("Steps indicate walking; applying the on-foot boost (step-counter backup)")
      onWalking()
      followWalk()
    } finally {
      steps.stop()
      keepAwake(null)
    }
  }

  /**
   * Reports the end of the walk once the steps stop, or gives up if the on-foot boost is off. Keeps
   * the CPU awake meanwhile, a poll at a time, so the end of a walk isn't missed while the screen
   * is off. This lasts only as long as the boost, which already runs the GNSS receiver.
   */
  private suspend fun followWalk() {
    // The controller may hold the boost back for its entry dwell, so allow it a moment first.
    keepAwake(BOOST_GRACE + AWAKE_MARGIN)
    delay(BOOST_GRACE)
    // Step totals at each poll over the last STOP_WINDOW, oldest first.
    val recent = ArrayDeque<Long?>()
    while (true) {
      if (!isOnFootBoosted()) {
        Timber.d("On-foot boost is off; the step-counter backup stops following the walk")
        return
      }
      recent.addLast(steps.total)
      if (recent.size > STOP_WINDOW_POLLS) recent.removeFirst()
      if (recent.size > STOP_WINDOW_POLLS - 1) {
        val stepsInWindow = stepsBetween(recent.first(), recent.last())
        if (stepsInWindow < STOPPED_STEPS_PER_WINDOW) {
          Timber.i("Steps stopped ($stepsInWindow in $STOP_WINDOW); ending the on-foot boost")
          onStopped()
          return
        }
      }
      keepAwake(POLL_INTERVAL + AWAKE_MARGIN)
      delay(POLL_INTERVAL)
    }
  }

  private fun stepsSince(baseline: Long?): Long = stepsBetween(baseline, steps.total)

  private fun stepsBetween(from: Long?, to: Long?): Long =
      if (from == null || to == null) 0 else (to - from).coerceAtLeast(0)

  companion object {
    val CHECK_WINDOW: Duration = 35.seconds
    val BASELINE_WAIT: Duration = 5.seconds

    /** About one step a second over the 30 s counted; walking is nearer two a second. */
    const val WALKING_STEPS_PER_CHECK = 30

    val MIN_TIME_BETWEEN_CHECKS: Duration = 2.minutes
    val BOOST_GRACE: Duration = 30.seconds
    val POLL_INTERVAL: Duration = 20.seconds
    val STOP_WINDOW: Duration = 60.seconds
    private val STOP_WINDOW_POLLS = (STOP_WINDOW / POLL_INTERVAL).toInt() + 1
    const val STOPPED_STEPS_PER_WINDOW = 10
    private val AWAKE_MARGIN: Duration = 10.seconds
  }
}

/** [StepSource] backed by the platform step counter. */
class AndroidStepSource(context: Context) : StepSource {
  private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
  private val sensor: Sensor? by lazy { sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) }
  private var listening = false

  override val available: Boolean
    get() = sensor != null

  override var total: Long? = null
    private set

  private val listener =
      object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
          total = event.values[0].toLong()
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
      }

  override fun start() {
    val sensor = sensor ?: return
    if (listening) return
    total = null
    listening = sensorManager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL)
    if (!listening) Timber.w("Couldn't register for step counter updates")
  }

  override fun stop() {
    if (!listening) return
    sensorManager.unregisterListener(listener)
    listening = false
  }
}

/**
 * Re-arming significant-motion trigger, which calls [onMotion] each time the phone starts moving.
 */
class SignificantMotionTrigger(context: Context, private val onMotion: () -> Unit) {
  private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
  private val sensor: Sensor? by lazy {
    sensorManager.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)
  }
  private var armed = false

  private val listener =
      object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {
          armed = false
          // One-shot: re-arm first, so motion during the check isn't missed later.
          arm()
          onMotion()
        }
      }

  fun arm() {
    val sensor = sensor ?: return
    if (armed) return
    armed = sensorManager.requestTriggerSensor(listener, sensor)
    if (!armed) Timber.w("Couldn't arm the significant-motion trigger for the step-counter backup")
  }

  fun disarm() {
    val sensor = sensor ?: return
    sensorManager.cancelTriggerSensor(listener, sensor)
    armed = false
  }
}

/**
 * A `keepAwake` for [StepWalkingBackup]: one non-reference-counted partial wake lock, so each call
 * replaces the previous timeout rather than stacking, and null releases it.
 */
fun PowerManager.stepBackupKeepAwake(): (Duration?) -> Unit {
  val wakeLock =
      newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "owntracks:stepWalkingBackup").apply {
        setReferenceCounted(false)
      }
  return { duration ->
    if (duration == null) {
      if (wakeLock.isHeld) wakeLock.release()
    } else {
      wakeLock.acquire(duration.inWholeMilliseconds)
    }
  }
}
