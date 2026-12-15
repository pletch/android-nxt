package org.owntracks.android.ui.map

import android.content.Context
import android.location.Location
import android.os.Looper
import androidx.annotation.RequiresPermission
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationAvailability
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import java.time.Duration
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import org.owntracks.android.gms.location.toGMSLocationRequest
import org.owntracks.android.location.LocationRequest
import org.owntracks.android.location.LocatorPriority
import timber.log.Timber

@RequiresPermission(
    anyOf =
        ["android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION"],
)
fun locationCallbackFlow(client: FusedLocationProviderClient): Flow<Location> = callbackFlow {
  // Seed with whatever fix the device already has: requestLocationUpdates only emits once a new
  // fix arrives, which can be several seconds out, so without this a fresh subscription (e.g.
  // opening the map) reports no location at all in the meantime, even though the device already
  // has a perfectly good last-known one.
  client.lastLocation
      .addOnSuccessListener { location -> location?.let { trySend(it) } }
      .addOnFailureListener { e -> Timber.w(e, "locationCallbackFlow getLastLocation failed") }
  val callback =
      object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
          result.lastLocation?.let { trySend(it) }
        }

        override fun onLocationAvailability(availability: LocationAvailability) {
          Timber.d("locationCallbackFlow availability: $availability")
        }
      }
  client
      .requestLocationUpdates(
          // High accuracy for the on-screen "blue dot": since Android 16 QPR1, balanced power no
          // longer uses GNSS, so the dot would only have wifi and cell positions, which can be
          // hundreds of metres out while driving. This keeps GNSS on while the map is open, but the
          // request is released when the map isn't visible, so background tracking is unaffected.
          LocationRequest(
                  smallestDisplacement = 5f,
                  priority = LocatorPriority.HighAccuracy,
                  interval = Duration.ofSeconds(5),
                  waitForAccurateLocation = false,
              )
              .toGMSLocationRequest(),
          callback,
          Looper.getMainLooper(),
      )
      .addOnFailureListener { e ->
        Timber.e(e, "locationCallbackFlow requestLocationUpdates failed")
      }
  awaitClose {
    Timber.d("locationCallbackFlow removing location updates")
    client.removeLocationUpdates(callback)
  }
}

@RequiresPermission(
    anyOf =
        ["android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION"],
)
fun locationCallbackFlow(context: Context): Flow<Location> =
    locationCallbackFlow(LocationServices.getFusedLocationProviderClient(context))
