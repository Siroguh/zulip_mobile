package chat.rill.android.account

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.Problem

@Composable
fun SignIn(session: Session, model: SessionModel) {
    var address by rememberSaveable { mutableStateOf("") }
    val server = session.server
    val password = session.usePassword
    val emailOnly = !password || server?.requiresEmail == true
    var username by remember(server) { mutableStateOf("") }
    // Drop secrets on method and organization changes. Keep them out of saved instance state.
    var secret by remember(server, password) { mutableStateOf("") }
    var reveal by remember(server, password) { mutableStateOf(false) }
    var help by remember { mutableStateOf(false) }
    var leaving by remember(session.savedOrigin) { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    fun submit() {
        focus.clearFocus()
        reveal = false
        when {
            session.savedOrigin != null -> model.restore()
            server == null -> model.discover(address)
            else -> model.signIn(username, secret)
        }
    }
    BackHandler(server != null || session.adding, model::changeServer)

    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val roomy = maxWidth >= 600.dp && maxHeight >= 640.dp
        Column(Modifier.widthIn(max = 520.dp).fillMaxWidth().then(if (roomy) Modifier else Modifier.fillMaxHeight()),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.fillMaxWidth().heightIn(min = 56.dp), contentAlignment = Alignment.Center) {
                if (server != null || session.adding) Box(Modifier.align(Alignment.CenterStart).padding(start = 4.dp)) {
                    Tool(R.drawable.ms_chevron_left, stringResource(R.string.back), model::changeServer)
                }
                Text(stringResource(if (session.adding) R.string.add_account else R.string.sign_in), style = type.titleMedium)
            }
            val scroll = key(server) { rememberScrollState() }
            Column(Modifier.weight(1f, fill = !roomy).fillMaxWidth().verticalScroll(scroll)
                .padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Icon(painterResource(R.drawable.rill_wordmark), stringResource(R.string.app_name), Modifier.size(126.dp, 36.dp))
                val incoming by model.incoming.collectAsStateWithLifecycle()
                incoming?.takeIf { it.text != null }?.let { share ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.share_sign_in), Modifier.weight(1f), style = type.bodyMedium)
                        Tool(R.drawable.ms_close, stringResource(R.string.share_cancel)) { model.dismiss(share) }
                    }
                }
                if (session.savedOrigin != null) {
                    Text(session.savedOrigin, color = palette.onSurfaceVariant)
                    session.accounts.firstOrNull()?.let { Text(it.email, style = type.bodyMedium) }
                    if (session.accounts.size > 1) TextButton({ model.chooseAccounts(true) }, enabled = !session.busy) {
                        Text(stringResource(R.string.switch_account))
                    }
                } else if (server == null) {
                    Text(stringResource(R.string.intro), Modifier.padding(bottom = 10.dp), color = palette.onSurfaceVariant)
                    Field(address, { address = it }, stringResource(R.string.address_hint),
                        label = stringResource(R.string.address), icon = R.drawable.ms_language, enabled = !session.busy,
                        keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                        actions = KeyboardActions(onGo = { submit() }))
                    TextButton({ focus.clearFocus(); model.discover(address, manual = true) }, enabled = !session.busy,
                        contentPadding = PaddingValues(0.dp), shape = control) {
                        Text(stringResource(R.string.use_key), color = palette.secondary)
                    }
                } else {
                    Column {
                        server.name?.let { Text(it, style = type.titleMedium, maxLines = 2) }
                        Text(server.origin, color = palette.onSurfaceVariant, style = type.bodyMedium)
                    }
                    Field(username, { username = it }, stringResource(if (emailOnly) R.string.email_hint else R.string.username_hint),
                        label = stringResource(if (emailOnly) R.string.email else R.string.username),
                        icon = R.drawable.ms_alternate_email, enabled = !session.busy,
                        keyboard = KeyboardOptions(keyboardType = if (emailOnly) KeyboardType.Email else KeyboardType.Text,
                            autoCorrectEnabled = false, imeAction = ImeAction.Next))
                    Column {
                        Field(secret, { secret = it }, stringResource(if (password) R.string.password_hint else R.string.key_hint),
                            label = stringResource(if (password) R.string.password else R.string.key),
                            icon = R.drawable.ms_key, enabled = !session.busy,
                            keyboard = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                            actions = KeyboardActions(onDone = { submit() }),
                            transformation = if (reveal) VisualTransformation.None else PasswordVisualTransformation()) {
                            val label = if (password) {
                                if (reveal) R.string.hide_password else R.string.show_password
                            } else if (reveal) R.string.hide_key else R.string.show_key
                            Tool(if (reveal) R.drawable.ms_visibility_off else R.drawable.ms_visibility,
                                stringResource(label)) { reveal = !reveal }
                        }
                        if (!password) TextButton({ help = true }, contentPadding = PaddingValues(0.dp), shape = control) {
                            Text(stringResource(R.string.find_key), style = type.labelMedium, color = palette.secondary)
                        }
                    }
                    if (password) Text(stringResource(R.string.password_note), style = type.bodySmall, color = palette.onSurfaceVariant)
                }
            }
            Column(Modifier.padding(horizontal = 24.dp).padding(top = 12.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                session.problem?.let {
                    if (password && it == Problem.Credentials) Text(stringResource(R.string.password_error),
                        style = type.bodyMedium, color = palette.error)
                    else ProblemText(it)
                }
                val label = when {
                    session.busy -> R.string.signing_in
                    session.savedOrigin != null -> R.string.retry
                    server == null -> R.string.continue_label
                    else -> R.string.sign_in
                }
                ActionButton(stringResource(label), enabled = !session.busy, onClick = ::submit)
                if (session.savedOrigin != null) {
                    ActionButton(stringResource(R.string.sign_out), !session.busy, secondary = true, onClick = {
                        if (session.accounts.isEmpty()) model.signOut() else leaving = true
                    })
                } else if (server == null && !session.adding) {
                    ActionButton(stringResource(R.string.demo), !session.busy, secondary = true, onClick = model::demo)
                } else if (server?.password == true) {
                    ActionButton(stringResource(if (password) R.string.use_key else R.string.use_password), !session.busy,
                        secondary = true, onClick = { focus.clearFocus(); model.switchMethod() })
                }
            }
        }
    }
    if (leaving) session.accounts.firstOrNull()?.let { target ->
        ConfirmSignOut(target, { leaving = false }) { leaving = false; model.signOut() }
    }
    if (help) AlertDialog(onDismissRequest = { help = false }, containerColor = palette.surface,
        title = { Text(stringResource(R.string.find_key), style = type.titleLarge) },
        text = { Text(stringResource(R.string.key_help), style = type.bodyLarge) },
        confirmButton = { TextButton({ help = false }) { Text(stringResource(R.string.close)) } })
}
