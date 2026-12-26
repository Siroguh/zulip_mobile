package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun DefaultChannelsDialog(defaults: DefaultChannels) {
    val state by defaults.state.collectAsStateWithLifecycle()
    val panel = state ?: return
    val review = panel.review
    var query by remember { mutableStateOf("") }
    val list = rememberLazyListState()
    val rows = remember(panel.items, query) {
        val search = query.trim().removePrefix("#")
        panel.items.filter { it.channel.name.contains(search, ignoreCase = true) }
    }
    LaunchedEffect(query) { list.scrollToItem(0) }
    val title = when {
        review == null -> R.string.default_channels
        review.selected -> R.string.remove_default
        else -> R.string.add_default
    }
    AlertDialog(onDismissRequest = defaults::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(title), style = type.titleLarge) },
        text = {
            val focus = LocalFocusManager.current
            val keyboard = LocalSoftwareKeyboardController.current
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (panel.loading || panel.saving) LinearProgressIndicator(Modifier.fillMaxWidth())
                when {
                    review != null -> Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(stringResource(if (review.selected) R.string.review_remove_default else R.string.review_add_default, review.channel.name))
                        Text(stringResource(R.string.existing_subscriptions), style = type.bodyMedium)
                        panel.failed?.let { ProblemText(it) }
                    }
                    panel.problem != null -> {
                        ProblemText(panel.problem!!)
                        TextButton(defaults::open) { Text(stringResource(R.string.retry)) }
                    }
                    else -> LazyColumn(state = list) {
                        item {
                            Text(stringResource(R.string.default_channels_note), Modifier.padding(bottom = 12.dp), style = type.bodyMedium)
                            Field(query, { query = it }, stringResource(R.string.filter_channels), icon = R.drawable.ms_search) {
                                if (query.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { query = "" }
                            }
                        }
                        if (rows.isEmpty() && !panel.loading) item { Text(stringResource(R.string.empty), Modifier.padding(vertical = 12.dp)) }
                        items(rows, key = { it.channel.id }) { row ->
                            val toggle = if (!panel.admin) Modifier else Modifier.toggleable(row.selected, !panel.loading, Role.Checkbox) {
                                focus.clearFocus()
                                keyboard?.hide()
                                defaults.review(row)
                            }
                            Row(Modifier.fillMaxWidth().then(toggle).heightIn(min = 56.dp).padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                if (panel.admin) Checkbox(row.selected, onCheckedChange = null, enabled = !panel.loading)
                                Column(Modifier.weight(1f)) {
                                    Text("#${row.channel.name}", style = type.titleSmall, color = palette.onSurface)
                                    Text(stringResource(if (row.webPublic) R.string.web_public_channel else R.string.public_channel), style = type.bodySmall)
                                }
                            }
                            HorizontalDivider(color = palette.outlineVariant)
                        }
                    }
                }
            }
        }, confirmButton = {
            if (review == null) TextButton(defaults::back) { Text(stringResource(R.string.close)) }
            else TextButton(defaults::confirm, enabled = panel.canChange(review)) { Text(stringResource(title)) }
        }, dismissButton = {
            if (review != null) TextButton(defaults::back, enabled = !panel.saving) { Text(stringResource(R.string.cancel)) }
        })
}
