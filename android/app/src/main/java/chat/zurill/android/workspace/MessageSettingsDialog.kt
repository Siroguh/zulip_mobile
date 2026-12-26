package chat.zurill.android.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

private val MessageLimit.title get() = when (this) {
    MessageLimit.Edit -> R.string.limit_edit_message
    MessageLimit.Delete -> R.string.limit_delete_message
    MessageLimit.Within -> R.string.limit_within_channel
    MessageLimit.Across -> R.string.limit_across_channels
}

private val MessageLimit.scope get() = when (this) {
    MessageLimit.Edit -> R.string.limit_edit_scope
    MessageLimit.Delete -> R.string.limit_delete_scope
    else -> R.string.limit_move_scope
}

private val HistoryAccess.title get() = when (this) {
    HistoryAccess.All -> R.string.history_all_changes
    HistoryAccess.Moves -> R.string.history_moves_only
    HistoryAccess.None -> R.string.history_no_changes
}

private enum class DurationUnit(val seconds: Int, val title: Int, val quantity: Int) {
    Seconds(1, R.string.limit_unit_seconds, R.plurals.message_seconds),
    Minutes(60, R.string.limit_unit_minutes, R.plurals.message_minutes),
    Hours(3600, R.string.limit_unit_hours, R.plurals.message_hours),
    Days(86400, R.string.limit_unit_days, R.plurals.message_days);

    companion object {
        fun forSeconds(value: Int?) = if (value == null) Minutes else entries.last { value % it.seconds == 0 }
    }
}

@Composable
private fun durationText(seconds: Int?): String {
    if (seconds == null) return stringResource(R.string.message_unlimited)
    val unit = DurationUnit.forSeconds(seconds)
    val count = seconds / unit.seconds
    return pluralStringResource(unit.quantity, count, count)
}

@Composable
internal fun RuleChoice(label: String, selected: Boolean, enabled: Boolean, choose: () -> Unit) {
    Row(Modifier.fillMaxWidth().selectable(selected, enabled, Role.RadioButton) { if (!selected) choose() }
        .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        RadioButton(selected, onClick = null, enabled = enabled)
        Text(label, style = type.bodyMedium)
    }
}

@Composable
internal fun MessageSettingsDialog(panel: OrganizationPanel, settings: OrganizationSettings, organization: String, close: () -> Unit) {
    val before = panel.messages ?: return
    val ready = !panel.saving && !panel.loading
    var field by remember(panel.revision, ready) { mutableStateOf<MessageLimit?>(null) }
    var review by remember(panel.revision, ready) { mutableStateOf<MessageSetting?>(null) }
    val limit = field
    val previous = before.seconds[limit]
    var unlimited by remember(limit) { mutableStateOf(previous == null) }
    var unit by remember(limit) { mutableStateOf(DurationUnit.forSeconds(previous)) }
    var input by remember(limit) { mutableStateOf(previous?.div(unit.seconds)?.toString().orEmpty()) }
    val maximum = Int.MAX_VALUE / unit.seconds
    val amount = input.toIntOrNull()?.takeIf { it in 1..maximum }
    val seconds = if (unlimited) null else amount?.times(unit.seconds)
    val change = review
    val scroll = rememberScrollState()
    fun back() {
        if (change != null) review = null else if (limit != null) field = null else if (ready) close()
    }
    AlertDialog(onDismissRequest = ::back, containerColor = palette.surface,
        title = { Text(stringResource(limit?.title ?: R.string.message_rules_title), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(if (change == null && limit == null) scroll else key(change, limit) { rememberScrollState() }),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(organization, style = type.titleMedium)
            if (!ready) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (panel.changed) Text(stringResource(R.string.organization_changed), color = palette.error)
            panel.failed?.let { ProblemText(it) }
            if (change != null) {
                val labels = when (change) {
                    is MessageSetting.Limit -> durationText(before.seconds[change.field]) to durationText(change.seconds)
                    is MessageSetting.Editing -> {
                        Text(stringResource(R.string.message_rules_editing), style = type.titleSmall)
                        stringResource(if (before.editing) R.string.enabled else R.string.disabled) to
                            stringResource(if (change.enabled) R.string.enabled else R.string.disabled)
                    }
                    is MessageSetting.History -> {
                        Text(stringResource(R.string.message_rules_history), style = type.titleSmall)
                        stringResource(before.history.title) to stringResource(change.access.title)
                    }
                }
                Text(stringResource(R.string.default_transition, labels.first, labels.second), style = type.bodyLarge)
                Text(stringResource(when (change) {
                    is MessageSetting.Limit -> change.field.scope
                    is MessageSetting.Editing -> R.string.message_rules_scope
                    is MessageSetting.History -> R.string.history_scope
                }), style = type.bodyMedium, color = palette.onSurfaceVariant)
            } else if (limit != null) {
                Text(stringResource(limit.scope), style = type.bodyMedium, color = palette.onSurfaceVariant)
                Option(unlimited, R.string.message_unlimited, ready) { unlimited = it }
                if (!unlimited) {
                    Field(input, { input = it }, stringResource(R.string.message_limit_amount),
                        keyboard = KeyboardOptions(keyboardType = KeyboardType.Number))
                    if (amount == null && input.isNotEmpty()) Text(stringResource(R.string.message_limit_invalid, maximum), color = palette.error)
                    Column(Modifier.selectableGroup()) {
                        for (choice in DurationUnit.entries) RuleChoice(stringResource(choice.title), choice == unit, ready) { unit = choice }
                    }
                }
            } else {
                Text(stringResource(R.string.message_rules_scope), style = type.bodyMedium, color = palette.onSurfaceVariant)
                Option(before.editing, R.string.message_rules_editing, ready) { review = MessageSetting.Editing(it) }
                HorizontalDivider(color = palette.outlineVariant)
                Text(stringResource(R.string.message_rules_history), style = type.titleMedium)
                Column(Modifier.selectableGroup()) {
                    for (access in HistoryAccess.entries.reversed()) if (access != HistoryAccess.Moves || panel.level >= 358) {
                        RuleChoice(stringResource(access.title), access == before.history, ready) { review = MessageSetting.History(access) }
                    }
                }
                HorizontalDivider(color = palette.outlineVariant)
                Text(stringResource(R.string.message_rules_limits), style = type.titleMedium)
                for (choice in MessageLimit.entries) {
                    if (choice == MessageLimit.Edit && !before.editing) continue
                    Column(Modifier.fillMaxWidth().clickable(enabled = ready, role = Role.Button) { field = choice }
                        .heightIn(min = 48.dp).padding(vertical = 5.dp)) {
                        Text(stringResource(choice.title), style = type.bodyMedium)
                        Text(durationText(before.seconds[choice]), style = type.labelLarge, color = palette.secondary)
                    }
                }
            }
        } }, confirmButton = {
            when {
                change != null -> TextButton({ settings.changeMessageSetting(panel, change) }, enabled = ready) { Text(stringResource(R.string.save)) }
                limit != null -> TextButton({ review = MessageSetting.Limit(limit, seconds) },
                    enabled = ready && (unlimited || amount != null) && previous != seconds) { Text(stringResource(R.string.review_changes)) }
                else -> TextButton(::back, enabled = ready) { Text(stringResource(R.string.back)) }
            }
        }, dismissButton = {
            if (change != null || limit != null) TextButton(::back) { Text(stringResource(R.string.cancel)) }
        })
}
