package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun WebAccessDialog(organization: String, enabled: Boolean, grants: OrganizationGrants, close: () -> Unit, save: () -> Unit) {
    val channels = grants.webChannels
    val action = stringResource(if (enabled) R.string.disable_web else R.string.enable_web)
    var confirmed by remember(grants) { mutableStateOf(false) }
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(R.string.web_access), style = type.titleLarge) },
        text = {
            if (channels == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            else {
                val labels = permissionLabels(grants.choices.directory)
                val creators = grants.rules.values.getValue(OrganizationRule.WebChannel)
                LazyColumn(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    item { Text(organization, style = type.titleMedium) }
                    item { Text(stringResource(if (enabled) R.string.web_disable_scope else R.string.web_enable_scope), style = type.bodyMedium) }
                    if (!enabled) {
                        item { Text(stringResource(R.string.web_metadata), style = type.bodyMedium) }
                        item {
                            Text(stringResource(R.string.org_web), style = type.titleSmall)
                            Text(labels(creators, true), style = type.bodyMedium)
                        }
                    }
                    item {
                        HorizontalDivider(color = palette.outlineVariant)
                        Text(stringResource(R.string.search_web_public), Modifier.padding(top = 10.dp), style = type.titleSmall)
                    }
                    if (channels.isEmpty()) item { Text(stringResource(R.string.no_web_channels), style = type.bodyMedium) }
                    items(channels, key = { it.id }) { channel ->
                        Text(if (channel.archived) stringResource(R.string.web_archived, channel.name) else "#${channel.name}", style = type.bodyMedium)
                    }
                    if (!enabled) item {
                        Option(confirmed, R.string.web_confirm, true) { confirmed = it }
                    }
                }
            }
        }, confirmButton = {
            TextButton(save, enabled = channels != null && (enabled || confirmed)) { Text(action) }
        }, dismissButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } })
}
