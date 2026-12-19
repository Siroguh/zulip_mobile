package chat.rill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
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

internal val UserRole.label get() = when (this) {
    UserRole.Owner -> R.string.role_owner
    UserRole.Administrator -> R.string.role_admin
    UserRole.Moderator -> R.string.role_moderator
    UserRole.Member -> R.string.role_member
    UserRole.Guest -> R.string.role_guest
    UserRole.Bot -> R.string.role_bot
    UserRole.Unknown -> null
}

private val UserFilter.label get() = when (this) {
    UserFilter.People -> R.string.all_people
    UserFilter.Owners -> R.string.owners
    UserFilter.Administrators -> R.string.audience_admins
    UserFilter.Moderators -> R.string.moderators
    UserFilter.Members -> R.string.members_only
    UserFilter.Guests -> R.string.guests
    UserFilter.Bots -> R.string.all_bots
    UserFilter.MyBots -> R.string.my_bots
}

@Composable
internal fun UsersDialog(users: OrganizationUsers, me: Long, dispatch: (Action) -> Unit) {
    val state by users.state.collectAsStateWithLifecycle()
    val panel = state ?: return
    val muted = LocalMutedUsers.current
    var search by remember { mutableStateOf("") }
    var inactive by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf(UserFilter.People) }
    val results = remember(panel.users, muted, search, inactive, filter) { panel.matching(filter, inactive, search, me, muted) }
    AlertDialog(onDismissRequest = users::close, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(R.string.organization_users), style = type.titleLarge) },
        text = {
            val focus = LocalFocusManager.current
            val list = rememberLazyListState()
            LaunchedEffect(filter, inactive, search) { list.scrollToItem(0) }
            LazyColumn(Modifier.fillMaxWidth(), state = list) {
                item {
                    Field(search, { search = it }, stringResource(R.string.find_user), icon = R.drawable.ms_search) {
                        if (search.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { search = "" }
                    }
                    SelectSetting(R.string.filter_role, filter, UserFilter.entries, true, { stringResource(it.label) }) {
                        focus.clearFocus()
                        filter = it
                    }
                    Option(inactive, R.string.inactive_users, true) { focus.clearFocus(); inactive = it }
                    if (panel.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (muted.isNotEmpty()) Text(stringResource(R.string.hidden_members), style = type.bodySmall)
                }
                panel.problem?.let { error -> item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ProblemText(error, Modifier.weight(1f))
                        TextButton(users::open) { Text(stringResource(R.string.retry)) }
                    }
                } }
                if (!panel.loading && panel.problem == null && results.isEmpty()) item { Text(stringResource(R.string.empty)) }
                items(results, key = { it.person.id }) { user ->
                    val role = user.role.label?.let { stringResource(it) }
                    val detail = listOfNotNull(role, if (user.imported) stringResource(R.string.imported_user) else null,
                        "#${user.person.id}").joinToString(" · ")
                    GroupRow(user.person.name, detail) {
                        focus.clearFocus()
                        dispatch(Action.ViewProfile(user.person))
                    }
                }
            }
        }, confirmButton = { TextButton(users::close) { Text(stringResource(R.string.close)) } })
}
