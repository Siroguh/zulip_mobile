package chat.zurill.android.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun LanguageDialog(current: Setting.Language, scope: String, organization: Boolean, ready: Boolean,
                            problem: Problem?, changed: Boolean = false, close: () -> Unit, save: (Setting.Language) -> Unit) {
    val locale = LocalConfiguration.current.locales[0]
    val active = remember(current, locale) { current.choice(locale) }
    val choices = remember(locale) { zulipLanguages.map { it.choice(locale) }.sortedBy { it.translated.lowercase(locale) } }
    var query by remember(current) { mutableStateOf("") }
    var pending by remember(current, ready) { mutableStateOf<LanguageChoice?>(null) }
    val title = stringResource(if (organization) R.string.organization_language else R.string.zulip_language)
    val hint = stringResource(if (organization) R.string.organization_language_hint else R.string.language_hint)
    pending?.let { next ->
        AlertDialog(onDismissRequest = { pending = null }, containerColor = palette.surface,
            title = { Text(title, style = type.titleLarge) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(scope, style = type.titleMedium)
                Text(stringResource(R.string.default_transition, active.name, next.name), style = type.bodyLarge, color = palette.onSurface)
                Text(hint, style = type.bodyMedium)
            } }, confirmButton = { TextButton({ pending = null; save(next.value) }, enabled = ready) { Text(stringResource(R.string.save)) } },
            dismissButton = { TextButton({ pending = null }) { Text(stringResource(R.string.cancel)) } })
        return
    }
    val results = remember(query, choices, current) { choices.filter { it.value != current && it.matches(query) } }
    AlertDialog(onDismissRequest = { if (ready) close() }, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(title, style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.current_language, active.name), style = type.titleMedium, color = palette.onSurface)
            if (!ready) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (changed) Text(stringResource(R.string.organization_changed), color = palette.error)
            problem?.let { ProblemText(it) }
            Field(query, { query = it }, stringResource(R.string.language_search), icon = R.drawable.ms_search, enabled = ready) {
                if (query.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { query = "" }
            }
            key(query, current) {
                LazyColumn(Modifier.heightIn(max = 410.dp)) {
                    if (query.isBlank()) item { Text(hint, Modifier.padding(bottom = 10.dp), style = type.bodySmall) }
                    if (results.isEmpty()) item { Text(stringResource(R.string.no_matches)) }
                    items(results, key = { it.value.code }) { item ->
                        HorizontalDivider(color = palette.outlineVariant)
                        Row(Modifier.fillMaxWidth().clickable(ready) { pending = item }.heightIn(min = 56.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
                                Text(item.name, style = type.titleSmall, color = palette.onSurface)
                                if (!item.name.equals(item.translated, ignoreCase = true)) Text(item.translated, style = type.bodySmall)
                            }
                            Text(item.value.code, style = type.labelSmall)
                        }
                    }
                }
            }
        } }, confirmButton = { TextButton(close, enabled = ready) { Text(stringResource(R.string.back)) } })
}
