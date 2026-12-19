package chat.rill.android.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*

private enum class Picker(val title: Int) { Service(R.string.integration), Destination(R.string.notify_where), Events(R.string.trigger_events) }

@Composable
internal fun IntegrationDialog(users: OrganizationUsers, panel: UsersPanel, editor: IntegrationPanel, me: Long) {
    val store = users.integrations
    val clipboard = LocalClipboard.current
    val bot = editor.bot
    val form = editor.form
    val catalog = editor.catalog
    val allowed = panel.canIntegrate(me, bot)
    val busy = panel.loading || editor.loading || editor.copying
    val direct = stringResource(if (bot.botOwner == me) R.string.notify_me else R.string.notify_owner)
    var picker by remember { mutableStateOf<Picker?>(null) }
    val page = picker.takeIf { allowed && catalog != null && (it == Picker.Service || form != null) }
    val scroll = rememberScrollState()
    fun back() { if (page == null) store.close() else picker = null }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { store.close() }
    AlertDialog(onDismissRequest = ::back, containerColor = palette.surface, modifier = Modifier.safeDrawingPadding(),
        properties = DialogProperties(decorFitsSystemWindows = false, securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(stringResource(page?.title ?: R.string.integration_url), style = type.titleLarge) },
        text = {
            val focus = LocalFocusManager.current
            val keyboard = LocalSoftwareKeyboardController.current
            fun select(next: Picker?) { focus.clearFocus(); keyboard?.hide(); picker = next }
            val error = panel.problem
            when {
                error != null -> Column { ProblemText(error); TextButton(users::open) { Text(stringResource(R.string.retry)) } }
                !allowed -> Text(stringResource(R.string.user_changed), color = palette.error)
                page != null && catalog != null -> key(page) {
                    IntegrationPicker(page, catalog, form, direct, !busy, store::edit) { select(null) }
                }
                else -> Column(Modifier.fillMaxWidth().verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.user_identity, bot.person.name, bot.person.id), style = type.titleSmall)
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    editor.problem?.let {
                        if (it == Problem.Storage) Text(stringResource(R.string.copy_error), color = palette.error) else ProblemText(it)
                        if (catalog == null) TextButton(store::reload) { Text(stringResource(R.string.retry)) }
                    }
                    if (editor.changed) Text(stringResource(R.string.integration_changed), color = palette.error)
                    if (catalog != null) {
                        if (catalog.items.isEmpty()) Text(stringResource(R.string.no_integrations)) else {
                            Text(stringResource(R.string.integration_private), style = type.bodyMedium)
                            Choice(Picker.Service, form?.integration?.label ?: stringResource(R.string.choose_integration), !busy, ::select)
                            if (form != null) {
                                Choice(Picker.Destination, when {
                                    form.mapping -> stringResource(R.string.match_channels)
                                    else -> form.channel?.let { "#${it.channel.name}" } ?: direct
                                }, !busy, ::select)
                                IntegrationFields(form, catalog.topicLimit, !busy, store::edit, ::select)
                            }
                        }
                    }
                }
            }
        }, confirmButton = {
            val keyboard = LocalSoftwareKeyboardController.current
            val focus = LocalFocusManager.current
            if (page == null && allowed && catalog != null && form != null) TextButton({
                keyboard?.hide(); focus.clearFocus()
                store.copyUrl { clipboard.copySensitive(it) }
            }, enabled = !busy && form.valid(catalog)) { Text(stringResource(if (editor.copied) R.string.url_copied else R.string.copy_url)) }
            else if (page == Picker.Events) TextButton(::back) { Text(stringResource(R.string.done)) }
        }, dismissButton = {
            if (page != Picker.Events) TextButton(::back) { Text(stringResource(if (page == null) R.string.close else R.string.back)) }
        })
}

@Composable
private fun Choice(page: Picker, value: String, enabled: Boolean, choose: (Picker) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled) { choose(page) }.heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(page.title), style = type.titleSmall)
            Text(value, style = type.bodyMedium, color = palette.onSurfaceVariant)
        }
        Symbol(R.drawable.ms_chevron_right)
    }
}

@Composable
private fun IntegrationFields(form: IntegrationForm, limit: Int, enabled: Boolean, edit: (IntegrationForm) -> Unit, choose: (Picker) -> Unit) {
    if (form.generalOnly) Text(stringResource(R.string.general_only), style = type.bodyMedium)
    else if (!form.direct && !form.mapping) {
        val modes = IntegrationTopic.entries.filter { it != IntegrationTopic.SlackChannels || form.integration.name == "slack" }
        SelectSetting(R.string.integration_topics, form.mode, modes, enabled, { stringResource(when (it) {
            IntegrationTopic.Automatic -> R.string.topic_auto
            IntegrationTopic.Single -> R.string.topic_single
            IntegrationTopic.SlackChannels -> R.string.topic_slack
        }) }) { edit(form.copy(mode = it, topic = "")) }
    }
    if (form.mode == IntegrationTopic.Single && !form.generalOnly) {
        Field(form.topic, { edit(form.copy(topic = it)) }, stringResource(R.string.topic_name), enabled = enabled)
        if (form.requiresTopic && form.topic.isBlank()) Text(stringResource(R.string.topic_needed), style = type.bodySmall, color = palette.error)
        if (form.topic.codePointCount(0, form.topic.length) > limit) Text(stringResource(R.string.topic_too_long, limit), style = type.bodySmall, color = palette.error)
    }
    if (form.integration.events.isNotEmpty()) {
        Choice(Picker.Events, form.events?.let { stringResource(R.string.events_count, it.size) }
            ?: stringResource(R.string.all_events), enabled, choose)
        if (form.events?.isEmpty() == true) Text(stringResource(R.string.choose_events), style = type.bodySmall, color = palette.error)
    }
    for (option in form.integration.options) {
        val value = form.values[option.key]
        when (option.field) {
            IntegrationField.Mapping -> Unit
            IntegrationField.Branches -> {
                Option(value != null, R.string.filter_branches, enabled) { edit(form.value(option.key, if (it) "main" else null)) }
                if (value != null) {
                    Field(value, { edit(form.value(option.key, it)) }, "main, release", label = stringResource(R.string.branch_list), enabled = enabled)
                    if (!form.validBranches) Text(stringResource(R.string.branch_invalid), style = type.bodySmall, color = palette.error)
                }
            }
            IntegrationField.Check, IntegrationField.Checked -> Option(value == "true", option.label, enabled) { edit(form.value(option.key, it.toString())) }
            IntegrationField.Text -> Field(value.orEmpty(), { edit(form.value(option.key, it)) }, option.label, label = option.label, enabled = enabled)
        }
    }
}

@Composable
private fun IntegrationPicker(page: Picker, catalog: IntegrationCatalog, form: IntegrationForm?, direct: String, enabled: Boolean,
                              edit: (IntegrationForm) -> Unit, done: () -> Unit) {
    var query by remember { mutableStateOf("") }
    val list = rememberLazyListState()
    LaunchedEffect(query) { list.scrollToItem(0) }
    fun select(next: IntegrationForm) { edit(next); done() }
    Column(Modifier.fillMaxWidth()) {
        Field(query, { query = it }, stringResource(R.string.search), icon = R.drawable.ms_search) {
            if (query.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { query = "" }
        }
        LazyColumn(state = list) {
            when (page) {
                Picker.Service -> {
                    val results = catalog.items.filter { it.label.contains(query, true) || it.name.contains(query, true) }
                    if (results.isEmpty()) item { Text(stringResource(R.string.empty)) }
                    items(results, key = { it.name }) { item ->
                        PickerRow(item.label, enabled) { select(if (form?.integration == item) form else IntegrationForm(item)) }
                    }
                }
                Picker.Destination -> if (form != null) {
                    if (query.isBlank()) item {
                        PickerRow(direct, enabled) { select(form.destination(null)) }
                        if (form.integration.mapping) PickerRow(stringResource(R.string.match_channels), enabled) { select(form.destination(null, true)) }
                    }
                    val results = catalog.channels.filter { it.channel.name.contains(query.removePrefix("#"), true) }
                    if (results.isEmpty() && query.isNotBlank()) item { Text(stringResource(R.string.empty)) }
                    items(results, key = { it.channel.id }) { channel -> PickerRow("#${channel.channel.name}", enabled) {
                        select(if (form.channel == channel) form else form.destination(channel))
                    } }
                }
                Picker.Events -> if (form != null) {
                    val all = form.integration.events
                    val selected = form.events ?: all.toSet()
                    item { Row {
                        TextButton({ edit(form.copy(events = null)) }, enabled = enabled) { Text(stringResource(R.string.all_events)) }
                        TextButton({ edit(form.copy(events = emptySet())) }, enabled = enabled) { Text(stringResource(R.string.clear_events)) }
                    } }
                    val results = all.filter { it.contains(query, true) }
                    if (results.isEmpty()) item { Text(stringResource(R.string.empty)) }
                    items(results, key = { it }) { event -> Option(event in selected, event, enabled) {
                        edit(form.copy(events = if (it) selected + event else selected - event))
                    } }
                }
            }
        }
    }
}

@Composable
private fun PickerRow(label: String, enabled: Boolean, choose: () -> Unit) {
    Box(Modifier.fillMaxWidth().clickable(enabled, onClick = choose).heightIn(min = 48.dp), contentAlignment = Alignment.CenterStart) {
        Text(label, style = type.bodyLarge)
    }
}
