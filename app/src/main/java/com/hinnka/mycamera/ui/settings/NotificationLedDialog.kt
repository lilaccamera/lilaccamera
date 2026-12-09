package com.hinnka.mycamera.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hinnka.mycamera.R
import com.hinnka.mycamera.ui.theme.AccentColor
import com.hinnka.mycamera.utils.NotificationLed

/** A checklist of the camera states the notification light shows; each tick applies at once. */
@Composable
internal fun NotificationLedDialog(
    enabled: Set<NotificationLed.Feature>,
    onEnabledChange: (Set<NotificationLed.Feature>) -> Unit,
    onDismiss: () -> Unit,
) {
    val all = NotificationLed.Feature.entries.toSet()
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF1A1A1A),
        title = { Text(stringResource(R.string.notification_led_settings), color = Color.White) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    stringResource(R.string.notification_led_select_description),
                    color = Color.White.copy(alpha = 0.6f),
                    fontSize = 13.sp,
                )
                TextButton(onClick = { onEnabledChange(all) }, enabled = enabled != all) {
                    Text(stringResource(R.string.select_all))
                }
                NotificationLed.Feature.entries.forEach { feature ->
                    val checked = feature in enabled
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .toggleable(
                                value = checked,
                                role = Role.Checkbox,
                                onValueChange = { on -> onEnabledChange(if (on) enabled + feature else enabled - feature) },
                            )
                            .padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = checked,
                            onCheckedChange = null,
                            colors = CheckboxDefaults.colors(
                                checkedColor = AccentColor,
                                uncheckedColor = Color.White.copy(alpha = 0.6f),
                            ),
                        )
                        Text(
                            stringResource(feature.label),
                            color = Color.White,
                            modifier = Modifier.weight(1f).padding(start = 12.dp),
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
        },
    )
}
