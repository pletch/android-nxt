package org.owntracks.android.ui.preferences

import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.Manifest.permission.ACTIVITY_RECOGNITION
import android.content.Context
import android.content.Intent
import android.content.Intent.FLAG_ACTIVITY_NEW_TASK
import android.os.Build
import android.os.Bundle
import android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.core.net.toUri
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.SwitchPreferenceCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import org.owntracks.android.BuildConfig
import org.owntracks.android.R
import org.owntracks.android.preferences.Preferences
import org.owntracks.android.preferences.types.ReverseGeocodeProvider
import org.owntracks.android.support.RequirementsChecker
import org.owntracks.android.ui.mixins.ActivityRecognitionPermissionRequester
import org.owntracks.android.ui.mixins.LocationPermissionRequester

@AndroidEntryPoint
class AdvancedFragment @Inject constructor() :
    AbstractPreferenceFragment(), Preferences.OnPreferenceChangeListener {
  @Inject lateinit var requirementsChecker: RequirementsChecker

  private val activityRecognitionPermissionRequester =
      ActivityRecognitionPermissionRequester(
          this,
          ::activityRecognitionPermissionGranted,
          ::activityRecognitionPermissionDenied,
      )

  private val locationPermissionRequester =
      LocationPermissionRequester(
          this,
          ::onPreciseLocationRequestResult,
          ::onPreciseLocationRequestResult,
      )

  override fun onAttach(context: Context) {
    super.onAttach(context)
    preferences.registerOnPreferenceChangedListener(this)
  }

  override fun onDetach() {
    super.onDetach()
    preferences.unregisterOnPreferenceChangedListener(this)
  }

  override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
    super.onCreatePreferences(savedInstanceState, rootKey)
    setPreferencesFromResource(R.xml.preferences_advanced, rootKey)
    val remoteConfigurationPreference =
        findPreference<SwitchPreferenceCompat>(Preferences::remoteConfiguration.name)
    val remoteCommandPreference = findPreference<SwitchPreferenceCompat>(Preferences::cmd.name)
    val remoteCommandAndConfigurationChangeListener =
        Preference.OnPreferenceChangeListener { preference, newValue ->
          if (newValue is Boolean) {
            when (preference.key) {
              Preferences::cmd.name ->
                  if (!newValue) {
                    remoteConfigurationPreference?.isChecked = false
                  }
              Preferences::remoteConfiguration.name ->
                  if (newValue) {
                    remoteCommandPreference?.isChecked = true
                  }
            }
          }
          true
        }
    remoteConfigurationPreference?.onPreferenceChangeListener =
        remoteCommandAndConfigurationChangeListener
    remoteCommandPreference?.onPreferenceChangeListener =
        remoteCommandAndConfigurationChangeListener

    findPreference<Preference>("autostartWarning")?.isVisible =
        !requirementsChecker.hasBackgroundLocationPermission()

    // Activity Recognition is a Play Services API, so the feature is gms-only.
    val activityRecognitionAvailable = BuildConfig.FLAVOR == "gms"
    findPreference<SwitchPreferenceCompat>(Preferences::autoMonitoringByActivity.name)?.apply {
      isVisible = activityRecognitionAvailable
      onPreferenceChangeListener = Preference.OnPreferenceChangeListener { _, newValue ->
        if (newValue == true && !requirementsChecker.hasActivityRecognitionPermission()) {
          // Defer enabling until the permission is granted (see the granted callback).
          activityRecognitionPermissionRequester.requestPermission()
          false
        } else {
          true
        }
      }
    }
    listOf(
            Preferences::activityOnFootLocatorInterval.name,
            Preferences::activityOnFootLocatorDisplacement.name,
            Preferences::activityOnFootMaxImplausibleSpeedKmh.name,
            Preferences::activityOnFootMinImplausibleJumpMetres.name,
            Preferences::activityRevertDelaySeconds.name,
        )
        .forEach { findPreference<Preference>(it)?.isVisible = activityRecognitionAvailable }
    findPreference<Preference>("autoMonitoringByActivityPreciseWarning")
        ?.setOnPreferenceClickListener {
          // Re-request fine location; on API 31+ this offers the Precise/Approximate upgrade
          // dialog.
          locationPermissionRequester.requestLocationPermissions(
              context = requireContext(),
              showPermissionRationale = { false },
          )
          true
        }
    refreshActivityRecognitionPreciseWarning()

    findPreference<SwitchPreferenceCompat>(Preferences::useGNSSInSignificantMonitoringMode.name)
        ?.isVisible = Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA

    findPreference<ListPreference>(Preferences::reverseGeocodeProvider.name)
        ?.onPreferenceChangeListener =
        Preference.OnPreferenceChangeListener { preference, newValue ->
          if (newValue == ReverseGeocodeProvider.OpenCage.name) {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.preferencesAdvancedOpencagePrivacyDialogTitle)
                .setMessage(R.string.preferencesAdvancedOpencagePrivacyDialogMessage)
                .setPositiveButton(R.string.preferencesAdvancedOpencagePrivacyDialogAccept) { _, _
                  ->
                  (preference as ListPreference).value = newValue.toString()
                }
                .setNegativeButton(R.string.preferencesAdvancedOpencagePrivacyDialogCancel, null)
                .create()
                .apply { show() }
                .findViewById<TextView>(android.R.id.message)
                ?.movementMethod = android.text.method.LinkMovementMethod.getInstance()
            false
          } else {
            true
          }
        }
    setOpenCageAPIKeyPreferenceVisibility()
  }

  private fun activityRecognitionPermissionGranted() {
    // Persisting the checked state writes the preference, which the BackgroundService observes and
    // uses to register for activity transitions.
    findPreference<SwitchPreferenceCompat>(Preferences::autoMonitoringByActivity.name)?.isChecked =
        true
  }

  private fun activityRecognitionPermissionDenied() {
    Toast.makeText(
            requireContext(),
            R.string.preferencesAutoMonitoringByActivityPermissionDenied,
            Toast.LENGTH_LONG,
        )
        .show()
    // Permanently denied ("don't ask again", or a prior denial): the system won't prompt again,
    // so Settings is the only path left — same as the precise-location flow below.
    if (isAdded && !shouldShowRequestPermissionRationale(ACTIVITY_RECOGNITION)) {
      promptOpenAppSettingsForActivityRecognition()
    }
  }

  private fun promptOpenAppSettingsForActivityRecognition() =
      promptOpenAppSettings(
          R.string.preferencesAutoMonitoringByActivityPermissionSettingsTitle,
          R.string.preferencesAutoMonitoringByActivityPermissionSettingsMessage,
      )

  private fun setOpenCageAPIKeyPreferenceVisibility() {
    setOf(Preferences::opencageApiKey.name, "opencagePrivacy").forEach {
      findPreference<Preference>(it)?.isVisible =
          preferences.reverseGeocodeProvider == ReverseGeocodeProvider.OpenCage
    }
  }

  override fun onResume() {
    super.onResume()
    // The user may have changed the Precise/Approximate location grant in system settings.
    refreshActivityRecognitionPreciseWarning()
  }

  override fun onPreferenceChanged(properties: Set<String>) {
    if (properties.contains(Preferences::reverseGeocodeProvider.name)) {
      setOpenCageAPIKeyPreferenceVisibility()
    }
    if (properties.contains(Preferences::autoMonitoringByActivity.name)) {
      refreshActivityRecognitionPreciseWarning()
    }
  }

  private fun onPreciseLocationRequestResult(@Suppress("UNUSED_PARAMETER") code: Int) {
    refreshActivityRecognitionPreciseWarning()
    // Precise still missing and the system won't prompt again: Settings is the only path left.
    if (
        isAdded &&
            !requirementsChecker.hasPreciseLocationPermission() &&
            !shouldShowRequestPermissionRationale(ACCESS_FINE_LOCATION)
    ) {
      promptOpenAppSettingsForPreciseLocation()
    }
  }

  private fun promptOpenAppSettingsForPreciseLocation() =
      promptOpenAppSettings(
          R.string.preferencesAutoMonitoringByActivityPreciseSettingsTitle,
          R.string.preferencesAutoMonitoringByActivityPreciseSettingsMessage,
      )

  /** Last-resort path when a permission is permanently denied: send the user to app Settings. */
  private fun promptOpenAppSettings(@StringRes titleRes: Int, @StringRes messageRes: Int) {
    MaterialAlertDialogBuilder(requireContext())
        .setTitle(titleRes)
        .setMessage(messageRes)
        .setPositiveButton(R.string.preferencesAutoMonitoringByActivityPreciseSettingsButton) { _, _
          ->
          startActivity(
              Intent(ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = "package:${requireContext().packageName}".toUri()
                flags = FLAG_ACTIVITY_NEW_TASK
              },
          )
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
  }

  /** Shows the warning when the feature is on but only Approximate location is granted. */
  private fun refreshActivityRecognitionPreciseWarning() {
    findPreference<Preference>("autoMonitoringByActivityPreciseWarning")?.isVisible =
        BuildConfig.FLAVOR == "gms" &&
            preferences.autoMonitoringByActivity &&
            !requirementsChecker.hasPreciseLocationPermission()
  }
}
