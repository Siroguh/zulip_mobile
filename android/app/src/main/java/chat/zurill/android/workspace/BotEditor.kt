package chat.zurill.android.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun BotUsernameField(input: String, domain: String, enabled: Boolean, change: (String) -> Unit) {
    Field(input, change, stringResource(R.string.bot_username_hint), label = stringResource(R.string.bot_username), enabled = enabled,
        keyboard = KeyboardOptions(keyboardType = KeyboardType.Email, autoCorrectEnabled = false))
    if (input.isBlank()) Text("…-bot@$domain", style = type.bodyMedium)
    else if (!validBotUsername(input.trim())) Text(stringResource(R.string.bot_username_invalid), style = type.bodySmall, color = palette.error)
    else Text("${input.trim()}-bot@$domain", style = type.bodyMedium)
}

@Composable
internal fun BotOwnerDialog(panel: UsersPanel, editor: UserEdit, allowed: Boolean, users: OrganizationUsers) {
    val bot = editor.target
    val muted = LocalMutedUsers.current
    var query by remember { mutableStateOf("") }
    var selection by remember { mutableStateOf<OrganizationUser?>(null) }
    val owner = selection
    val enabled = allowed && !editor.saving && !panel.loading
    val valid = owner != null && panel.current(owner) && owner.person.id !in muted
    val results = remember(panel.users, muted, query) {
        val search = query.trim()
        panel.users.filter { it.canOwn(bot) && it.person.id !in muted &&
            (it.person.name.contains(search, true) || it.person.id.toString() == search.removePrefix("#")) }
    }
    fun back() {
        if (editor.saving) return
        if (owner == null || !allowed) users.cancel() else selection = null
    }
    AlertDialog(onDismissRequest = ::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(R.string.change_bot_owner), style = type.titleLarge) },
        text = {
            val focus = LocalFocusManager.current
            val keyboard = LocalSoftwareKeyboardController.current
            val list = rememberLazyListState()
            LaunchedEffect(query, owner) { list.scrollToItem(0) }
            LazyColumn(Modifier.fillMaxWidth(), state = list) {
                item { Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.user_identity, bot.person.name, bot.person.id), style = type.titleSmall)
                    Text(botOwnerLabel(panel, bot), style = type.bodyMedium)
                    if (panel.loading || editor.saving) LinearProgressIndicator(Modifier.fillMaxWidth())
                    editor.problem?.let { ProblemText(it) }
                    val problem = panel.problem
                    when {
                        problem != null -> {
                            ProblemText(problem)
                            TextButton(users::open) { Text(stringResource(R.string.retry)) }
                        }
                        !allowed || owner != null && !valid -> Text(stringResource(R.string.user_changed), color = palette.error)
                        owner == null -> Field(query, { query = it }, stringResource(R.string.find_user), icon = R.drawable.ms_search)
                        else -> {
                            Text(stringResource(R.string.new_bot_owner, owner.person.name, owner.person.id), style = type.titleSmall)
                            Text(stringResource(R.string.bot_owner_note))
                            Text(stringResource(if (panel.level >= 359) R.string.bot_channels_kept else R.string.bot_channels_removed))
                        }
                    }
                } }
                if (owner == null && allowed) {
                    if (results.isEmpty()) item { Text(stringResource(R.string.empty)) }
                    items(results, key = { it.person.id }) { row ->
                        Text(stringResource(R.string.user_identity, row.person.name, row.person.id),
                            Modifier.fillMaxWidth().clickable(enabled) {
                                keyboard?.hide()
                                focus.clearFocus()
                                selection = row
                            }.heightIn(min = 48.dp).padding(vertical = 12.dp), style = type.bodyLarge)
                        HorizontalDivider(color = palette.outlineVariant)
                    }
                }
            }
        }, confirmButton = {
            if (owner != null && allowed) TextButton({ users.save(BotEdit.Owner(owner)) }, enabled = enabled && valid) {
                Text(stringResource(R.string.change_bot_owner))
            }
        }, dismissButton = { TextButton(::back, enabled = !editor.saving) {
            Text(stringResource(if (owner == null || !allowed) R.string.cancel else R.string.back))
        } })
}
