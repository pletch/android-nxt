package org.owntracks.android.ui.preferences

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import dagger.hilt.android.AndroidEntryPoint
import org.owntracks.android.R
import org.owntracks.android.preferences.Preferences
import org.owntracks.android.preferences.types.UnitOfMeasure

@AndroidEntryPoint
class MapFragment : ComposePreferenceFragment(R.string.preferencesMap) {
  @Composable
  override fun ScreenContent() {
    PreferenceColumn {
      SwitchPreference(
          preferences,
          Preferences::showRegionsOnMap,
          R.string.preferencesShowWaypointsOnMap,
          R.string.preferencesShowWaypointsOnMapSummary,
      )
      SwitchPreference(
          preferences,
          Preferences::enableMapRotation,
          R.string.preferencesEnableMapRotation,
          R.string.preferencesEnableMapRotationSummary,
      )
      ChoicePreference(
          preferences,
          Preferences::units,
          R.string.preferencesUnits,
          UnitOfMeasure.entries,
      ) {
        stringResource(
            when (it) {
              UnitOfMeasure.Default -> R.string.preferencesUnitsDefault
              UnitOfMeasure.Metric -> R.string.preferencesUnitsMetric
              UnitOfMeasure.Imperial -> R.string.preferencesUnitsImperial
            },
        )
      }
      SwitchPreference(
          preferences,
          Preferences::hideStaleContacts,
          R.string.preferencesHideStaleContacts,
          R.string.preferencesHideStaleContactsSummary,
      )
      val hideStaleContacts by rememberPreference(preferences, Preferences::hideStaleContacts)
      IntegerPreference(
          preferences,
          Preferences::staleContactThresholdDays,
          R.string.preferencesStaleContactThresholdDays,
          R.string.preferencesStaleContactThresholdDaysSummary,
          R.string.preferencesStaleContactThresholdDaysDialog,
          enabled = hideStaleContacts,
      )
    }
  }
}
