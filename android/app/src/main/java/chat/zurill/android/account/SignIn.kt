package chat.zurill.android.account

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.openBrowser
import chat.zurill.android.ui.*
import chat.zurill.android.workspace.LegalLink
import chat.zurill.core.Problem
import chat.zurill.core.SpectatorClient
import chat.zurill.server.AccountPage
import chat.zurill.server.LoginServer

@Composable
fun SignIn(session: Session, model: SessionModel) {
    // Pasted invitation links may contain a private token. Never put raw input in saved state.
    var address by rememberSaveable(stateSaver = Saver<String, String>(save = { AccountPage.join(it)?.origin.orEmpty() }, restore = { it })) {
        mutableStateOf("")
    }
    val server = session.server
    var visitor by remember(server, session.workspace, session.adding, session.busy, session.choosing) {
        mutableStateOf<SpectatorClient?>(null)
    }
    visitor?.let { client ->
        SpectatorScreen(client) { visitor = null }
        return
    }
    var setup by remember(server) { mutableStateOf<SetupRequest?>(null) }
    val restoring = session.savedOrigin != null && !session.recovering
    val password = server?.password == true && !session.useKey
    val browser = session.browserProvider
    val context = LocalContext.current
    val emailOnly = !password || server.requiresEmail
    var username by remember(server) { mutableStateOf("") }
    // Drop secrets on method and organization changes. Keep them out of saved instance state.
    var secret by remember(server, password, browser, session.jwtDialog) { mutableStateOf("") }
    var reveal by remember(server, password, browser, session.jwtDialog) { mutableStateOf(false) }
    var help by remember { mutableStateOf(false) }
    var leaving by remember(session.savedOrigin) { mutableStateOf(false) }
    var reading by remember(session.offline) { mutableStateOf(false) }
    if (reading && session.offline != null && !session.busy) {
        val account = session.accounts.firstOrNull() ?: return
        OfflineDialog(session.offline, session.offlineReplies, "${account.email} · ${account.id.origin.removePrefix("https://")}",
            files = session.offlineFiles, organization = account.id.origin.removePrefix("https://")) { reading = false }
        return
    }
    val focus = LocalFocusManager.current
    val incompleteInvite = AccountPage.resemblesInvitation(address)
    if (incompleteInvite) LifecycleEventEffect(Lifecycle.Event.ON_STOP) { address = "" }
    fun enterAddress(value: String) {
        val invite = AccountPage.invitation(value)
        if (invite == null) address = value else {
            focus.clearFocus()
            address = AccountPage.join(address)?.origin.orEmpty()
            setup = SetupRequest(Setup.Invite, invite)
        }
    }
    fun beginSetup(action: Setup? = null) {
        focus.clearFocus()
        reveal = false
        setup = SetupRequest(action)
    }
    fun submit() {
        focus.clearFocus()
        reveal = false
        when {
            restoring -> model.restore()
            server == null -> if (!incompleteInvite) model.discover(address)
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
                Text(stringResource(when {
                    session.recovering -> R.string.sign_in_again
                    session.adding -> R.string.add_account
                    else -> R.string.sign_in
                }), style = type.titleMedium)
                if (server == null && !restoring && !session.busy) Box(Modifier.align(Alignment.CenterEnd)) {
                    AppLanguage(compact = true)
                }
            }
            val scroll = key(server) { rememberScrollState() }
            Column(Modifier.weight(1f, fill = !roomy).fillMaxWidth().verticalScroll(scroll)
                .padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) content@{
                Column {
                    Icon(painterResource(R.drawable.zurill_wordmark), stringResource(R.string.app_name))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(stringResource(R.string.legal_independent), Modifier.align(Alignment.CenterVertically),
                            style = type.bodySmall, color = palette.onSurfaceVariant)
                        LegalLink { focus.clearFocus(); reveal = false }
                    }
                }
                val incoming by model.incoming.collectAsStateWithLifecycle()
                incoming?.takeIf { it.text != null || it.conversation != null }?.let { share ->
                    val link = share.conversation.takeIf { share.viewing }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(if (link == null) stringResource(R.string.share_sign_in) else stringResource(R.string.link_sign_in, link.origin),
                            Modifier.weight(1f), style = type.bodyMedium)
                        Tool(R.drawable.ms_close, stringResource(if (link == null) R.string.share_cancel else R.string.link_cancel)) { model.dismiss(share) }
                    }
                }
                if (session.recovering) {
                    Text(stringResource(R.string.restore_account, session.accounts.first().email), style = type.bodyMedium)
                    if (server == null) {
                        Text(requireNotNull(session.savedOrigin), color = palette.onSurfaceVariant)
                        return@content
                    }
                }
                if (restoring && session.savedOrigin != null) {
                    Text(session.savedOrigin, color = palette.onSurfaceVariant)
                    session.accounts.firstOrNull()?.let { Text(it.email, style = type.bodyMedium) }
                    if (session.offline?.rows?.isNotEmpty() == true && session.problem == Problem.Network) {
                        ActionButton(stringResource(R.string.read_offline), !session.busy, secondary = true) { reading = true }
                    }
                    if (session.accounts.size > 1) TextButton({ model.chooseAccounts(true) }, enabled = !session.busy) {
                        Text(stringResource(R.string.switch_account))
                    }
                } else if (server == null) {
                    Text(stringResource(R.string.intro), Modifier.padding(bottom = 10.dp), color = palette.onSurfaceVariant)
                    Field(address, ::enterAddress, stringResource(R.string.address_hint),
                        label = stringResource(R.string.address), icon = R.drawable.ms_language, enabled = !session.busy,
                        transformation = if (incompleteInvite) PasswordVisualTransformation() else VisualTransformation.None,
                        keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                        actions = KeyboardActions(onGo = { submit() }))
                    if (incompleteInvite) Text(stringResource(R.string.setup_link_error), style = type.bodyMedium, color = palette.error)
                    Column {
                        TextButton({ beginSetup() }, enabled = !session.busy, contentPadding = PaddingValues(0.dp), shape = control) {
                            Text(stringResource(R.string.setup_menu))
                        }
                        TextButton({ focus.clearFocus(); model.discover(address, manual = true) }, enabled = !session.busy && !incompleteInvite,
                            contentPadding = PaddingValues(0.dp), shape = control) {
                            Text(stringResource(R.string.use_key), color = palette.secondary)
                        }
                        if (LOCAL_WORKSPACES && !session.adding) LocalSpectatorButton(!session.busy && !incompleteInvite) {
                            focus.clearFocus()
                            visitor = it
                        }
                    }
                } else {
                    Column {
                        LoginOrganization(server, model::loginIcon)
                        if (server.jwtEndpoint && browser == null) {
                            TextButton({ focus.clearFocus(); model.showJwt(true) }, enabled = !session.busy, contentPadding = PaddingValues(0.dp)) {
                                Text(stringResource(R.string.use_jwt))
                            }
                        }
                        if (!session.recovering && browser == null && server.registration != null) {
                            TextButton({ beginSetup(Setup.Register) }, enabled = !session.busy, contentPadding = PaddingValues(0.dp)) {
                                Text(stringResource(R.string.setup_signup))
                            }
                        }
                    }
                    if (!session.recovering && browser == null && !session.jwtDialog) server.spectator?.let { client ->
                        ActionButton(stringResource(R.string.spectator_browse), !session.busy, secondary = true) {
                            focus.clearFocus()
                            visitor = client
                        }
                    }
                    if (browser != null) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(stringResource(R.string.browser_wait, browser), style = type.bodyMedium)
                    } else if (!session.useKey && server.providers.isNotEmpty()) {
                        for (provider in server.providers) {
                            ActionButton(stringResource(R.string.sign_in_with, provider.label), !session.busy, secondary = password) {
                                focus.clearFocus()
                                model.beginBrowser(provider) { context.openBrowser(it) }
                            }
                        }
                        if (password) HorizontalDivider(color = palette.outlineVariant)
                    }
                    if (browser != null || !password && !session.useKey) return@content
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
                        if (password && server.resetPassword != null) TextButton({ beginSetup(Setup.Reset) }, enabled = !session.busy,
                            contentPadding = PaddingValues(0.dp), shape = control) { Text(stringResource(R.string.setup_reset)) }
                        if (!password) TextButton({ help = true }, contentPadding = PaddingValues(0.dp), shape = control) {
                            Text(stringResource(R.string.find_key), style = type.labelMedium, color = palette.secondary)
                        }
                    }
                    if (password) Text(stringResource(R.string.password_note), style = type.bodySmall, color = palette.onSurfaceVariant)
                }
            }
            Column(Modifier.padding(horizontal = 24.dp).padding(top = 12.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) actions@{
                session.problem?.takeUnless { session.jwtDialog }?.let {
                    if (password && it == Problem.Credentials) Text(stringResource(R.string.password_error),
                        style = type.bodyMedium, color = palette.error)
                    else ProblemText(it)
                }
                val label = when {
                    session.busy -> R.string.signing_in
                    restoring || session.recovering && server == null -> R.string.retry
                    server == null -> R.string.continue_label
                    else -> R.string.sign_in
                }
                if (browser != null) {
                    ActionButton(stringResource(R.string.cancel_browser), secondary = true) { model.cancelBrowser() }
                    return@actions
                }
                if (server == null || password || session.useKey || session.busy)
                    ActionButton(stringResource(label), enabled = !session.busy && !incompleteInvite, onClick = ::submit)
                if (restoring) {
                    if (session.accounts.isNotEmpty()) ActionButton(stringResource(R.string.sign_in_again), !session.busy,
                        secondary = true, onClick = model::signInAgain)
                    ActionButton(stringResource(R.string.sign_out), !session.busy, secondary = true, onClick = {
                        if (session.accounts.isEmpty()) model.signOut() else leaving = true
                    })
                } else if (session.recovering && server == null) {
                    ActionButton(stringResource(R.string.use_key), !session.busy, secondary = true) { model.discover(address, manual = true) }
                } else if (LOCAL_WORKSPACES && server == null && !session.adding) {
                    LocalWorkspaceButton(model, !session.busy)
                } else if (server != null && (server.password || server.providers.isNotEmpty())) {
                    ActionButton(stringResource(when {
                        !session.useKey -> R.string.use_key
                        server.password -> R.string.use_password
                        else -> R.string.use_sso
                    }), !session.busy,
                        secondary = true, onClick = { focus.clearFocus(); model.switchMethod() })
                }
            }
        }
    }
    if (server != null && session.jwtDialog) JwtDialog(server, session.busy, session.problem, { model.showJwt(false) }) {
        model.signInJwt(server, it)
    }
    setup?.let { request ->
        AccountSetup(server, address, request, close = { setup = null }) { page, joining ->
            context.openBrowser(page.launchUrl())
            secret = ""
            if (joining) address = page.origin
            setup = null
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

@Composable
private fun JwtDialog(server: LoginServer, busy: Boolean, problem: Problem?, close: () -> Unit, submit: (String) -> Unit) {
    var token by remember(server) { mutableStateOf("") }
    // A quick app switch can resume without ever reaching ON_STOP.
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { token = "" }
    val valid = server.acceptsJwt(token)
    val focus = LocalFocusManager.current
    fun confirm() {
        if (busy || !valid) return
        focus.clearFocus()
        submit(token)
        token = ""
    }
    AlertDialog(onDismissRequest = close, containerColor = palette.surface, modifier = Modifier.safeDrawingPadding(),
        properties = DialogProperties(decorFitsSystemWindows = false, securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(stringResource(R.string.use_jwt), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(server.origin, style = type.titleMedium)
            Text(stringResource(R.string.jwt_note), style = type.bodyMedium)
            Field(token, { token = it.trim() }, stringResource(R.string.jwt_hint), label = stringResource(R.string.jwt_label),
                transformation = PasswordVisualTransformation(), enabled = !busy,
                keyboard = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = ImeAction.Done),
                actions = KeyboardActions(onDone = { confirm() }))
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            else if (token.isNotEmpty() && !valid) Text(stringResource(R.string.jwt_invalid), color = palette.error)
            else if (problem != null && token.isEmpty()) {
                if (problem == Problem.Credentials) Text(stringResource(R.string.jwt_rejected), color = palette.error)
                else ProblemText(problem)
            }
        } }, confirmButton = { TextButton(::confirm, enabled = !busy && valid) { Text(stringResource(R.string.sign_in)) } },
        dismissButton = { TextButton(close, enabled = !busy) { Text(stringResource(R.string.cancel)) } })
}
