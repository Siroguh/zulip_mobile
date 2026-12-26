package chat.zurill.android.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

/** Defaults are fence tags; playgrounds match the language name on rendered blocks. */
@Composable
internal fun CodeLanguageDialog(sites: List<Playground>, current: String, reset: String?, ready: Boolean,
                                query: String, search: (String) -> Unit, close: () -> Unit, choose: (String) -> Unit) {
    val provider = reset == null
    val term = query.trim()
    val matches by key(term, sites, provider, current) {
        produceState<List<CodeLanguage>?>(null) {
            val results = CodeLanguages.search(term, sites)
            value = if (provider) results.filter { CodeLanguages.playable(it.name) && it.name != current }
                else results.filter { it.tag != current }
        }
    }
    AlertDialog(onDismissRequest = { if (ready) close() }, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(if (provider) R.string.code_language else R.string.default_code_language), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (current.isNotEmpty() || reset != null) Text(stringResource(R.string.current_language, current.ifEmpty { reset.orEmpty() }),
                style = type.titleMedium, color = palette.onSurface)
            Field(query, search, stringResource(R.string.search_code_languages), icon = R.drawable.ms_search, enabled = ready) {
                if (query.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { search("") }
            }
            val results = matches
            if (!ready || results == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            else key(term) {
                val custom = term.lowercase().takeIf { provider && it != current && CodeLanguages.custom(it) && results.none { row -> row.name.equals(it, true) } }
                LazyColumn(Modifier.heightIn(max = 410.dp)) {
                    if (reset != null && current.isNotEmpty() && term.isBlank()) item {
                        TextButton({ choose("") }, Modifier.fillMaxWidth()) { Text(reset, Modifier.fillMaxWidth()) }
                    }
                    if (provider && term.isEmpty()) item { Text(stringResource(R.string.playground_tag_hint), style = type.bodySmall) }
                    items(results, key = { it.tag }) { item ->
                        HorizontalDivider(color = palette.outlineVariant)
                        Row(Modifier.fillMaxWidth().clickable { choose(if (provider) item.name else item.tag) }.heightIn(min = 52.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(item.name, Modifier.weight(1f), style = type.titleSmall, color = palette.onSurface)
                            if (item.name != item.tag) Text(item.tag, style = type.bodySmall, fontFamily = mono)
                        }
                    }
                    if (custom != null) item {
                        TextButton({ choose(custom) }, Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.playground_custom_tag, custom), Modifier.fillMaxWidth())
                        }
                    } else if (results.isEmpty()) item { Text(stringResource(R.string.no_matches)) }
                }
            }
        } }, confirmButton = { TextButton(close, enabled = ready) { Text(stringResource(R.string.back)) } })
}
