package org.owntracks.android.preferences

import android.os.Build
import java.util.Locale
import kotlin.reflect.KProperty
import org.owntracks.android.preferences.types.AppTheme
import org.owntracks.android.preferences.types.ConnectionMode
import org.owntracks.android.preferences.types.MonitoringMode
import org.owntracks.android.preferences.types.MqttProtocolLevel
import org.owntracks.android.preferences.types.MqttQos
import org.owntracks.android.preferences.types.StringMaxTwoAlphaNumericChars
import org.owntracks.android.preferences.types.UnitOfMeasure

interface DefaultsProvider {
  @Suppress("IMPLICIT_CAST_TO_ANY", "UNCHECKED_CAST")
  fun <T> getDefaultValue(preferences: Preferences, property: KProperty<*>): T {
    return when (property) {
      Preferences::activityOnFootLocatorDisplacement -> 20
      Preferences::activityOnFootLocatorInterval -> 20
      // Above a fast run: ON_FOOT covers RUNNING as well as WALKING, so a threshold sized for
      // walking pace would withhold genuine fixes from anyone actually running.
      Preferences::activityOnFootMaxImplausibleSpeedKmh -> 19
      Preferences::activityOnFootMinImplausibleJumpMetres -> 100
      // Long enough that walking around indoors doesn't switch GNSS on
      Preferences::activityEntryDelaySeconds -> 60
      Preferences::activityRevertDelaySeconds -> 180
      Preferences::autoMonitoringByActivity -> false
      Preferences::boostLocatorWhileDriving -> true
      Preferences::autostartOnBoot -> true
      Preferences::cleanSession -> false
      Preferences::clientId ->
          (preferences.username + preferences.deviceId)
              .replace("\\W".toRegex(), "")
              .lowercase(Locale.getDefault())
      Preferences::connectionTimeoutSeconds -> 30
      Preferences::debugLog -> false
      Preferences::deviceId ->
          Build.DEVICE?.replace(" ", "-")
              ?.replace("[^a-zA-Z0-9]+".toRegex(), "")
              ?.lowercase(Locale.getDefault()) ?: "unknown"
      Preferences::discardNetworkLocationThresholdSeconds -> 0
      Preferences::dontReuseHttpClient -> false
      Preferences::enableMapRotation -> true
      Preferences::encryptionKey -> ""
      Preferences::experimentalFeatures -> emptySet<String>()
      Preferences::fusedRegionDetection -> true
      Preferences::firstStart -> true
      Preferences::hideStaleContacts -> false
      Preferences::host -> ""
      Preferences::allowIntentControl -> false
      Preferences::intentAuthKey -> java.util.UUID.randomUUID().toString()
      Preferences::allowConfigurationByURIAndConfigFile -> false
      Preferences::ignoreInaccurateLocations -> 0
      Preferences::ignoreStaleLocations -> 0f
      Preferences::info -> true
      Preferences::keepalive -> 3600
      Preferences::locatorBoostedByActivity -> false
      Preferences::locatorBoostedByDriving -> false
      Preferences::locatorDisplacement -> 500
      Preferences::locatorInterval -> 60
      Preferences::locatorPriority -> null
      Preferences::useGNSSInSignificantMonitoringMode -> false
      // Generous enough to cover commercial-flight tracking; only rejects genuine "teleport"
      // jumps (e.g. a cell-tower/network location bounce). Upstream ships 0 (off) for backward
      // compatibility; this fork wants the jump gate on by default.
      Preferences::maxImplausibleSpeedKmh -> 1000
      Preferences::mode -> ConnectionMode.MQTT
      Preferences::monitoring -> MonitoringMode.Significant
      Preferences::moveModeLocatorInterval -> 10
      Preferences::mqttProtocolLevel -> MqttProtocolLevel.MQTT_3_1
      Preferences::notificationEvents -> true
      Preferences::notificationGeocoderErrors -> true
      Preferences::notificationHigherPriority -> false
      Preferences::notificationLocation -> true
      Preferences::opencageApiKey -> ""
      Preferences::osmTileScaleFactor -> 1.0f
      Preferences::password -> ""
      Preferences::pegLocatorFastestIntervalToInterval -> false
      Preferences::ping -> 15
      Preferences::port -> 8883
      Preferences::extendedData -> true
      Preferences::pubQos -> MqttQos.One
      Preferences::pubRetain -> true
      Preferences::pubTopicBase -> "owntracks/%u/%d"
      Preferences::publishLocationOnConnect -> false
      Preferences::cmd -> true
      Preferences::regionTransitionDwellSeconds -> DEFAULT_REGION_TRANSITION_DWELL_SECONDS
      Preferences::remoteConfiguration -> false
      Preferences::setupCompleted -> false
      Preferences::showRegionsOnMap -> false
      Preferences::staleContactThresholdDays -> 2
      Preferences::sub -> true
      Preferences::subQos -> MqttQos.Two
      Preferences::subTopic -> DEFAULT_SUB_TOPIC
      Preferences::theme -> AppTheme.Auto
      Preferences::tls -> true
      Preferences::tlsClientCrt -> ""
      Preferences::tid ->
          StringMaxTwoAlphaNumericChars(preferences.deviceId.takeLast(2).ifEmpty { "na" })
      Preferences::units -> UnitOfMeasure.Default
      Preferences::url -> ""
      Preferences::userDeclinedEnableLocationPermissions -> false
      Preferences::userDeclinedEnableBackgroundLocationPermissions -> false
      Preferences::userDeclinedEnableLocationServices -> false
      Preferences::userDeclinedEnableNotificationPermissions -> false
      Preferences::username -> ""
      Preferences::ws -> false
      Preferences::wsPath -> "/mqtt"
      else -> {
        throw Exception("No default defined for ${property.name}")
      }
    }
        as T
  }

  companion object {
    const val DEFAULT_SUB_TOPIC = "owntracks/+/+"

    // Matches the notificationResponsiveness used for native GMS geofencing, so both flavors
    // have comparable real-world hysteresis around a waypoint boundary.
    const val DEFAULT_REGION_TRANSITION_DWELL_SECONDS = 120
  }
}
