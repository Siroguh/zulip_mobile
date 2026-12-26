package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun CodeSettingsDialog(panel: OrganizationPanel, settings: OrganizationSettings, organization: String, close: () -> Unit) {
    val code = requireNotNull(panel.code)
    val ready = !panel.loading && !panel.saving
    val unset = stringResource(R.string.no_code_language)
    var draft by remember { mutableStateOf<Playground?>(null) }
    var submitted by remember { mutableStateOf<Playground?>(null) }
    LaunchedEffect(ready, submitted) {
        val site = submitted
        if (ready && site != null) {
            if (panel.failed != null || panel.changed && !code.duplicate(site)) draft = site
            submitted = null
        }
    }
    var picking by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var review by remember(code, ready) { mutableStateOf<CodeChange?>(null) }
    val change = review
    val input = draft
    if (change != null) {
        val title = when (change) {
            is CodeChange.Default -> R.string.default_code_language
            is CodeChange.Add -> R.string.add_playground
            is CodeChange.Remove -> R.string.remove_playground
        }
        AlertDialog(onDismissRequest = { review = null }, containerColor = palette.surface,
            title = { Text(stringResource(title), style = type.titleLarge) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(organization, style = type.titleMedium)
                when (change) {
                    is CodeChange.Default -> {
                        Text(stringResource(R.string.default_transition, code.defaultTag.ifEmpty { unset }, change.tag.ifEmpty { unset }),
                            color = palette.onSurface, style = type.bodyLarge)
                        Text(stringResource(R.string.code_default_scope))
                    }
                    is CodeChange.Add -> {
                        SiteSummary(change.site)
                        Text(stringResource(R.string.playground_add_scope))
                    }
                    is CodeChange.Remove -> {
                        SiteSummary(change.site)
                        Text(stringResource(R.string.playground_remove_scope))
                        if (change.site.language == code.defaultTag) Text(stringResource(R.string.playground_reset, code.defaultTag), color = palette.error)
                    }
                }
            } }, confirmButton = {
                TextButton({
                    review = null
                    picking = false
                    submitted = (change as? CodeChange.Add)?.site
                    draft = null
                    settings.changeCode(panel, change)
                }, enabled = ready && code.allows(change)) {
                    Text(stringResource(when (change) {
                        is CodeChange.Default -> R.string.save
                        is CodeChange.Add -> R.string.add_playground
                        is CodeChange.Remove -> R.string.playground_remove_confirm
                    }))
                }
            }, dismissButton = { TextButton({ review = null }) { Text(stringResource(R.string.cancel)) } })
        return
    }
    if (picking) {
        CodeLanguageDialog(code.sites, input?.language ?: code.defaultTag, unset.takeIf { input == null }, ready,
            query, { query = it }, { picking = false }) { value ->
            if (input == null) review = CodeChange.Default(value)
            else { draft = input.copy(language = value); picking = false }
        }
        return
    }
    if (input != null) {
        val site = remember(input) { input.copy(name = input.name.trim(), template = input.template.trim()) }
        val add = CodeChange.Add(site)
        AlertDialog(onDismissRequest = { draft = null }, containerColor = palette.surface,
            modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
            title = { Text(stringResource(R.string.add_playground), style = type.titleLarge) },
            text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                panel.failed?.let { ProblemText(it) }
                if (panel.changed) Text(stringResource(R.string.organization_changed), color = palette.error)
                Field(input.name, { draft = input.copy(name = it) }, stringResource(R.string.playground_name))
                ActionButton(input.language.ifEmpty { stringResource(R.string.code_language) }, ready, secondary = true) { query = ""; picking = true }
                Field(input.template, { draft = input.copy(template = it) }, stringResource(R.string.linkifier_url),
                    keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri), maxLines = 4)
                Text(stringResource(R.string.playground_url_hint), style = type.bodySmall,
                    color = if (site.template.isNotEmpty() && site.origin == null) palette.error else palette.onSurfaceVariant)
                if (code.duplicate(site)) Text(stringResource(R.string.duplicate_playground), color = palette.error)
            } }, confirmButton = {
                TextButton({ review = add }, enabled = ready && code.allows(add)) { Text(stringResource(R.string.playground_review)) }
            }, dismissButton = { TextButton({ draft = null }) { Text(stringResource(R.string.cancel)) } })
        return
    }
    AlertDialog(onDismissRequest = { if (ready) close() }, containerColor = palette.surface,
        title = { Text(stringResource(R.string.code_blocks), style = type.titleLarge) },
        text = { LazyColumn(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item { Text(organization, style = type.titleMedium) }
            if (!ready) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            if (panel.changed) item { Text(stringResource(R.string.organization_changed), color = palette.error) }
            panel.failed?.let { item { ProblemText(it) } }
            item { ActionButton(stringResource(R.string.default_code_language), ready, secondary = true) { query = ""; picking = true } }
            item { Text(stringResource(R.string.current_language, code.defaultTag.ifEmpty { unset })) }
            item { Text(stringResource(R.string.code_default_scope), style = type.bodySmall) }
            item { ActionButton(stringResource(R.string.add_playground), ready, secondary = true) { draft = Playground(0, "", "", "") } }
            items(code.sites, key = { it.id }) { site ->
                HorizontalDivider(color = palette.outlineVariant)
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) { SiteSummary(site) }
                    if (ready) Tool(R.drawable.ms_close, stringResource(R.string.playground_remove_label, site.name)) { review = CodeChange.Remove(site) }
                }
            }
        } }, confirmButton = { TextButton(close, enabled = ready) { Text(stringResource(R.string.back)) } })
}

@Composable
private fun SiteSummary(site: Playground) {
    Text(site.name, style = type.titleSmall, color = palette.onSurface)
    Text(site.language, style = type.bodyMedium)
    Text(site.template, style = type.bodySmall)
    if (site.origin == null) Text(stringResource(R.string.playground_unsupported), style = type.bodySmall, color = palette.error)
}
