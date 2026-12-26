package chat.zurill.android.workspace

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
private fun DefaultAvatar.label() = stringResource(when (this) {
    DefaultAvatar.Jdenticon -> R.string.picture_jdenticon
    DefaultAvatar.Gravatar -> R.string.picture_gravatar
})

@Composable
internal fun DefaultAvatarDialog(panel: OrganizationPanel, settings: OrganizationSettings, organization: String, close: () -> Unit) {
    val current = panel.defaultAvatar ?: return
    val ready = !panel.saving && !panel.loading
    var review by remember(panel.revision, ready) { mutableStateOf<DefaultAvatar?>(null) }
    val next = review
    fun back() { if (next != null) review = null else if (!panel.saving) close() }
    AlertDialog(onDismissRequest = ::back, containerColor = palette.surface,
        title = { Text(stringResource(R.string.default_pictures), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(key(next) { rememberScrollState() }),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(organization, style = type.titleMedium)
            if (!ready) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (panel.changed) Text(stringResource(R.string.organization_changed), color = palette.error)
            panel.failed?.let { ProblemText(it) }
            Text(stringResource(R.string.picture_scope), style = type.bodyMedium)
            if (next == null) Column(Modifier.selectableGroup()) {
                for (choice in DefaultAvatar.entries) {
                    val selected = current == choice
                    HorizontalDivider(color = palette.outlineVariant)
                    Row(Modifier.fillMaxWidth().selectable(selected, ready, Role.RadioButton) {
                        if (!selected) review = choice
                    }.heightIn(min = 48.dp).padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        RadioButton(selected, onClick = null, enabled = ready)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(choice.label(), style = type.titleMedium)
                            Description(choice)
                        }
                        Image(painterResource(if (choice == DefaultAvatar.Jdenticon) R.drawable.sample_jdenticon
                            else R.drawable.sample_gravatar), null, Modifier.size(40.dp))
                    }
                }
            } else {
                Text(stringResource(R.string.default_transition, current.label(), next.label()), style = type.titleMedium)
                Description(next)
            }
        } }, confirmButton = {
            if (next == null) TextButton(::back, enabled = !panel.saving) { Text(stringResource(R.string.back)) }
            else TextButton({ review = null; settings.changeDefaultAvatar(panel, next) }, enabled = ready) { Text(stringResource(R.string.save)) }
        }, dismissButton = {
            if (next != null) TextButton(::back) { Text(stringResource(R.string.cancel)) }
        })
}

@Composable
private fun Description(source: DefaultAvatar) {
    Text(stringResource(if (source == DefaultAvatar.Jdenticon) R.string.picture_generated else R.string.picture_linked),
        style = type.bodySmall, color = palette.onSurfaceVariant)
}
