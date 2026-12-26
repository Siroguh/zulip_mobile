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
internal fun GifRating.label() = stringResource(when (this) {
    GifRating.Disabled -> R.string.gif_disabled
    GifRating.G -> R.string.gif_g
    GifRating.PG -> R.string.gif_pg
    GifRating.PG13 -> R.string.gif_pg13
    GifRating.R -> R.string.gif_r
})

@Composable
internal fun GifPolicyDialog(panel: OrganizationPanel, settings: OrganizationSettings, organization: String, close: () -> Unit) {
    val policy = panel.gifs ?: return
    val ready = !panel.saving && !panel.loading
    var pending by remember(panel.revision, ready) { mutableStateOf<GifRating?>(null) }
    val next = pending
    fun back() { if (next != null) pending = null else if (ready) close() }
    AlertDialog(onDismissRequest = ::back, containerColor = palette.surface,
        title = { Text(stringResource(R.string.gif_policy), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(organization, style = type.titleMedium)
            if (!ready) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (panel.changed) Text(stringResource(R.string.organization_changed), color = palette.error)
            panel.failed?.let { ProblemText(it) }
            if (next != null) Text(stringResource(R.string.default_transition, policy.current.label(), next.label()), style = type.bodyLarge)
            Text(stringResource(R.string.gif_scope), style = type.bodyMedium)
            if (next == null) Column(Modifier.selectableGroup()) {
                for (choice in GifRating.entries) {
                    if (choice !in policy.ids) continue
                    val selected = choice == policy.current
                    HorizontalDivider(color = palette.outlineVariant)
                    Row(Modifier.fillMaxWidth().selectable(selected, ready, Role.RadioButton) {
                        if (!selected) pending = choice
                    }.heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        RadioButton(selected, onClick = null, enabled = ready)
                        Text(choice.label(), style = type.bodyLarge)
                    }
                }
            }
        } }, confirmButton = {
            if (next == null) TextButton(::back, enabled = ready) { Text(stringResource(R.string.back)) }
            else TextButton({ pending = null; settings.changeGifRating(panel, next) }, enabled = ready) { Text(stringResource(R.string.save)) }
        }, dismissButton = {
            if (next != null) TextButton(::back) { Text(stringResource(R.string.cancel)) }
        })
}
