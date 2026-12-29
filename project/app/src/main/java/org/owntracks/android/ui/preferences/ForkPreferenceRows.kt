package org.owntracks.android.ui.preferences

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlin.reflect.KMutableProperty1
import org.owntracks.android.R
import org.owntracks.android.preferences.Preferences

// Fork-only preference rows for the Compose preference screens, kept apart from upstream's
// PreferenceRows.kt so that upstream's changes to that file merge cleanly.

/**
 * A row that shows the chosen one of [options] and, when tapped, lets the user pick another from a
 * dialog. [label] gives the text shown for each option.
 */
@Composable
fun <T> ChoicePreference(
    preferences: Preferences,
    property: KMutableProperty1<Preferences, T>,
    @StringRes title: Int,
    options: List<T>,
    label: @Composable (T) -> String,
) {
  val value by rememberPreference(preferences, property)
  var choosing by rememberSaveable { mutableStateOf(false) }
  ListItem(
      headlineContent = { Text(stringResource(title)) },
      supportingContent = { Text(label(value)) },
      modifier = Modifier.clickable(role = Role.Button) { choosing = true },
  )
  if (choosing) {
    AlertDialog(
        onDismissRequest = { choosing = false },
        title = { Text(stringResource(title)) },
        text = {
          Column(Modifier.selectableGroup()) {
            options.forEach { option ->
              Row(
                  verticalAlignment = Alignment.CenterVertically,
                  modifier =
                      Modifier.fillMaxWidth()
                          .selectable(
                              selected = option == value,
                              role = Role.RadioButton,
                              onClick = {
                                property.set(preferences, option)
                                choosing = false
                              },
                          )
                          .padding(vertical = 12.dp),
              ) {
                RadioButton(selected = option == value, onClick = null)
                Text(label(option), Modifier.padding(start = 16.dp))
              }
            }
          }
        },
        confirmButton = {},
        dismissButton = {
          TextButton(onClick = { choosing = false }) { Text(stringResource(R.string.cancel)) }
        },
    )
  }
}

/**
 * A row for a whole-number preference of zero or more, showing its value, edited in a dialog.
 * Greyed out and untappable when not [enabled].
 */
@Composable
fun IntegerPreference(
    preferences: Preferences,
    property: KMutableProperty1<Preferences, Int>,
    @StringRes title: Int,
    @StringRes summary: Int,
    @StringRes dialogMessage: Int,
    enabled: Boolean = true,
) {
  val value by rememberPreference(preferences, property)
  var editing by rememberSaveable { mutableStateOf(false) }
  ListItem(
      headlineContent = { Text(stringResource(title)) },
      supportingContent = { Text("${stringResource(summary)}: $value") },
      colors =
          if (enabled) {
            ListItemDefaults.colors()
          } else {
            val disabled = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
            ListItemDefaults.colors(
                headlineColor = disabled,
                supportingColor = disabled,
            )
          },
      modifier = Modifier.clickable(enabled = enabled, role = Role.Button) { editing = true },
  )
  if (editing) {
    var text by rememberSaveable { mutableStateOf(value.toString()) }
    val parsed = text.toIntOrNull()?.takeIf { it >= 0 }
    AlertDialog(
        onDismissRequest = { editing = false },
        title = { Text(stringResource(title)) },
        text = {
          Column {
            Text(stringResource(dialogMessage))
            OutlinedTextField(
                value = text,
                onValueChange = { new -> text = new.filter(Char::isDigit) },
                singleLine = true,
                isError = parsed == null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
            )
          }
        },
        confirmButton = {
          TextButton(
              enabled = parsed != null,
              onClick = {
                parsed?.let { property.set(preferences, it) }
                editing = false
              },
          ) {
            Text(stringResource(R.string.accept))
          }
        },
        dismissButton = {
          TextButton(onClick = { editing = false }) { Text(stringResource(R.string.cancel)) }
        },
    )
  }
}
