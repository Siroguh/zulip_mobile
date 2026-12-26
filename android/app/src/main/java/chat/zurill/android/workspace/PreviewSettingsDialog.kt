package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun PreviewSettingsDialog(panel: OrganizationPanel, settings: OrganizationSettings, organization: String, close: () -> Unit) {
    val before = panel.previews ?: return
    val ready = !panel.saving && !panel.loading
    var pending by remember(panel.revision, ready) { mutableStateOf<PreviewSettings?>(null) }
    val next = pending
    val scroll = rememberScrollState()
    fun back() { if (next != null) pending = null else if (ready) close() }
    AlertDialog(onDismissRequest = ::back, containerColor = palette.surface,
        title = { Text(stringResource(R.string.message_previews), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(if (next == null) scroll else rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(organization, style = type.titleMedium)
            if (!ready) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (panel.changed) Text(stringResource(R.string.organization_changed), color = palette.error)
            panel.failed?.let { ProblemText(it) }
            if (next != null) {
                val size = next.size != before.size
                val images = next.images != before.images
                Text(stringResource(when {
                    size -> R.string.message_preview_size
                    images -> R.string.message_preview_images
                    else -> R.string.message_preview_websites
                }), style = type.titleMedium)
                @Composable fun label(value: PreviewSettings) = when {
                    size -> stringResource(R.string.message_preview_percent, requireNotNull(value.size).percent)
                    (if (images) value.images else value.websites) == true -> stringResource(R.string.enabled)
                    else -> stringResource(R.string.disabled)
                }
                Text(stringResource(R.string.default_transition, label(before), label(next)), style = type.bodyLarge)
            }
            if ((before.images != null || before.websites != null) && (next == null || next.size == before.size)) {
                Text(stringResource(R.string.message_preview_scope), style = type.bodyMedium, color = palette.onSurfaceVariant)
                if (next == null) {
                    before.images?.let { Option(it, R.string.message_preview_images, ready) { enabled -> pending = before.copy(images = enabled) } }
                    before.websites?.let { Option(it, R.string.message_preview_websites, ready) { enabled -> pending = before.copy(websites = enabled) } }
                }
            }
            if (before.size != null && (next == null || next.size != before.size)) {
                if (next == null) {
                    HorizontalDivider(color = palette.outlineVariant)
                    Text(stringResource(R.string.message_preview_size), style = type.titleMedium)
                }
                Text(stringResource(R.string.message_preview_size_hint), style = type.bodyMedium, color = palette.onSurfaceVariant)
                if (next == null) Column(Modifier.selectableGroup()) {
                    for (size in PreviewSize.entries) {
                        val selected = size == before.size
                        Row(Modifier.fillMaxWidth().selectable(selected, ready, Role.RadioButton) {
                            if (!selected) pending = before.copy(size = size)
                        }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            RadioButton(selected, onClick = null, enabled = ready)
                            Text(stringResource(R.string.message_preview_percent, size.percent))
                        }
                    }
                }
            }
        } }, confirmButton = {
            if (next == null) TextButton(::back, enabled = ready) { Text(stringResource(R.string.back)) }
            else TextButton({ pending = null; settings.changePreviews(panel, next) }, enabled = ready) { Text(stringResource(R.string.save)) }
        }, dismissButton = {
            if (next != null) TextButton(::back) { Text(stringResource(R.string.cancel)) }
        })
}
