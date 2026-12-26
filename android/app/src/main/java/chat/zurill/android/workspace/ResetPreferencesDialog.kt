package chat.zurill.android.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

private data class ResetRow(val key: Preference, val group: String, val label: String, val value: String)

@Composable
private fun Setting.resetLabel() = if (this is Setting.Language) choice(LocalConfiguration.current.locales[0]).name else description()

@Composable
internal fun ResetPreferencesDialog(panel: OrganizationPanel, settings: OrganizationSettings, organization: String, close: () -> Unit) {
    val editor = settings.reset
    val review by editor.state.collectAsStateWithLifecycle()
    var query by remember { mutableStateOf("") }
    val scroll = key(query) { rememberLazyListState() }
    val groups = remember { defaultSections.map { section ->
        if (section.title != R.string.default_messages) section
        else DefaultSection(section.title, mapOf(Preference.Language to R.string.language) + section.rows)
    } }
    review?.let { current ->
        val group = groups.first { current.key in it.rows }
        ResetReview(current, editor, organization, group.title, group.rows.getValue(current.key))
        return
    }
    val rows = mutableListOf<ResetRow>()
    for (group in groups) for ((key, name) in group.rows) {
        val value = panel.resetValues[key] ?: continue
        val row = ResetRow(key, stringResource(group.title), stringResource(name), value.resetLabel())
        if ("${row.group} ${row.label} ${row.value}".contains(query.trim(), true)) rows.add(row)
    }
    AlertDialog(onDismissRequest = close, containerColor = palette.surface, modifier = Modifier.safeDrawingPadding(),
        properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(R.string.reset_existing), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Field(query, { query = it }, stringResource(R.string.reset_find), icon = R.drawable.ms_search) {
                if (query.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { query = "" }
            }
            if (panel.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            panel.problem?.let { ProblemText(it) }
            LazyColumn(state = scroll) {
                if (query.isEmpty()) item { Text(stringResource(R.string.reset_help), style = type.bodySmall) }
                if (rows.isEmpty()) item { Text(stringResource(R.string.no_matches)) }
                itemsIndexed(rows, key = { _, row -> row.key }) { index, row ->
                    if (rows.getOrNull(index - 1)?.group != row.group)
                        Text(row.group, Modifier.padding(vertical = 10.dp), style = type.titleMedium)
                    HorizontalDivider(color = palette.outlineVariant)
                    Column(Modifier.fillMaxWidth().clickable(!panel.loading && panel.problem == null) {
                        settings.openReset(panel, row.key)
                    }.heightIn(min = 56.dp).padding(vertical = 8.dp)) {
                        Text(row.label, style = type.titleSmall)
                        Text(stringResource(R.string.reset_default, row.value), style = type.bodyMedium, color = palette.onSurfaceVariant)
                    }
                }
            }
        } }, confirmButton = { TextButton(close) { Text(stringResource(R.string.back)) } })
}

@Composable
private fun ResetReview(panel: ResetPanel, editor: PreferenceReset, organization: String, group: Int, label: Int) {
    val reviewing = panel.stage == ResetStage.Review
    val saving = panel.stage == ResetStage.Saving
    val done = panel.stage == ResetStage.Saved
    AlertDialog(onDismissRequest = editor::close, containerColor = palette.surface,
        title = { Text(stringResource(if (done) R.string.reset_existing else R.string.reset_review), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(organization, style = type.titleMedium)
            Text(stringResource(group), style = type.bodySmall)
            Text(stringResource(label), style = type.titleSmall)
            Text(stringResource(R.string.reset_default, panel.value.resetLabel()))
            HorizontalDivider(color = palette.outlineVariant)
            when (panel.stage) {
                ResetStage.Loading, ResetStage.Saving -> LinearProgressIndicator(Modifier.fillMaxWidth())
                ResetStage.Changed -> panel.problem?.let { ProblemText(it) } ?: Text(stringResource(R.string.reset_changed), color = palette.error)
                ResetStage.Unconfirmed -> Text(stringResource(R.string.reset_uncertain), color = palette.error)
                ResetStage.Saved -> Text(stringResource(R.string.reset_accepted))
                ResetStage.Review -> panel.audience?.let { people ->
                    Text(stringResource(R.string.reset_targets, people.active.size, people.inactive.size), style = type.titleSmall)
                    Text(stringResource(R.string.reset_included), style = type.bodySmall)
                    RuleChoice(stringResource(R.string.reset_preserve), panel.preserve, true) { editor.preserve(true) }
                    Text(stringResource(R.string.reset_preserve_hint), style = type.bodySmall)
                    RuleChoice(stringResource(R.string.reset_override), !panel.preserve, true) { editor.preserve(false) }
                    if (panel.deletesDrafts) Option(panel.acknowledged, R.string.reset_drafts_warning, true, editor::acknowledge)
                }
            }
        } }, confirmButton = {
            if (reviewing) TextButton({ editor.submit(panel) }, enabled = panel.ready) { Text(stringResource(R.string.reset_apply)) }
        }, dismissButton = {
            if (!saving) TextButton(editor::close) { Text(stringResource(if (done) R.string.done else R.string.back)) }
        })
}
