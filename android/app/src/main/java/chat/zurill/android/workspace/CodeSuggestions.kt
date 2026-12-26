package chat.zurill.android.workspace

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun CodeSuggestions(query: CodeQuery, dismiss: () -> Unit, change: (Selection) -> Unit) {
    val playgrounds = LocalPlaygrounds.current?.items?.collectAsStateWithLifecycle()?.value.orEmpty()
    val results by key(query.query, playgrounds) {
        produceState<List<CodeLanguage>>(emptyList()) { value = CodeLanguages.fences(query.query, playgrounds) }
    }
    if (results.isNotEmpty() || query.query.isEmpty()) {
        BackHandler(onBack = dismiss)
        HorizontalDivider(color = palette.outlineVariant)
        Row(Modifier.fillMaxWidth().padding(start = 12.dp)) {
            LazyColumn(Modifier.weight(1f).heightIn(max = 154.dp)) {
                if (query.query.isEmpty()) item {
                    TextButton({ change(query.complete(null)) }, Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.code_no_tag), Modifier.fillMaxWidth(), style = type.labelMedium)
                    }
                }
                items(results, key = { it.tag }) { item ->
                    Row(Modifier.fillMaxWidth().clickable { change(query.complete(item)) }.heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(item.name, Modifier.weight(1f), style = type.bodyMedium)
                        Text(item.tag, fontFamily = mono, style = type.bodySmall, color = palette.onSurfaceVariant)
                    }
                }
            }
            Tool(R.drawable.ms_close, stringResource(R.string.close), dismiss)
        }
    }
}
