@file:OptIn(ExperimentalTime::class)

package org.owntracks.android.model

import java.util.concurrent.CopyOnWriteArraySet
import kotlin.time.ExperimentalTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.owntracks.android.geocoding.GeocoderProvider
import org.owntracks.android.location.LatLng
import org.owntracks.android.location.toLatLng
import org.owntracks.android.model.messages.MessageCard
import org.owntracks.android.model.messages.MessageLocation
import org.owntracks.android.model.messages.MessageTransition
import timber.log.Timber

/**
 * A contact, as the app last heard of it. Its properties change as messages arrive: follow them
 * with [addChangeListener].
 */
class Contact(id: String) {
  /** The properties of a contact that change, as told to its [ChangeListener]s. */
  enum class Property {
    DISPLAY_NAME,
    LAT_LNG,
    LOCATION_TIMESTAMP,
    CREATED_AT_TIMESTAMP,
    FACE,
    LOCATION_ACCURACY,
    ALTITUDE,
    VELOCITY,
    MOTION_ACTIVITIES,
    BATTERY,
    GEOCODED_LOCATION,
    INREGIONS,
    IN_REGIONS_DISPLAY,
    TRACKER_ID,
  }

  /** Told when one of [contact]'s properties has changed. Called on the thread that changed it. */
  fun interface ChangeListener {
    fun onChanged(contact: Contact, property: Property)
  }

  private val changeListeners = CopyOnWriteArraySet<ChangeListener>()

  fun addChangeListener(listener: ChangeListener) {
    changeListeners.add(listener)
  }

  fun removeChangeListener(listener: ChangeListener) {
    changeListeners.remove(listener)
  }

  private fun changed(property: Property) {
    changeListeners.forEach { it.onChanged(this, property) }
  }

  val id: String = id.ifEmpty { "NOID" }

  val displayName: String
    get() = name?.ifEmpty { trackerId } ?: trackerId

  /** The name on the contact's card, if they've sent one. */
  var name: String? = null
    private set(value) {
      field = value
      changed(Property.DISPLAY_NAME)
    }

  var latLng: LatLng? = null
    private set(value) {
      field = value
      changed(Property.LAT_LNG)
    }

  var locationTimestamp: Long = 0
    private set(value) {
      field = value
      changed(Property.LOCATION_TIMESTAMP)
    }

  // When the message was created/sent by the contact (epoch seconds), vs locationTimestamp which is
  // when the fix was measured. These differ when a device re-sends a stale fix (e.g. a periodic
  // ping while stationary).
  var createdAtTimestamp: Long = 0
    private set(value) {
      field = value
      changed(Property.CREATED_AT_TIMESTAMP)
    }

  var face: String? = null
    private set(value) {
      field = value
      changed(Property.FACE)
    }

  fun setMessageCard(messageCard: MessageCard) {
    name = messageCard.name
    face = messageCard.face
  }

  fun setLocationFromMessageLocation(messageLocation: MessageLocation): Boolean {
    if (locationTimestamp > messageLocation.timestamp) return false
    Timber.v("update contact:$id, tst:${messageLocation.timestamp}", id, messageLocation.timestamp)
    locationTimestamp = messageLocation.timestamp
    createdAtTimestamp = messageLocation.createdAt.epochSeconds
    if (latLng != messageLocation.toLatLng()) {
      Timber.v("Contact ${this.id} has moved to $latLng")
      latLng = messageLocation.toLatLng()
    }
    trackerId = messageLocation.trackerId?.take(2) ?: messageLocation.topic.takeLast(2)
    locationAccuracy = messageLocation.accuracy
    altitude = messageLocation.altitude
    velocity = messageLocation.velocity
    battery = messageLocation.battery
    motionActivities = messageLocation.motionActivities
    inregions = messageLocation.inregions ?: emptyList()
    return true
  }

  fun setLocationFromMessageTransition(messageLocation: MessageTransition): Boolean {
    if (locationTimestamp > messageLocation.timestamp) return false
    locationTimestamp = messageLocation.timestamp
    if (latLng != messageLocation.toLatLng()) {
      Timber.v("Contact ${this.id} has moved to $latLng")
      latLng = messageLocation.toLatLng()
    }
    locationAccuracy = messageLocation.accuracy
    return true
  }

  var locationAccuracy: Int = 0
    private set(value) {
      field = value
      changed(Property.LOCATION_ACCURACY)
    }

  var altitude: Int = 0
    private set(value) {
      field = value
      changed(Property.ALTITUDE)
    }

  var velocity: Int = 0
    private set(value) {
      field = value
      changed(Property.VELOCITY)
    }

  // The contact's reported motionactivities (OwnTracks field), preferred over velocity for the
  // activity badge when present.
  var motionActivities: List<String>? = null
    private set(value) {
      field = value
      changed(Property.MOTION_ACTIVITIES)
    }

  var battery: Int? = null
    private set(value) {
      field = value
      changed(Property.BATTERY)
    }

  var geocodedLocation: String? = null
    private set(value) {
      field = value
      changed(Property.GEOCODED_LOCATION)
    }

  var inregions: List<String> = emptyList()
    private set(value) {
      field = value
      changed(Property.INREGIONS)
      changed(Property.IN_REGIONS_DISPLAY)
    }

  /** Comma-separated region names the contact is currently in, or null if not in any. */
  val inRegionsDisplay: String?
    get() = inregions.takeIf { it.isNotEmpty() }?.joinToString(", ")

  var trackerId: String = id.takeLast(2)
    private set(value) {
      field = value
      changed(Property.TRACKER_ID)
      changed(Property.DISPLAY_NAME)
    }

  fun geocodeLocation(geocoderProvider: GeocoderProvider, scope: CoroutineScope) {
    latLng?.let { scope.launch { geocode(geocoderProvider) } }
  }

  /** Resolves [latLng] into [geocodedLocation], if there's a location to resolve. */
  suspend fun geocode(geocoderProvider: GeocoderProvider) {
    latLng?.let { geocodedLocation = geocoderProvider.resolve(it) }
  }

  override fun toString(): String {
    return "Contact $id ($name)"
  }
}
