package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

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
    val canSave = ready && panel.problem == null && !conflict && before == current && current.canChangeTo(draft)
    val scroll = rememberScrollState()
    AlertDialog(onDismissRequest = ::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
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
                    ProfileText(current, render = false)
                    HorizontalDivider(color = palette.outlineVariant)
                }
                if (review) {
                    Text(stringResource(R.string.org_profile_proposed), style = type.titleSmall)
                    ProfileText(draft, render = false)
                    if (draft.directoryConsent != current.directoryConsent) {
                        Text(stringResource(if (draft.directoryConsent == true) R.string.org_directory_scope else R.string.org_directory_revoke),
                            style = type.bodyMedium)
                    }
                    if (draft.description.isNotBlank()) {
                        Text(stringResource(R.string.org_profile_preview), style = type.titleSmall)
                        ProfileText(draft, render = true)
                    }
                } else {
                    Field(draft.name, { draft = draft.copy(name = it) }, stringResource(R.string.org_profile_name),
                        label = stringResource(R.string.org_profile_name), enabled = !panel.saving)
                    ProfileCount(draft.nameLength, OrganizationProfile.NAME_LIMIT)
                    Field(draft.description, { draft = draft.copy(description = it) }, stringResource(R.string.org_profile_markdown),
                        label = stringResource(R.string.channel_description), maxLines = 8, enabled = !panel.saving)
                    ProfileCount(draft.descriptionLength, OrganizationProfile.DESCRIPTION_LIMIT)
                    draft.type?.let { value ->
                        TypePicker(value, before.type, ready && !conflict) { draft = draft.copy(type = it) }
                    }
                    draft.directoryConsent?.let { consent ->
                        HorizontalDivider(color = palette.outlineVariant)
                        Option(consent, R.string.org_directory_consent, ready && !conflict && panel.problem == null) {
                            draft = draft.copy(directoryConsent = it)
                        }
                        Text(stringResource(R.string.org_directory_scope), style = type.bodySmall, color = palette.onSurfaceVariant)
                    }
                    if (draft.name.isBlank()) Text(stringResource(R.string.org_profile_required), color = palette.error)
                    if (conflict) TextButton({ before = current; draft = current }, enabled = ready) {
                        Text(stringResource(R.string.org_profile_reload))
                    }
                    if (panel.deletion != null && panel.owner) {
                        HorizontalDivider(color = palette.outlineVariant)
                        TextButton({ settings.openDeactivation(panel) }, enabled = ready && !changed && panel.problem == null,
                            colors = ButtonDefaults.textButtonColors(contentColor = palette.error)) {
                            Text(stringResource(R.string.org_deactivate))
                        }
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
private fun TypePicker(value: OrganizationType, original: OrganizationType?, enabled: Boolean, choose: (OrganizationType) -> Unit) {
    var menu by remember(enabled) { mutableStateOf(false) }
    Box {
        ActionButton(stringResource(R.string.org_type_label, stringResource(value.label)), enabled, secondary = true) { menu = true }
        DropdownMenu(menu, { menu = false }, containerColor = palette.surface) {
            for (option in OrganizationType.entries) {
                if (option == OrganizationType.Unspecified && original != option) continue
                DropdownMenuItem(text = { Text(stringResource(option.label)) }, onClick = { menu = false; choose(option) },
                    modifier = Modifier.semantics { selected = option == value },
                    leadingIcon = { RadioButton(selected = option == value, onClick = null) })
            }
        }
    }
    Text(stringResource(R.string.org_type_help), style = type.bodySmall, color = palette.onSurfaceVariant)
}

private val OrganizationType.label get() = when (this) {
    OrganizationType.Unspecified -> R.string.org_type_unspecified
    OrganizationType.Business -> R.string.org_type_business
    OrganizationType.OpenSource -> R.string.org_type_open_source
    OrganizationType.NonprofitEducation -> R.string.org_type_education_nonprofit
    OrganizationType.CommercialEducation -> R.string.org_type_education_commercial
    OrganizationType.Research -> R.string.org_type_research
    OrganizationType.Event -> R.string.org_type_event
    OrganizationType.Nonprofit -> R.string.org_type_nonprofit
    OrganizationType.Government -> R.string.org_type_government
    OrganizationType.PoliticalGroup -> R.string.org_type_political
    OrganizationType.Community -> R.string.org_type_community
    OrganizationType.Personal -> R.string.org_type_personal
    OrganizationType.Other -> R.string.org_type_other
}

@Composable
private fun ProfileCount(count: Int, limit: Int) {
    Text(stringResource(R.string.org_profile_length, count, limit), style = type.bodySmall,
        color = if (count > limit) palette.error else palette.onSurfaceVariant)
}

@Composable
private fun ProfileText(value: OrganizationProfile, render: Boolean) {
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(value.name, style = type.titleMedium)
            if (!render) value.type?.let { Text(stringResource(R.string.org_type_label, stringResource(it.label)), style = type.bodyMedium) }
            if (!render) value.directoryConsent?.let {
                Text(stringResource(if (it) R.string.org_directory_allowed else R.string.org_directory_denied), style = type.bodyMedium)
            }
            if (value.description.isBlank()) Text(stringResource(R.string.org_profile_empty), style = type.bodyMedium)
            else MarkdownReview(value.description, widgets = false, images = false, sourceToggle = !render)
        }
    }
}
