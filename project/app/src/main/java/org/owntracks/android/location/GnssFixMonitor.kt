package org.owntracks.android.location

import android.Manifest
import android.content.Context
import android.location.GnssStatus
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresPermission
import timber.log.Timber

/**
 * Reports whether the GNSS receiver currently has a satellite fix, from whichever app is running
 * it.
 *
 * This only listens: it never turns the receiver on, and costs nothing while nobody else is using
 * it. [onFixChanged] is called only when the answer changes, starting from "no fix". The receiver
 * stopping counts as losing the fix, so a stale "has fix" can't outlive the session it came from.
 */
class GnssFixMonitor(
    context: Context,
    private val looper: Looper,
    private val onFixChanged: (hasFix: Boolean) -> Unit,
) {
  private val locationManager =
      context.getSystemService(Context.LOCATION_SERVICE) as LocationManager?

  private var hasFix = false
  private var registered = false

  private val callback =
      object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
          update(hasFix(status))
        }

        override fun onStopped() {
          update(false)
        }
      }

  @Synchronized
  @RequiresPermission(Manifest.permission.ACCESS_FINE_LOCATION)
  fun start() {
    if (registered) return
    registered =
        try {
          locationManager?.registerGnssStatusCallback(callback, Handler(looper)) == true
        } catch (e: SecurityException) {
          Timber.w(e, "Can't watch GNSS status without fine location permission")
          false
        }
    Timber.d("GNSS fix monitor registered=$registered")
  }

  @Synchronized
  fun stop() {
    if (!registered) return
    locationManager?.unregisterGnssStatusCallback(callback)
    registered = false
    update(false)
  }

  @Synchronized
  private fun update(newHasFix: Boolean) {
    if (newHasFix == hasFix) return
    hasFix = newHasFix
    Timber.d("GNSS fix ${if (newHasFix) "acquired" else "lost"}")
    onFixChanged(newHasFix)
  }

  companion object {
    /** A 3D fix needs four satellites. */
    const val MIN_SATELLITES_FOR_FIX = 4

    fun hasFix(status: GnssStatus): Boolean =
        (0 until status.satelliteCount).count { status.usedInFix(it) } >= MIN_SATELLITES_FOR_FIX
  }
}
