package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun LinkifiersDialog(panel: LinkifierPanel, store: Linkifiers, organization: String) {
    val edit = panel.edit
    val order = panel.order
    val review = panel.review
    val title = when {
        review is LinkifierChange.Remove -> R.string.delete_linkifier
        review != null -> R.string.review_changes
        order != null -> R.string.order_linkifiers
        edit == null -> R.string.linkifiers
        edit.id == null -> R.string.add_linkifier
        else -> R.string.edit_linkifier
    }
    var query by remember { mutableStateOf("") }
    val list = rememberLazyListState()
    val scroll = rememberScrollState()
    LaunchedEffect(query) { list.scrollToItem(0) }
    LaunchedEffect(panel.issue, panel.problem, panel.changed, edit?.id) {
        if (panel.issue != null || panel.problem != null || panel.changed || edit == null) scroll.scrollTo(0)
    }
    AlertDialog(onDismissRequest = store::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(title), Modifier.weight(1f), style = type.titleLarge)
            if (panel.canBegin) Tool(R.drawable.ms_add, stringResource(R.string.add_linkifier)) { store.begin() }
        } }, text = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (panel.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (panel.changed) Text(stringResource(R.string.linkifiers_changed), color = palette.error, style = type.bodySmall)
                panel.problem?.let { ProblemText(it) }
                when {
                    review != null -> Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(organization, style = type.titleMedium)
                        Text(stringResource(R.string.linkifier_scope), style = type.bodySmall)
                        when (review) {
                            is LinkifierChange.Remove -> LinkRuleSummary(panel.items.single { it.id == review.id }.rule)
                            is LinkifierChange.Write -> LinkRuleSummary(review.rule)
                            is LinkifierChange.Order -> order?.forEachIndexed { index, item ->
                                Text("${index + 1}. ${item.rule.pattern}", fontFamily = mono)
                            }
                        }
                    }
                    edit != null -> Column(Modifier.verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        LinkRuleEditor(edit, panel, store::edit)
                    }
                    order != null -> LazyColumn {
                        item { Text(stringResource(R.string.linkifier_order_note), style = type.bodySmall) }
                        itemsIndexed(order, key = { _, row -> row.id }) { index, item ->
                            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(item.rule.pattern, Modifier.weight(1f), fontFamily = mono)
                                if (index > 0) Tool(R.drawable.ms_arrow_upward, stringResource(R.string.folder_up, item.rule.pattern)) { store.move(item, -1) }
                                if (index < order.lastIndex) Tool(R.drawable.ms_arrow_downward, stringResource(R.string.folder_down, item.rule.pattern)) { store.move(item, 1) }
                            }
                        }
                    }
                    else -> LazyColumn(state = list, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        item {
                            Text(stringResource(R.string.linkifier_order_note), style = type.bodySmall)
                            if (panel.admin && panel.level >= 202 && panel.items.size > 1)
                                TextButton(store::reorder, enabled = !panel.busy) { Text(stringResource(R.string.order_linkifiers)) }
                            Field(query, { query = it }, stringResource(R.string.filter_linkifiers), icon = R.drawable.ms_search)
                        }
                        val visible = panel.items.filter { item ->
                            val rule = item.rule
                            (rule.alternatives + listOf(rule.pattern, rule.url, rule.example, rule.reverse)).any { it.contains(query.trim(), true) }
                        }
                        if (!panel.busy && visible.isEmpty()) item { Text(stringResource(R.string.empty)) }
                        items(visible, key = { it.id }) { item ->
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                HorizontalDivider(color = palette.outlineVariant)
                                LinkRuleSummary(item.rule)
                                if (panel.admin) Row {
                                    TextButton({ store.begin(item) }, enabled = panel.canBegin) { Text(stringResource(R.string.edit)) }
                                    TextButton({ store.remove(item) }, enabled = panel.canBegin) { Text(stringResource(R.string.delete), color = palette.error) }
                                }
                            }
                        }
                    }
                }
            }
        }, confirmButton = {
            val focus = LocalFocusManager.current
            when {
                panel.browsing -> TextButton(store::back) { Text(stringResource(R.string.back)) }
                review != null -> TextButton({
                    if (review is LinkifierChange.Write) query = ""
                    store.save()
                }, enabled = !panel.busy) { Text(stringResource(if (review is LinkifierChange.Remove) R.string.delete else R.string.save)) }
                else -> TextButton({ focus.clearFocus(); store.review() }, enabled = panel.canReview) { Text(stringResource(R.string.review_changes)) }
            }
        }, dismissButton = {
            if (panel.browsing) TextButton(store::refresh, enabled = !panel.busy) { Text(stringResource(R.string.refresh)) }
            else TextButton(store::back, enabled = !panel.busy) {
                Text(stringResource(if (review != null && review !is LinkifierChange.Remove) R.string.back else R.string.cancel))
            }
        })
}

@Composable
private fun LinkRuleSummary(rule: LinkRule) {
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(rule.pattern, style = type.titleSmall, fontFamily = mono, color = palette.onSurface)
            Text(rule.url, style = type.bodyMedium, fontFamily = mono)
            if (rule.example.isNotEmpty()) Text(stringResource(R.string.linkifier_example_value, rule.example), style = type.bodySmall)
            if (rule.reverse.isNotEmpty()) Text(stringResource(R.string.linkifier_reverse_value, rule.reverse), style = type.bodySmall)
            if (rule.alternatives.isNotEmpty()) {
                Text(stringResource(R.string.linkifier_alternatives), style = type.labelSmall)
                Text(rule.alternatives.joinToString("\n"), style = type.bodySmall, fontFamily = mono)
            }
        }
    }
}

@Composable
private fun LinkRuleEditor(edit: LinkifierChange.Write, panel: LinkifierPanel, update: (LinkRule) -> Unit) {
    val rule = edit.rule
    val keyboard = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii)
    val enabled = !panel.busy
    panel.issue?.let {
        Text(stringResource(when (it) {
            RuleIssue.Pattern -> R.string.linkifier_bad_pattern
            RuleIssue.Urls -> R.string.linkifier_bad_urls
            RuleIssue.Duplicate -> R.string.linkifier_duplicate
            RuleIssue.Example -> R.string.linkifier_bad_example
            RuleIssue.Reverse -> R.string.linkifier_bad_reverse
        }), color = palette.error)
    }
    Text(stringResource(R.string.linkifier_help), style = type.bodySmall)
    if (edit.id == null && rule == LinkRule()) TextButton({
        update(LinkRule("TASK-(?P<id>[0-9]+)", "https://tasks.example.org/{id}",
            if (panel.level >= 471) "TASK-42" else "", if (panel.level >= 471) "TASK-{id}" else ""))
    }, enabled = enabled) { Text(stringResource(R.string.use_linkifier_example)) }
    Field(rule.pattern, { update(rule.copy(pattern = it)) }, "#(?P<id>[0-9]+)", label = stringResource(R.string.linkifier_pattern),
        keyboard = keyboard, enabled = enabled)
    Field(rule.url, { update(rule.copy(url = it)) }, "https://issues.example.org/{id}", label = stringResource(R.string.linkifier_url),
        keyboard = keyboard, enabled = enabled)
    if (panel.level >= 471) {
        Field(rule.example, { update(rule.copy(example = it)) }, "#123", label = stringResource(R.string.linkifier_example),
            keyboard = keyboard, enabled = enabled)
        Text(stringResource(R.string.linkifier_reverse_help), style = type.bodySmall)
        Field(rule.reverse, { update(rule.copy(reverse = it)) }, "#{id}", label = stringResource(R.string.linkifier_reverse),
            keyboard = keyboard, enabled = enabled)
    }
    if (panel.level >= 478) {
        Field(rule.alternatives.joinToString("\n"), { update(rule.copy(alternatives = it.lines())) },
            stringResource(R.string.linkifier_one_per_line), label = stringResource(R.string.linkifier_alternatives),
            keyboard = keyboard, maxLines = 5, enabled = enabled)
    }
}
