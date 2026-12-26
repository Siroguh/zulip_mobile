package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun ExportConsentDialog(panel: ConsentPanel, consents: ExportConsents, organization: String) {
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf<Boolean?>(null) }
    val list = rememberLazyListState()
    val rows = remember(panel, query, filter) {
        val term = query.trim()
        panel.rows.filter { row ->
            (filter == null || row.consented == filter) && (term.isEmpty() || row.userId.toString() == term.removePrefix("#") ||
                panel.names[row.userId]?.contains(term, ignoreCase = true) == true)
        }
    }
    LaunchedEffect(query, filter) { list.scrollToItem(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { consents.close() }
    @Composable fun label(value: Boolean?) = stringResource(when (value) {
        true -> R.string.consented
        false -> R.string.no_consent
        null -> R.string.all_people
    })
    Dialog(consents::close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = palette.surface) {
            Column(Modifier.safeDrawingPadding().imePadding().wrapContentWidth().widthIn(max = 720.dp).fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Tool(R.drawable.ms_chevron_left, stringResource(R.string.back), consents::close)
                    Text(stringResource(R.string.export_consent), Modifier.weight(1f), style = type.titleMedium)
                    Tool(R.drawable.ms_refresh, stringResource(R.string.refresh), consents::refresh)
                }
                Field(query, { query = it }, stringResource(R.string.filter_people), Modifier.padding(horizontal = 16.dp),
                    icon = R.drawable.ms_search) {
                    if (query.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { query = "" }
                }
                LazyColumn(state = list, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)) {
                    item {
                        Text(organization, style = type.titleSmall)
                        Text(stringResource(R.string.export_consent_detail), style = type.bodySmall, color = palette.onSurfaceVariant)
                        SelectSetting(R.string.consent_filter, filter, listOf(null, true, false), true, { label(it) }) { filter = it }
                        when {
                            panel.loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                            panel.problem != null -> ProblemText(requireNotNull(panel.problem))
                            else -> Text(stringResource(R.string.consent_total, panel.rows.count { it.consented }, panel.rows.size),
                                Modifier.padding(bottom = 10.dp), style = type.labelLarge)
                        }
                    }
                    if (!panel.loading && panel.problem == null && rows.isEmpty()) item {
                        Text(stringResource(R.string.no_matches), Modifier.padding(vertical = 12.dp))
                    }
                    items(rows, key = { it.userId }) { row ->
                        HorizontalDivider(color = palette.outlineVariant)
                        Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            val name = panel.names[row.userId]?.let { stringResource(R.string.user_identity, it, row.userId) }
                            Text(name ?: "#${row.userId}", style = type.titleSmall)
                            Text(label(row.consented), style = type.bodyMedium)
                            row.audience?.let {
                                Text(stringResource(R.string.consent_email, stringResource(it.label)), style = type.bodySmall,
                                    color = palette.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}
