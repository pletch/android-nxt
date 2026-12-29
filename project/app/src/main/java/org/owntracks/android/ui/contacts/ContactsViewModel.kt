package org.owntracks.android.ui.contacts

import android.net.Uri
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import javax.inject.Named
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.owntracks.android.data.repos.ContactsRepo
import org.owntracks.android.data.repos.ContactsRepoChange
import org.owntracks.android.geocoding.GeocoderProvider
import org.owntracks.android.model.Contact
import org.owntracks.android.model.isCurrentDeviceContact
import org.owntracks.android.model.messages.MessageCard
import org.owntracks.android.preferences.Preferences
import org.owntracks.android.services.MessageProcessor
import org.owntracks.android.support.ContactActivity
import org.owntracks.android.support.ContactFaceEncoder
import org.owntracks.android.support.ContactImageBindingAdapter
import org.owntracks.android.test.ThresholdIdlingResourceInterface
import timber.log.Timber

/** One row of the contacts list. */
data class ContactRow(
    val id: String,
    val displayName: String,
    /** The regions the contact is in, else their geocoded location, else null. */
    val location: String?,
    val locationTimestamp: Long,
    /** With [trackerId], what the contact's image is drawn from. */
    val face: String?,
    val trackerId: String,
    /** The name on the contact's card, if they've sent one. */
    val cardName: String? = null,
    /**
     * Whether this is the device the app is running on, seen through its own published locations.
     */
    val isCurrentDevice: Boolean = false,
    /** The activity badged on the contact's picture, so the picture is redrawn as it changes. */
    val activity: ContactActivity = ContactActivity.NONE,
)

@HiltViewModel
class ContactsViewModel
@Inject
constructor(
    private val contactsRepo: ContactsRepo,
    private val geocoderProvider: GeocoderProvider,
    private val preferences: Preferences,
    private val contactImages: ContactImageBindingAdapter,
    private val faceEncoder: ContactFaceEncoder,
    private val messageProcessor: MessageProcessor,
    @param:Named("contactsActivityIdlingResource")
    private val contactsIdlingResource: ThresholdIdlingResourceInterface,
) : ViewModel() {
  /**
   * The contacts shown, kept here and changed only from repo events on the main thread, because the
   * repo's own map is changed from other threads.
   */
  private val shown: MutableMap<String, Contact> = contactsRepo.all.toMutableMap()

  private val mutableContacts = MutableStateFlow(rows())

  /** The contacts, most recently located first. */
  val contacts: StateFlow<List<ContactRow>> = mutableContacts.asStateFlow()

  /**
   * Contacts whose location changed while nothing was showing the list, to geocode once something
   * is. Main thread only, like [shown].
   */
  private val needingGeocode: MutableSet<String> = shown.keys.toMutableSet()

  /** Whether the list is on screen: [contacts] is collected only while the activity is started. */
  private val visible: Boolean
    get() = mutableContacts.subscriptionCount.value > 0

  init {
    // Geocode only while the list is on screen. This view model outlives the screen being visible
    // (tapping a contact opens the map on top of it), and geocoding every location update for as
    // long as it does costs battery and the geocoder's quota for a list no one is looking at.
    viewModelScope.launch {
      mutableContacts.subscriptionCount
          .map { it > 0 }
          .distinctUntilChanged()
          .collect { nowVisible ->
            if (nowVisible) {
              needingGeocode.mapNotNull(shown::get).forEach(::refreshGeocode)
              needingGeocode.clear()
            }
          }
    }
    viewModelScope.launch {
      contactsRepo.repoChangedEvent.collect {
        Timber.v("Received contactUpdatedEvent $it")
        when (it) {
          is ContactsRepoChange.ContactAdded -> {
            shown[it.contact.id] = it.contact
            geocodeWhenVisible(it.contact)
          }
          is ContactsRepoChange.ContactLocationUpdated -> {
            shown[it.contact.id] = it.contact
            geocodeWhenVisible(it.contact)
          }
          is ContactsRepoChange.ContactCardUpdated -> shown[it.contact.id] = it.contact
          is ContactsRepoChange.ContactRemoved -> {
            shown.remove(it.contact.id)
            needingGeocode.remove(it.contact.id)
          }
          is ContactsRepoChange.AllCleared -> {
            shown.clear()
            needingGeocode.clear()
          }
        }
        publish()
        contactsIdlingResource.run { if (!isIdleNow) decrement() }
      }
    }
  }

  /** The contact's card picture, or one made from their tracker ID if they've no picture. */
  suspend fun image(row: ContactRow): ImageBitmap? =
      shown[row.id]?.let { contactImages.getBitmapFromCache(it).asImageBitmap() }

  /** Makes the picture at [uri] into a card face, or null if it can't be read as a picture. */
  suspend fun encodeFace(uri: Uri): String? = faceEncoder.encode(uri)

  /**
   * Publishes our card, so that other clients show us with [name] and [face], and shows it here on
   * [contactId], our own contact, at once rather than once it comes back from the endpoint.
   */
  fun publishCard(contactId: String, name: String, face: String?) {
    fun card() =
        MessageCard().apply {
          this.name = name.trim().ifEmpty { null }
          this.face = face
          trackerId = preferences.tid.value
        }
    messageProcessor.queueMessageForSending(card())
    viewModelScope.launch { contactsRepo.update(contactId, card()) }
  }

  private fun geocodeWhenVisible(contact: Contact) {
    if (visible) refreshGeocode(contact) else needingGeocode.add(contact.id)
  }

  private fun refreshGeocode(contact: Contact) {
    viewModelScope.launch {
      contact.geocode(geocoderProvider)
      publish()
    }
  }

  private fun publish() {
    mutableContacts.value = rows()
  }

  private fun rows(): List<ContactRow> {
    return shown.values
        .map {
          ContactRow(
              id = it.id,
              displayName = it.displayName,
              location = it.inRegionsDisplay ?: it.geocodedLocation,
              locationTimestamp = it.locationTimestamp,
              face = it.face,
              trackerId = it.trackerId,
              cardName = it.name,
              isCurrentDevice = preferences.isCurrentDeviceContact(it.id),
              activity = ContactActivity.of(it),
          )
        }
        .sortedByDescending { it.locationTimestamp }
  }
}
