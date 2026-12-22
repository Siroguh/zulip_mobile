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
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*
import java.time.Instant
import java.time.ZoneId

internal val UserRole.label get() = when (this) {
    UserRole.Owner -> R.string.role_owner
    UserRole.Administrator -> R.string.role_admin
    UserRole.Moderator -> R.string.role_moderator
    UserRole.Member -> R.string.role_member
    UserRole.Guest -> R.string.role_guest
    UserRole.Bot -> R.string.role_bot
    UserRole.Unknown -> null
}

internal val BotKind.typeLabel get() = when (this) {
    BotKind.Generic -> R.string.generic_bot
    BotKind.Incoming -> R.string.incoming_bot
    BotKind.Outgoing -> R.string.outgoing_bot
    BotKind.Embedded -> R.string.embedded_bot
    BotKind.Unknown -> null
}

private val directoryRoles = mapOf(
    UserFilter.People to R.string.all_roles,
    UserFilter.Owners to R.string.owners,
    UserFilter.Administrators to R.string.audience_admins,
    UserFilter.Moderators to R.string.moderators,
    UserFilter.Members to R.string.members_only,
    UserFilter.Guests to R.string.guests,
)

private val UserOrder.label get() = when (this) {
    UserOrder.Name -> R.string.full_name
    UserOrder.Role -> R.string.filter_role
    UserOrder.Email -> R.string.visible_email
    UserOrder.Id -> R.string.profile_user_id
    UserOrder.LastActive -> R.string.profile_last_active
}

@Composable
internal fun botOwnerLabel(panel: UsersPanel, bot: OrganizationUser): String {
    val owner = panel.owner(bot)
    return when {
        bot.system -> stringResource(R.string.system_bot)
        bot.botOwner == null -> stringResource(R.string.no_bot_owner)
        owner == null || owner.person.id in LocalMutedUsers.current -> stringResource(R.string.unknown_bot_owner)
        else -> stringResource(if (owner.active) R.string.bot_owner else R.string.inactive_bot_owner, owner.person.name)
    }
}

@Composable
internal fun UsersDialog(store: WorkspaceStore, me: Long, demo: Boolean, dispatch: (Action) -> Unit) {
    val users = store.users
    val state by users.state.collectAsStateWithLifecycle()
    val panel = state ?: return
    val muted = LocalMutedUsers.current
    var listing by remember(users, panel.initialDirectory) { mutableStateOf(UserListing(panel.initialDirectory ?: DirectoryLink.Active)) }
    val list = rememberLazyListState()
    LaunchedEffect(listing) { list.scrollToItem(0) }
    val member by users.creation.state.collectAsStateWithLifecycle()
    member?.let { state ->
        CreateUserDialog(users.creation, state, panel, demo) { id ->
            listing = UserListing(search = "#$id")
            users.creation.back()
        }
        return
    }
    val setup by users.bots.state.collectAsStateWithLifecycle()
    val embedded by users.embedded.state.collectAsStateWithLifecycle()
    embedded?.let { editor ->
        if (editor.bot.person.id in muted || !panel.canConfigureEmbedded(me, editor.bot))
            LaunchedEffect(editor) { users.embedded.close() }
        else EmbeddedBotDialog(users.embedded, editor, panel.loading)
        return
    }
    val integration by users.integrations.state.collectAsStateWithLifecycle()
    integration?.let { editor ->
        if (editor.bot.person.id in muted) LaunchedEffect(editor) { users.integrations.close() }
        else IntegrationDialog(users, panel, editor, me)
        return
    }
    val export by users.exports.state.collectAsStateWithLifecycle()
    export?.let { review ->
        if (review.bots.any { it.person.id in muted }) LaunchedEffect(review) { users.exports.close() }
        else BotExportDialog(users, panel, review, me)
        return
    }
    setup?.let { current ->
        CreateBotDialog(current, panel, users) { id ->
            listing = UserListing(DirectoryLink.MyBots, search = "#$id")
            users.bots.close()
        }
        return
    }
    panel.edit?.let { editor ->
        if (editor.target.person.id in muted) LaunchedEffect(editor) { users.cancel() }
        else key(editor.target, editor.action) { UserEditor(panel, editor, me, users) }
        return
    }
    panel.managed?.let { user ->
        val actions = panel.actions(me, user)
        AlertDialog(onDismissRequest = users::backFromProfile, containerColor = palette.surface,
            title = { Text(stringResource(if (user.role == UserRole.Bot) R.string.profile_manage_bot else R.string.profile_manage_user)) },
            text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.user_identity, user.person.name, user.person.id), style = type.titleSmall)
                when {
                    panel.loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    panel.problem != null -> {
                        ProblemText(requireNotNull(panel.problem))
                        TextButton(users::open) { Text(stringResource(R.string.retry)) }
                    }
                    actions.isEmpty() || user.person.id in muted -> Text(stringResource(R.string.user_changed), color = palette.error)
                    else -> UserActions(users, panel, me, user, actions) {}
                }
            } }, confirmButton = { TextButton(users::backFromProfile) { Text(stringResource(R.string.back)) } })
        return
    }
    val privacy = if (listing.effectiveOrder == UserOrder.LastActive) store.typing.privacy.collectAsStateWithLifecycle().value else PrivacyState()
    val matches = remember(store, panel.users, muted, listing, me, privacy) {
        panel.results(listing, me, muted, store.availability, privacy)
    }
    // Changing the directory, mutes or privacy must drop the previous flow's rows immediately.
    val results = key(matches) { matches.collectAsStateWithLifecycle(initialValue = null).value }
    val rows = results?.rows.orEmpty()
    AlertDialog(onDismissRequest = users::close, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.organization_users), Modifier.weight(1f), style = type.titleLarge)
            if (!panel.loading) Tool(R.drawable.ms_refresh, stringResource(R.string.refresh), users::open)
        } },
        text = {
            val focus = LocalFocusManager.current
            RefreshList(Modifier.fillMaxWidth(), list, panel.loading, users::open) {
                item {
                    Field(listing.search, { listing = listing.copy(search = it) },
                        stringResource(if (listing.bots) R.string.find_bot else R.string.directory_search), icon = R.drawable.ms_search) {
                        if (listing.search.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { listing = listing.copy(search = "") }
                    }
                    SelectSetting(R.string.directory_list, listing.directory, DirectoryLink.entries, true, { stringResource(it.openLabel) }) {
                        focus.clearFocus()
                        listing = listing.copy(directory = it)
                    }
                    if (listing.bots) {
                        Option(listing.inactive, R.string.inactive_users, true) { focus.clearFocus(); listing = listing.copy(inactiveBots = it) }
                    } else {
                        SelectSetting(R.string.filter_role, listing.role, directoryRoles.keys.toList(), true, { stringResource(directoryRoles.getValue(it)) }) {
                            focus.clearFocus()
                            listing = listing.copy(role = it)
                        }
                        val orders = UserOrder.entries.filter { it != UserOrder.LastActive || listing.directory == DirectoryLink.Active }
                        SelectSetting(R.string.discovery_order, listing.effectiveOrder, orders, true, { stringResource(it.label) }) {
                            focus.clearFocus()
                            listing = listing.copy(order = it)
                        }
                        if (rows.isNotEmpty() && listing.effectiveOrder == UserOrder.LastActive && results?.activity.isNullOrEmpty())
                            Text(stringResource(R.string.directory_no_activity), style = type.bodySmall)
                        if (rows.isNotEmpty() && listing.effectiveOrder == UserOrder.Email && rows.first().visibleEmail == null)
                            Text(stringResource(R.string.directory_no_email), style = type.bodySmall)
                    }
                    if (listing.directory == DirectoryLink.Active && (listing.role == UserFilter.People || listing.role == UserFilter.Members) && users.creation.available(panel)) {
                        TextButton({ focus.clearFocus(); users.creation.open() }) { Text(stringResource(R.string.create_user)) }
                    }
                    if (listing.bots && !listing.inactive && panel.canAddBot(me)) TextButton({
                        focus.clearFocus()
                        users.bots.open()
                    }, enabled = !panel.loading) { Text(stringResource(R.string.add_bot)) }
                    if (listing.directory == DirectoryLink.MyBots && !listing.inactive) {
                        val outgoing = remember(panel, me) { panel.outgoingBots(me) }
                        if (outgoing.isNotEmpty() && outgoing.none { it.person.id in muted }) TextButton({
                            focus.clearFocus()
                            users.exports.open()
                        }, enabled = !panel.loading) { Text(stringResource(R.string.export_botserverrc)) }
                    }
                    if (panel.loading || results == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (muted.isNotEmpty()) Text(stringResource(R.string.hidden_members), style = type.bodySmall)
                }
                panel.problem?.let { error -> item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ProblemText(error, Modifier.weight(1f))
                        TextButton(users::open) { Text(stringResource(R.string.retry)) }
                    }
                } }
                if (!panel.loading && panel.problem == null && results != null && rows.isEmpty()) item { Text(stringResource(R.string.empty)) }
                items(rows, key = { it.person.id }) { user ->
                    val role = (user.botKind?.typeLabel ?: user.role.label)?.let { stringResource(it) }
                    val detail = listOfNotNull(role, if (user.imported) stringResource(R.string.imported_user) else null,
                        user.botRole?.label?.let { stringResource(it) },
                        if (user.deleted) stringResource(R.string.deleted_user) else null,
                        "#${user.person.id}").joinToString(" · ")
                    HorizontalDivider(color = palette.outlineVariant)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).clickable {
                            focus.clearFocus()
                            dispatch(Action.ViewProfile(user.person))
                        }.heightIn(min = 48.dp).padding(vertical = 10.dp)) {
                            Text(user.person.name, style = type.titleSmall, color = palette.onSurface)
                            Text(detail, style = type.bodySmall, color = palette.onSurfaceVariant)
                            user.visibleEmail?.let { Text(it, style = type.bodySmall, color = palette.onSurfaceVariant) }
                            results?.activity?.get(user.person.id)?.let { seconds ->
                                val time = LocalClock.current.global(Instant.ofEpochSecond(seconds).atZone(ZoneId.systemDefault()))
                                Text(stringResource(R.string.user_last_active, time), style = type.bodySmall, color = palette.onSurfaceVariant)
                            }
                            if (user.role == UserRole.Bot) Text(botOwnerLabel(panel, user), style = type.bodySmall, color = palette.onSurfaceVariant)
                        }
                        val actions = panel.actions(me, user)
                        if (actions.isNotEmpty()) Box {
                            var expanded by remember { mutableStateOf(false) }
                            Tool(R.drawable.ms_more_vert, stringResource(R.string.manage_user, user.person.name)) {
                                focus.clearFocus()
                                expanded = true
                            }
                            DropdownMenu(expanded, { expanded = false }, containerColor = palette.surface) {
                                UserActions(users, panel, me, user, actions) { expanded = false }
                            }
                        }
                    }
                }
            }
        }, confirmButton = { TextButton(users::close) { Text(stringResource(R.string.close)) } })
}

@Composable
private fun UserActions(users: OrganizationUsers, panel: UsersPanel, me: Long, user: OrganizationUser,
                        actions: List<UserAction>, dismiss: () -> Unit) {
    for (action in actions) {
        if (action == UserAction.BotKey && panel.canConfigureEmbedded(me, user)) DropdownMenuItem(
            text = { Text(stringResource(R.string.embedded_settings)) }, enabled = !panel.loading,
            onClick = { dismiss(); users.embedded.open(user) })
        if (action == UserAction.BotKey && panel.canIntegrate(me, user)) DropdownMenuItem(
            text = { Text(stringResource(R.string.integration_url)) }, enabled = !panel.loading,
            onClick = { dismiss(); users.integrations.open(user) })
        DropdownMenuItem(text = { Text(stringResource(action.label)) },
            enabled = !panel.loading, onClick = { dismiss(); users.begin(user, action) })
        if (action == UserAction.BotKey && panel.canExport(me, user)) DropdownMenuItem(
            text = { Text(stringResource(R.string.export_zuliprc)) }, enabled = !panel.loading,
            onClick = { dismiss(); users.exports.open(user) })
    }
}
