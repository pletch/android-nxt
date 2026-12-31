package org.owntracks.android.ui.preferences

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.Manifest.permission.ACTIVITY_RECOGNITION
import android.content.Intent
import android.os.Build
import android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS
import android.widget.Toast
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.core.app.ActivityCompat
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import org.owntracks.android.BuildConfig
import org.owntracks.android.R
import org.owntracks.android.preferences.Preferences
import org.owntracks.android.support.RequirementsChecker

// Fork-only: the activity-triggered adaptive monitoring preferences, shown in the Advanced
// preferences' locator section. Kept out of upstream's AdvancedPreferences.kt, which only calls
// this, so that upstream's changes to that file merge cleanly.

/** A permission that's been permanently denied, so only the app's system settings can grant it. */
private enum class SettingsPrompt(@StringRes val title: Int, @StringRes val message: Int) {
  ACTIVITY_RECOGNITION_DENIED(
      R.string.preferencesAutoMonitoringByActivityPermissionSettingsTitle,
      R.string.preferencesAutoMonitoringByActivityPermissionSettingsMessage,
  ),
  PRECISE_LOCATION_DENIED(
      R.string.preferencesAutoMonitoringByActivityPreciseSettingsTitle,
      R.string.preferencesAutoMonitoringByActivityPreciseSettingsMessage,
  ),
}

/**
 * The switch for activity-triggered monitoring and its tuning. Activity Recognition is a Play
 * Services API, so this shows nothing on the oss flavor.
 *
 * Turning the switch on asks for the ACTIVITY_RECOGNITION permission first, and only turns it on if
 * that's granted. While it's on with only Approximate location granted, a row asks for Precise,
 * which the plausibility gate and on-foot boost need. Either permission, once permanently denied,
 * is sent to the app's system settings instead.
 */
@Composable
fun ActivityMonitoringPreferences(
    preferences: Preferences,
    requirementsChecker: RequirementsChecker,
) {
  if (BuildConfig.FLAVOR != "gms") return
  val context = LocalContext.current
  val activity = LocalActivity.current
  val enabled by rememberPreference(preferences, Preferences::autoMonitoringByActivity)
  var hasPreciseLocation by rememberSaveable {
    mutableStateOf(requirementsChecker.hasPreciseLocationPermission())
  }
  // The Precise/Approximate grant may have changed in the system settings
  LifecycleResumeEffect(Unit) {
    hasPreciseLocation = requirementsChecker.hasPreciseLocationPermission()
    onPauseOrDispose {}
  }
  var settingsPrompt by rememberSaveable { mutableStateOf<SettingsPrompt?>(null) }

  // Whether the system will no longer ask for [permission], so only Settings can grant it
  fun permanentlyDenied(permission: String) =
      activity != null && !ActivityCompat.shouldShowRequestPermissionRationale(activity, permission)

  val activityRecognitionRequest =
      rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
          // The BackgroundService observes this, and registers for activity transitions
          preferences.autoMonitoringByActivity = true
        } else {
          Toast.makeText(
                  context,
                  R.string.preferencesAutoMonitoringByActivityPermissionDenied,
                  Toast.LENGTH_LONG,
              )
              .show()
          if (permanentlyDenied(ACTIVITY_RECOGNITION)) {
            settingsPrompt = SettingsPrompt.ACTIVITY_RECOGNITION_DENIED
          }
        }
      }
  // On API 31+, asking for fine location again offers the Approximate to Precise upgrade
  val preciseLocationRequest =
      rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        hasPreciseLocation = requirementsChecker.hasPreciseLocationPermission()
        if (!hasPreciseLocation && permanentlyDenied(ACCESS_FINE_LOCATION)) {
          settingsPrompt = SettingsPrompt.PRECISE_LOCATION_DENIED
        }
      }

  SwitchPreference(
      title = stringResource(R.string.preferencesAutoMonitoringByActivity),
      summary = stringResource(R.string.preferencesAutoMonitoringByActivitySummary),
      checked = enabled,
      onCheckedChange = { on ->
        if (
            on &&
                !requirementsChecker.hasActivityRecognitionPermission() &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        ) {
          // Turned on once the permission's granted, in the request's callback
          activityRecognitionRequest.launch(ACTIVITY_RECOGNITION)
        } else {
          preferences.autoMonitoringByActivity = on
        }
      },
  )
  SwitchPreference(
      preferences,
      Preferences::boostLocatorWhileDriving,
      R.string.preferencesBoostLocatorWhileDriving,
      R.string.preferencesBoostLocatorWhileDrivingSummary,
      enabled = enabled,
  )
  if (enabled && !hasPreciseLocation) {
    Preference(
        title = null,
        summary = stringResource(R.string.preferencesAutoMonitoringByActivityPreciseWarning),
        icon = painterResource(R.drawable.ic_outline_info_24),
        onClick = {
          preciseLocationRequest.launch(arrayOf(ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION))
        },
    )
  }
  IntPreference(
      preferences,
      Preferences::activityOnFootLocatorInterval,
      R.string.preferencesActivityOnFootLocatorInterval,
      summary = R.string.preferencesActivityOnFootLocatorIntervalSummary,
      dialogMessage = R.string.preferencesActivityOnFootLocatorIntervalDialog,
      enabled = enabled,
  )
  IntPreference(
      preferences,
      Preferences::activityOnFootLocatorDisplacement,
      R.string.preferencesActivityOnFootLocatorDisplacement,
      summary = R.string.preferencesActivityOnFootLocatorDisplacementSummary,
      dialogMessage = R.string.preferencesActivityOnFootLocatorDisplacementDialog,
      enabled = enabled,
  )
  IntPreference(
      preferences,
      Preferences::activityOnFootMaxImplausibleSpeedKmh,
      R.string.preferencesActivityOnFootMaxImplausibleSpeed,
      summary = R.string.preferencesActivityOnFootMaxImplausibleSpeedSummary,
      dialogMessage = R.string.preferencesActivityOnFootMaxImplausibleSpeedDialog,
      enabled = enabled,
  )
  IntPreference(
      preferences,
      Preferences::activityOnFootMinImplausibleJumpMetres,
      R.string.preferencesActivityOnFootMinImplausibleJump,
      summary = R.string.preferencesActivityOnFootMinImplausibleJumpSummary,
      dialogMessage = R.string.preferencesActivityOnFootMinImplausibleJumpDialog,
      enabled = enabled,
  )
  IntPreference(
      preferences,
      Preferences::activityEntryDelaySeconds,
      R.string.preferencesActivityEntryDelay,
      summary = R.string.preferencesActivityEntryDelaySummary,
      dialogMessage = R.string.preferencesActivityEntryDelayDialog,
      enabled = enabled,
  )
  IntPreference(
      preferences,
      Preferences::activityRevertDelaySeconds,
      R.string.preferencesActivityRevertDelay,
      summary = R.string.preferencesActivityRevertDelaySummary,
      dialogMessage = R.string.preferencesActivityRevertDelayDialog,
      enabled = enabled,
  )

  settingsPrompt?.let { prompt ->
    AlertDialog(
        onDismissRequest = { settingsPrompt = null },
        title = { Text(stringResource(prompt.title)) },
        text = { Text(stringResource(prompt.message)) },
        confirmButton = {
          TextButton(
              onClick = {
                settingsPrompt = null
                context.startActivity(
                    Intent(ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                      data = "package:${context.packageName}".toUri()
                      flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    },
                )
              },
          ) {
            Text(stringResource(R.string.preferencesAutoMonitoringByActivityPreciseSettingsButton))
          }
        },
        dismissButton = {
          TextButton(onClick = { settingsPrompt = null }) {
            Text(stringResource(android.R.string.cancel))
          }
        },
    )
  }
}
