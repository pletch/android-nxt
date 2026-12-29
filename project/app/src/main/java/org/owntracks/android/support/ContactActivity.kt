package org.owntracks.android.support

import org.owntracks.android.model.Contact

/**
 * A coarse movement state inferred from a contact's reported velocity, used to badge map markers.
 * OwnTracks location messages don't carry an explicit activity, so this is derived from `vel`.
 */
enum class ContactActivity {
  NONE,
  WALKING,
  DRIVING,
  // Only ever produced from a reported `cycling` motionactivity; velocity can't tell a cyclist
  // apart from a walker or a car, so fromVelocity never returns this.
  CYCLING;

  companion object {
    // Velocity bands in km/h. Below WALKING_MIN_KMH we show no badge (stationary or GPS jitter);
    // the walking/driving split is a coarse on-foot-vs-vehicle heuristic, not a precise classifier.
    const val WALKING_MIN_KMH = 3
    const val DRIVING_MIN_KMH = 12

    /**
     * The badge for [contact]: their explicitly reported motion activity (e.g. iOS
     * motionactivities, or our own Android emission) if usable, else inferred from velocity.
     */
    fun of(contact: Contact): ContactActivity =
        fromMotionActivities(contact.motionActivities) ?: fromVelocity(contact.velocity)

    fun fromVelocity(velocityKmh: Int): ContactActivity =
        when {
          velocityKmh < WALKING_MIN_KMH -> NONE
          velocityKmh < DRIVING_MIN_KMH -> WALKING
          else -> DRIVING
        }

    /**
     * Maps a contact's reported `motionactivities` (the documented OwnTracks field; a combination
     * of stationary / walking / running / automotive / cycling / unknown) onto a badge. Returns
     * null when there's nothing usable (absent, empty, or only "unknown") so the caller can fall
     * back to velocity inference. Precedence when several are reported at once: automotive (you're
     * in the vehicle) > cycling > walking/running > stationary.
     */
    fun fromMotionActivities(activities: List<String>?): ContactActivity? {
      if (activities.isNullOrEmpty()) return null
      val set = activities.map { it.lowercase() }.toHashSet()
      return when {
        "automotive" in set -> DRIVING
        "cycling" in set -> CYCLING
        "walking" in set || "running" in set -> WALKING
        "stationary" in set -> NONE
        else -> null // unknown / unrecognised -> let the caller fall back to velocity
      }
    }
  }
}
