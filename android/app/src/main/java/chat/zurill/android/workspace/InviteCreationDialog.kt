package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import chat.zurill.android.R
import chat.zurill.android.account.LOCAL_WORKSPACES
import chat.zurill.android.ui.*
import chat.zurill.core.*

private val InvitePeriod.label get() = when (this) {
    InvitePeriod.Default -> R.string.organization_default
    InvitePeriod.Hour -> R.string.invite_hour
    InvitePeriod.Day -> R.string.invite_day
    InvitePeriod.Week -> R.string.invite_week
    InvitePeriod.Month -> R.string.invite_month
    InvitePeriod.Custom -> R.string.invite_custom
    InvitePeriod.Never -> R.string.invite_no_expiry
}

private val InviteWelcome.label get() = when (this) {
    InviteWelcome.Default -> R.string.organization_default
    InviteWelcome.None -> R.string.invite_no_welcome
    InviteWelcome.Custom -> R.string.invite_custom_welcome
}

@Composable
internal fun InviteCreationDialog(panel: InviteSetup, store: InviteCreation, demo: Boolean) {
    val input = panel.input
    val delivery = panel.delivery
    val email = input.method == InviteMethod.Email
    val options = panel.options
    val scroll = rememberScrollState()
    LaunchedEffect(panel.problem, panel.delivery, panel.changed) {
        if (panel.problem != null || panel.delivery != null || panel.changed) scroll.scrollTo(0)
    }
    var picker by remember { mutableStateOf<Int?>(null) }
    val enabled = !panel.saving && !panel.loading
    val created = panel.created
    if (options != null && !panel.reviewing && !panel.finished) when (picker) {
        R.string.channels -> {
            InvitePicker(R.string.channels, R.string.filter_channels, options.channels, input.channels, enabled,
                { "#${it.channel.name}" }, { if (it.channel.private) stringResource(R.string.private_channel) else null },
                { picker = null }) { store.edit(input.copy(channels = it)) }
            return
        }
        R.string.user_groups -> {
            InvitePicker(R.string.user_groups, R.string.filter_groups, options.groups, input.groups, enabled,
                { it.name }, { null }, { picker = null }) { store.edit(input.copy(groups = it)) }
            return
        }
    }
    val title = when {
        created != null -> R.string.invite_created_link
        panel.delivery?.sent == true -> R.string.invite_results
        panel.reviewing -> R.string.review_invitation
        else -> R.string.new_invitation
    }
    AlertDialog(onDismissRequest = store::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(title), style = type.titleLarge) },
        text = {
            val focus = LocalFocusManager.current
            Column(Modifier.fillMaxWidth().verticalScroll(if (panel.reviewing) rememberScrollState() else scroll),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!enabled) LinearProgressIndicator(Modifier.fillMaxWidth())
                panel.problem?.let { ProblemText(it) }
                when {
                    created != null -> Text(stringResource(R.string.invite_ready, created.key.id))
                    panel.uncertain -> Text(stringResource(if (email) R.string.invite_email_uncertain else R.string.invite_uncertain))
                    delivery?.sent == true -> DeliveryReport(input, delivery, demo)
                    options == null -> Unit
                    options.roles.isEmpty() -> Text(stringResource(R.string.invite_denied))
                    panel.reviewing -> InviteSummary(input, options, demo)
                    else -> {
                        panel.delivery?.let { DeliveryReport(input, it, demo) }
                        if (panel.changed) Text(stringResource(R.string.invite_options_changed), color = palette.error)
                        InviteDestination(input, options, enabled, store::edit)
                        SelectSetting(R.string.invite_role, input.role, options.roles, enabled, { stringResource(requireNotNull(it.label)) }) {
                            store.edit(input.copy(role = it, defaults = it != UserRole.Guest && (input.defaults || input.role == UserRole.Guest)))
                        }
                        if (input.role !in options.roles) Text(stringResource(R.string.invite_options_changed), color = palette.error)
                        SelectSetting(R.string.invite_expiration, input.period, InvitePeriod.entries, enabled, { stringResource(it.label) }) {
                            store.edit(input.copy(period = it))
                        }
                        if (input.period == InvitePeriod.Custom) {
                            Field(input.customMinutes, { store.edit(input.copy(customMinutes = it)) }, stringResource(R.string.invite_minutes),
                                keyboard = KeyboardOptions(keyboardType = KeyboardType.Number), enabled = enabled)
                            if (!input.validPeriod) Text(stringResource(R.string.invite_period_error), color = palette.error)
                        }
                        if (input.role != UserRole.Guest) Option(input.defaults, R.string.invite_defaults, enabled) {
                            store.edit(input.copy(defaults = it))
                        }
                        if (input.defaults) DefaultInviteChannels(options)
                        if (options.channels.isNotEmpty() || input.channels.isNotEmpty()) {
                            ActionButton(stringResource(R.string.invite_channels, input.channels.size), enabled, secondary = true) {
                                focus.clearFocus(); picker = R.string.channels
                            }
                            if (input.channels.any { it !in options.channels }) Text(stringResource(R.string.invite_remove_unavailable), color = palette.error)
                        }
                        if (options.groups.isNotEmpty() || input.groups.isNotEmpty()) {
                            ActionButton(stringResource(R.string.invite_groups, input.groups.size), enabled, secondary = true) {
                                focus.clearFocus(); picker = R.string.user_groups
                            }
                            if (input.groups.any { it !in options.groups }) Text(stringResource(R.string.invite_remove_unavailable), color = palette.error)
                        }
                        if (options.welcome || input.welcome != InviteWelcome.Default) {
                            SelectSetting(R.string.invite_welcome, input.welcome, if (options.welcome) InviteWelcome.entries else listOf(InviteWelcome.Default),
                                enabled, { stringResource(it.label) }) { store.edit(input.copy(welcome = it)) }
                            if (input.welcome == InviteWelcome.Custom) {
                                Field(input.text, { store.edit(input.copy(text = it)) }, stringResource(R.string.invite_welcome_hint),
                                    maxLines = 5, enabled = enabled && options.welcome)
                                DraftPreview(input.text, widgets = false)
                                if (input.length > 8000) LengthError(8000)
                            }
                        }
                    }
                }
            }
        }, confirmButton = {
            val focus = LocalFocusManager.current
            when {
                created != null -> TextButton(store::viewLink) { Text(stringResource(R.string.review_link)) }
                panel.finished -> TextButton(store::back) { Text(stringResource(R.string.invitations)) }
                options == null && panel.problem != null -> TextButton(store::open) { Text(stringResource(R.string.retry)) }
                panel.reviewing -> TextButton(store::submit, enabled = panel.ready) {
                    Text(stringResource(when {
                        !email -> R.string.create_invite_link
                        LOCAL_WORKSPACES && demo -> R.string.invite_simulate
                        else -> R.string.send_invites
                    }))
                }
                !options?.roles.isNullOrEmpty() -> TextButton({ focus.clearFocus(); store.review() }, enabled = panel.ready) {
                    Text(stringResource(R.string.review_invitation))
                }
            }
        }, dismissButton = {
            if (!panel.finished || created != null) TextButton(store::back, enabled = !panel.saving) {
                Text(stringResource(if (panel.reviewing || created != null) R.string.back else R.string.cancel))
            }
        })
}

@Composable
private fun InviteDestination(input: NewInvite, options: InviteOptions, enabled: Boolean, edit: (NewInvite) -> Unit) {
    val focus = LocalFocusManager.current
    val method = input.method
    val available = method in options.methods
    if (!available || options.methods.size > 1) {
        SelectSetting(R.string.invite_method, method, options.methods, enabled, {
            stringResource(if (it == InviteMethod.Link) R.string.reusable_invite else R.string.invite_email)
        }) {
            focus.clearFocus()
            edit(input.copy(method = it))
        }
        if (!available) Text(stringResource(R.string.invite_select_method), color = palette.error)
    } else Text(stringResource(if (method == InviteMethod.Link) R.string.reusable_invite else R.string.invite_email), style = type.titleSmall)
    if (method == InviteMethod.Email && available) {
        Field(input.addresses, { edit(input.copy(addresses = it)) }, stringResource(R.string.invite_recipients),
            keyboard = KeyboardOptions(keyboardType = KeyboardType.Email), maxLines = 4, enabled = enabled)
        val invalid = input.addresses.isNotEmpty() && !input.validAddresses
        Text(stringResource(if (invalid) R.string.invite_invalid_email else R.string.invite_separators),
            style = type.bodySmall, color = if (invalid) palette.error else palette.onSurfaceVariant)
        if (options.notifyChoice) Option(input.notify, R.string.invite_notify_me, enabled) { edit(input.copy(notify = it)) }
    }
}

@Composable
private fun DeliveryReport(input: NewInvite, result: InviteDelivery, demo: Boolean) {
    if (result.sent) {
        Text(stringResource(if (LOCAL_WORKSPACES && demo) R.string.invite_simulated else R.string.invite_accepted), style = type.titleSmall)
        Text((input.recipients - result.rejected.toSet()).joinToString("\n"))
    } else Text(stringResource(when (result.limit) {
        InviteLimit.Daily -> R.string.invite_daily_limit
        InviteLimit.Licenses -> R.string.invite_license_limit
        null -> R.string.invite_rejected
    }), color = palette.error)
    if (result.rejected.isNotEmpty()) {
        Text(stringResource(if (result.sent) R.string.invite_existing else R.string.invite_check), style = type.titleSmall)
        for (address in result.rejected) Text(if (address in result.inactive) stringResource(R.string.invite_inactive, address) else address)
    }
}

@Composable
private fun DefaultInviteChannels(options: InviteOptions) {
    Text(options.defaults.joinToString { "#${it.name}" }.ifEmpty { stringResource(R.string.invite_no_defaults) }, style = type.bodySmall)
}

@Composable
private fun InviteSummary(input: NewInvite, options: InviteOptions, demo: Boolean) {
    val role = stringResource(requireNotNull(input.role.label))
    if (input.method == InviteMethod.Email) {
        Text(stringResource(R.string.invite_email_access, role), style = type.titleSmall)
        if (LOCAL_WORKSPACES && demo) Text(stringResource(R.string.invite_simulation_note))
        Text(input.recipients.joinToString("\n"))
        Text(stringResource(if (input.notify) R.string.invite_notify_me else R.string.invite_no_notification))
    } else Text(stringResource(R.string.invite_link_access, role), style = type.titleSmall)
    if (input.role == UserRole.Administrator || input.role == UserRole.Owner) Text(stringResource(R.string.invite_elevated), color = palette.error)
    val period = if (input.period == InvitePeriod.Custom) stringResource(R.string.invite_minutes_count, requireNotNull(input.minutes))
        else stringResource(input.period.label)
    Text(stringResource(R.string.invite_duration, period))
    if (input.defaults) {
        Text(stringResource(R.string.invite_defaults))
        DefaultInviteChannels(options)
    }
    if (input.channels.isNotEmpty()) Text(stringResource(R.string.invite_channels, input.channels.size), style = type.titleSmall)
    for (row in input.channels) {
        Text("#${row.channel.name}")
        if (row.channel.private) Text(stringResource(R.string.private_channel) + " · " +
            stringResource(if (row.sharedHistory) R.string.shared_history else R.string.no_history), color = palette.error)
    }
    if (!input.defaults && input.channels.isEmpty()) Text(stringResource(R.string.invite_no_channels))
    if (input.groups.isNotEmpty()) {
        Text(stringResource(R.string.invite_groups, input.groups.size), style = type.titleSmall)
        Text(input.groups.joinToString { it.name })
        Text(stringResource(R.string.invite_group_access), style = type.bodySmall)
    }
    if (options.welcome) {
        Text(stringResource(R.string.invite_welcome), style = type.titleSmall)
        val message = input.message
        if (message.isNullOrEmpty()) Text(stringResource(input.welcome.label))
        else MarkdownReview(message, widgets = false, sourceToggle = true)
    }
}

@Composable
private fun <T> InvitePicker(title: Int, hint: Int, choices: List<T>, selected: Set<T>, enabled: Boolean,
                             name: (T) -> String, detail: @Composable (T) -> String?, back: () -> Unit, save: (Set<T>) -> Unit) {
    var query by remember { mutableStateOf("") }
    var selection by remember { mutableStateOf(selected) }
    val available = remember(choices) { choices.toSet() }
    val rows = remember(choices, selected, query) { ((selected - available) + choices).filter { name(it).contains(query.trim(), true) } }
    val list = rememberLazyListState()
    LaunchedEffect(query) { list.scrollToItem(0) }
    AlertDialog(onDismissRequest = back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(title), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Field(query, { query = it }, stringResource(hint), icon = R.drawable.ms_search) {
                if (query.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { query = "" }
            }
            LazyColumn(state = list) {
                if (rows.isEmpty()) item { Text(stringResource(R.string.no_matches)) }
                items(rows) { row ->
                    val note = if (row in available) detail(row) else stringResource(R.string.invite_unavailable)
                    Option(row in selection, listOfNotNull(name(row), note).joinToString(" · "), enabled && (row in available || row in selection)) {
                        selection = if (it) selection + row else selection - row
                    }
                }
            }
        } }, confirmButton = {
            TextButton({ save(selection); back() }, enabled = enabled && available.containsAll(selection)) { Text(stringResource(R.string.done)) }
        }, dismissButton = { TextButton(back) { Text(stringResource(R.string.cancel)) } })
}
