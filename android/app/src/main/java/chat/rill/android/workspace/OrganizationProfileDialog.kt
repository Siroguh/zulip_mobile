package chat.rill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*

@Composable
internal fun OrganizationProfileDialog(panel: OrganizationPanel, settings: OrganizationSettings, organization: String, close: () -> Unit) {
    val current = panel.profile ?: return
    var before by remember { mutableStateOf(current) }
    var draft by remember { mutableStateOf(current) }
    var review by remember(panel.revision, panel.loading, panel.saving) { mutableStateOf(false) }
    var discard by remember { mutableStateOf(false) }
    val ready = !panel.saving && !panel.loading
    val changed = draft != before
    val conflict = changed && before != current && draft != current
    LaunchedEffect(current, changed) {
        if (draft == before || draft == current) {
            draft = current
            before = current
            discard = false
        }
    }
    fun back() {
        when {
            panel.saving -> return
            discard -> discard = false
            review -> review = false
            changed && draft != current -> discard = true
            else -> close()
        }
    }
    val canSave = ready && panel.problem == null && !conflict && draft != current && before == current && draft.valid
    val scroll = rememberScrollState()
    AlertDialog(onDismissRequest = ::back, containerColor = palette.surface,
        title = { Text(stringResource(if (discard) R.string.org_profile_discard else R.string.org_profile), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(if (review || discard) rememberScrollState() else scroll),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(organization, style = type.titleMedium)
            if (!ready) LinearProgressIndicator(Modifier.fillMaxWidth())
            panel.problem?.let {
                ProblemText(it)
                TextButton(settings::open) { Text(stringResource(R.string.retry)) }
            }
            panel.failed?.let { ProblemText(it) }
            if (!discard) {
                Text(stringResource(R.string.org_profile_public), style = type.bodyMedium, color = palette.onSurfaceVariant)
                if (conflict || review) {
                    if (conflict) Text(stringResource(R.string.org_profile_conflict), color = palette.error)
                    Text(stringResource(R.string.org_profile_current), style = type.titleSmall)
                    ProfileText(current, organization, render = false)
                    HorizontalDivider(color = palette.outlineVariant)
                }
                if (review) {
                    Text(stringResource(R.string.org_profile_proposed), style = type.titleSmall)
                    ProfileText(draft, organization, render = false)
                    if (draft.description.isNotBlank()) {
                        Text(stringResource(R.string.org_profile_preview), style = type.titleSmall)
                        ProfileText(draft, organization, render = true)
                    }
                } else {
                    Field(draft.name, { draft = draft.copy(name = it) }, stringResource(R.string.org_profile_name),
                        label = stringResource(R.string.org_profile_name), enabled = !panel.saving)
                    ProfileCount(draft.nameLength, OrganizationProfile.NAME_LIMIT)
                    Field(draft.description, { draft = draft.copy(description = it) }, stringResource(R.string.org_profile_markdown),
                        label = stringResource(R.string.channel_description), maxLines = 8, enabled = !panel.saving)
                    ProfileCount(draft.descriptionLength, OrganizationProfile.DESCRIPTION_LIMIT)
                    if (draft.name.isBlank()) Text(stringResource(R.string.org_profile_required), color = palette.error)
                    if (conflict) TextButton({ before = current; draft = current }, enabled = ready) {
                        Text(stringResource(R.string.org_profile_reload))
                    }
                }
            }
        } }, confirmButton = {
            when {
                discard -> TextButton(close) { Text(stringResource(R.string.discard)) }
                review -> TextButton({ settings.changeProfile(panel, draft) }, enabled = canSave) { Text(stringResource(R.string.save)) }
                conflict -> TextButton({
                    draft = current.applyEdits(before, draft)
                    before = current
                }, enabled = ready) { Text(stringResource(R.string.org_profile_reapply)) }
                else -> TextButton({ review = true }, enabled = canSave) { Text(stringResource(R.string.review_changes)) }
            }
        }, dismissButton = {
            TextButton(::back, enabled = !panel.saving) {
                Text(stringResource(if (discard) R.string.keep_editing else R.string.back))
            }
        })
}

@Composable
private fun ProfileCount(count: Int, limit: Int) {
    Text(stringResource(R.string.org_profile_length, count, limit), style = type.bodySmall,
        color = if (count > limit) palette.error else palette.onSurfaceVariant)
}

@Composable
private fun ProfileText(value: OrganizationProfile, organization: String, render: Boolean) {
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(value.name, style = type.titleMedium)
            if (value.description.isBlank()) Text(stringResource(R.string.org_profile_empty), style = type.bodyMedium)
            else if (render) CompositionLocalProvider(LocalEditPreview provides true) {
                MessageText(remember(value.description) {
                    MessageBody(localMarkdown(value.description, imagePreviews = false), hideImages = true)
                }, organization)
            }
            else Text(value.description, style = type.bodyMedium)
        }
    }
}
