package org.owntracks.android.services.worker

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkRequest
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import org.owntracks.android.preferences.Preferences
import timber.log.Timber

@Singleton
class Scheduler
@Inject
constructor(
    private val preferences: Preferences,
    @param:ApplicationContext private val context: Context,
) : Preferences.OnPreferenceChangeListener {
  init {
    preferences.registerOnPreferenceChangedListener(this)
  }

  private val anyNetworkConstraint =
      Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
  private val workManager = WorkManager.getInstance(context)

  /**
   * Used by the background service to periodically ping a location.
   *
   * Called on every actionless start of the background service — including each time the map is
   * opened — so it must be idempotent. A [PeriodicWorkRequest] runs its first iteration as soon as
   * it is enqueued, so cancel-then-enqueue published a spurious PING on every call *and* restarted
   * the interval from zero, meaning the scheduled ping never fired on its own for anyone who opened
   * the app more often than [Preferences.ping] minutes. Enqueued as unique work with KEEP: an
   * existing schedule is left running untouched.
   *
   * [replaceExisting] is for the one caller that genuinely needs to re-arm — a changed ping
   * interval — where the running schedule is stale by definition.
   */
  fun scheduleLocationPing(replaceExisting: Boolean = false) {
    val pingWorkRequest: PeriodicWorkRequest =
        PeriodicWorkRequest.Builder(
                SendLocationPingWorker::class.java,
                preferences.ping.toLong(),
                TimeUnit.MINUTES,
            )
            .addTag(PERIODIC_TASK_SEND_LOCATION_PING)
            .setConstraints(anyNetworkConstraint)
            .build()
    Timber.d(
        "WorkManager queue task $PERIODIC_TASK_SEND_LOCATION_PING as ${pingWorkRequest.id} " +
            "with interval ${preferences.ping} minutes (replaceExisting=$replaceExisting)",
    )
    workManager.enqueueUniquePeriodicWork(
        PERIODIC_TASK_SEND_LOCATION_PING,
        if (replaceExisting) ExistingPeriodicWorkPolicy.UPDATE else ExistingPeriodicWorkPolicy.KEEP,
        pingWorkRequest,
    )
  }

  /**
   * Delivers an activity change that could not be delivered by starting the background service,
   * because Android refused the foreground service start (see [ServiceStarter]).
   *
   * Enqueued as unique work with [ExistingWorkPolicy.APPEND_OR_REPLACE] so that a run of deferred
   * changes is delivered in the order it was detected — the order is the meaning, since the last
   * change is the current activity. APPEND_OR_REPLACE rather than APPEND so that a previously
   * failed or cancelled delivery cannot block every subsequent one.
   */
  fun scheduleActivityChange(ordinals: IntArray) {
    OneTimeWorkRequest.Builder(ActivityChangeWorker::class.java)
        .addTag(ONETIME_TASK_ACTIVITY_CHANGE)
        .setInputData(
            Data.Builder()
                .putIntArray(ActivityChangeWorker.INPUT_ACTIVITY_CHANGE_ORDINALS, ordinals)
                .build(),
        )
        .build()
        .run {
          workManager.enqueueUniqueWork(
              ONETIME_TASK_ACTIVITY_CHANGE,
              ExistingWorkPolicy.APPEND_OR_REPLACE,
              this,
          )
        }
    Timber.i("Scheduled $ONETIME_TASK_ACTIVITY_CHANGE to deliver ${ordinals.size} change(s)")
  }

  /**
   * Brings the background service up when a location wake-up could not start it directly, because
   * Android refused the foreground service start (see [ServiceStarter]).
   *
   * Enqueued as unique work with [ExistingWorkPolicy.KEEP]: wake-ups arrive on the location
   * interval, so a queued start that hasn't run yet already does everything a second one would.
   */
  fun scheduleServiceStart() {
    workManager.enqueueUniqueWork(
        ONETIME_TASK_START_SERVICE,
        ExistingWorkPolicy.KEEP,
        OneTimeWorkRequest.Builder(StartBackgroundServiceWorker::class.java)
            .addTag(ONETIME_TASK_START_SERVICE)
            .build(),
    )
    Timber.i("Scheduled $ONETIME_TASK_START_SERVICE to bring the background service up")
  }

  /** Cancels all WorkManager tasks. Called on app exit */
  fun cancelAllTasks() {
    cancelMqttTasks()
    workManager.cancelAllWorkByTag(PERIODIC_TASK_SEND_LOCATION_PING)
  }

  /**
   * Cancels the MQTT reconnect and connection watchdog tasks, leaving the location ping alone.
   * Called when the app leaves MQTT mode.
   */
  fun cancelMqttTasks() {
    Timber.d("Cancelling MQTT reconnect and connection watchdog tasks")
    workManager.cancelUniqueWork(ONETIME_TASK_MQTT_RECONNECT)
    workManager.cancelUniqueWork(PERIODIC_TASK_MQTT_CONNECTION_WATCHDOG)
    resetMqttReconnectBackoff()
  }

  /**
   * Starts the periodic check that the MQTT connection is still alive, reconnecting it if not.
   *
   * Every other trigger for a reconnect is reactive — a connectivity callback, a dropped
   * connection, a failed publish — so anything they collectively fail to notice is never noticed at
   * all. The most important such case is a connection that is dead but still believed to be up,
   * which produces no event of any kind.
   *
   * Enqueued with [ExistingPeriodicWorkPolicy.KEEP] so that repeatedly re-activating the endpoint
   * cannot keep pushing the next run into the future and starve the check entirely.
   *
   * The first run is delayed by a full interval. WorkManager otherwise runs a newly-enqueued
   * periodic job straight away, and the endpoint activation that enqueues it is by definition still
   * CONNECTING (or not yet configured), which the watchdog treats as unhealthy: it would tear down
   * the very connection attempt that scheduled it.
   */
  fun scheduleMqttConnectionWatchdog() {
    PeriodicWorkRequest.Builder(
            MQTTConnectionWatchdogWorker::class.java,
            CONNECTION_WATCHDOG_INTERVAL.inWholeMinutes,
            TimeUnit.MINUTES,
        )
        .addTag(PERIODIC_TASK_MQTT_CONNECTION_WATCHDOG)
        .setInitialDelay(CONNECTION_WATCHDOG_INTERVAL.inWholeMinutes, TimeUnit.MINUTES)
        .setConstraints(anyNetworkConstraint)
        .build()
        .run {
          workManager.enqueueUniquePeriodicWork(
              PERIODIC_TASK_MQTT_CONNECTION_WATCHDOG,
              ExistingPeriodicWorkPolicy.KEEP,
              this,
          )
        }
    Timber.i(
        "Scheduled $PERIODIC_TASK_MQTT_CONNECTION_WATCHDOG every $CONNECTION_WATCHDOG_INTERVAL",
    )
  }

  /** How many consecutive reconnect attempts have been scheduled without an intervening success. */
  private val reconnectAttempt = AtomicInteger(0)

  /**
   * Schedules an attempt to reconnect to the MQTT broker.
   *
   * Successive attempts back off exponentially, but never further apart than [RECONNECT_MAX_DELAY],
   * so a broker that has been unreachable for a long time is still retried promptly once it comes
   * back.
   *
   * The backoff is computed here rather than handed to WorkManager via [BackoffPolicy]: WorkManager
   * clamps its own backoff to [WorkRequest.MAX_BACKOFF_MILLIS], which is five hours, and a run of
   * failures reaches that in well under a day. Combined with Doze deferral on a device that isn't
   * exempt from battery optimisation, retries at that spacing are effectively unbounded and the app
   * never recovers on its own.
   *
   * [expedite] is for genuine *new* signals that the connection is wanted now — queued outbound
   * work, a wedged publish — as opposed to another turn of a run of failures. Such a request skips
   * the backoff delay entirely and, crucially, does not advance [reconnectAttempt]: counting it
   * would let a caller that nudges faster than the current delay push the passive retry further out
   * on every nudge, so "the queue wants a connection" would become "the queue prevents one". Never
   * expedite from a failure path.
   */
  fun scheduleMqttReconnect(expedite: Boolean = false) {
    val delay =
        if (expedite) Duration.ZERO
        else reconnectDelayForAttempt(reconnectAttempt.getAndIncrement())
    OneTimeWorkRequest.Builder(MQTTReconnectWorker::class.java)
        // Pause in case there's network turmoil
        .setInitialDelay(delay.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        .addTag(ONETIME_TASK_MQTT_RECONNECT)
        .setConstraints(anyNetworkConstraint)
        .build()
        .run {
          workManager.enqueueUniqueWork(
              ONETIME_TASK_MQTT_RECONNECT,
              ExistingWorkPolicy.REPLACE,
              this,
          )
        }
    // Logged at INFO: when this goes wrong the connection is dead for hours, and at DEBUG the
    // evidence has long since rolled out of the in-memory log buffer by the time anyone looks.
    Timber.i("Scheduled ONETIME_TASK_MQTT_RECONNECT job in $delay (expedite=$expedite)")
  }

  /**
   * Puts the reconnect backoff back to its shortest delay. Called when a connection is established,
   * so that the next disconnection is retried promptly rather than at whatever spacing the previous
   * run of failures had reached.
   */
  fun resetMqttReconnectBackoff() {
    reconnectAttempt.getAndSet(0).run {
      if (this > 0) Timber.d("Reset MQTT reconnect backoff after $this attempts")
    }
  }

  companion object {
    private const val PERIODIC_TASK_SEND_LOCATION_PING = "PERIODIC_TASK_SEND_LOCATION_PING"
    private const val ONETIME_TASK_MQTT_RECONNECT = "ONETIME_TASK_MQTT_RECONNECT"
    private const val ONETIME_TASK_ACTIVITY_CHANGE = "ONETIME_TASK_ACTIVITY_CHANGE"
    private const val ONETIME_TASK_START_SERVICE = "ONETIME_TASK_START_SERVICE"
    private const val PERIODIC_TASK_MQTT_CONNECTION_WATCHDOG =
        "PERIODIC_TASK_MQTT_CONNECTION_WATCHDOG"

    /**
     * How often to verify the connection. WorkManager will not run periodic work more frequently
     * than [PeriodicWorkRequest.MIN_PERIODIC_INTERVAL_MILLIS], which is fifteen minutes, so asking
     * for less would achieve nothing.
     */
    internal val CONNECTION_WATCHDOG_INTERVAL = 15.minutes

    /** Delay before the first reconnect attempt of a run. */
    internal val RECONNECT_INITIAL_DELAY = 10.seconds

    /** Ceiling on the gap between reconnect attempts, however long the failure has persisted. */
    internal val RECONNECT_MAX_DELAY = 10.minutes

    /**
     * Exponential backoff from [RECONNECT_INITIAL_DELAY], capped at [RECONNECT_MAX_DELAY].
     *
     * @param attempt zero-based count of attempts already scheduled in this run of failures
     */
    internal fun reconnectDelayForAttempt(attempt: Int): Duration {
      // Clamp the shift as well as the result: Int.shl only uses the low five bits of its operand,
      // so a large attempt count would otherwise wrap around to a small — or negative — multiplier.
      val doublings = attempt.coerceIn(0, MAX_BACKOFF_DOUBLINGS)
      return (RECONNECT_INITIAL_DELAY * (1 shl doublings)).coerceAtMost(RECONNECT_MAX_DELAY)
    }

    /**
     * Enough doublings to comfortably exceed [RECONNECT_MAX_DELAY] without overflowing the shift.
     */
    private const val MAX_BACKOFF_DOUBLINGS = 16
  }

  override fun onPreferenceChanged(properties: Set<String>) {
    if (properties.contains(Preferences::ping.name)) {
      scheduleLocationPing(replaceExisting = true)
    }
  }
}
