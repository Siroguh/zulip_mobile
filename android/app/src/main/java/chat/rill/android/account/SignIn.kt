package chat.rill.android.account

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
import chat.rill.android.R
import chat.rill.android.ui.*

@Composable
fun SignIn(session: Session, model: SessionModel) {
    var address by rememberSaveable { mutableStateOf("") }
    var email by rememberSaveable { mutableStateOf("") }
    // Never put API keys in the saved instance state bundle.
    var key by remember { mutableStateOf("") }
    var reveal by remember { mutableStateOf(false) }
    var help by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    fun submit() {
        focus.clearFocus()
        reveal = false
        if (session.savedOrigin != null) model.restore() else model.signIn(address, email, key)
    }

    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val roomy = maxWidth >= 600.dp && maxHeight >= 640.dp
        Column(Modifier.widthIn(max = 520.dp).fillMaxWidth().then(if (roomy) Modifier else Modifier.fillMaxHeight()),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.heightIn(min = 56.dp), contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.sign_in), style = type.titleMedium)
            }
            Column(Modifier.weight(1f, fill = !roomy).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Icon(painterResource(R.drawable.rill_wordmark), stringResource(R.string.app_name), Modifier.size(126.dp, 36.dp))
                if (session.savedOrigin != null) {
                    Text(session.savedOrigin, color = palette.onSurfaceVariant)
                } else {
                    Text(stringResource(R.string.intro), Modifier.padding(bottom = 10.dp), color = palette.onSurfaceVariant)
                    Field(address, { address = it }, stringResource(R.string.address_hint),
                        label = stringResource(R.string.address), icon = R.drawable.ms_language, enabled = !session.busy,
                        keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next))
                    Field(email, { email = it }, stringResource(R.string.email_hint),
                        label = stringResource(R.string.email), icon = R.drawable.ms_alternate_email, enabled = !session.busy,
                        keyboard = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next))
                    Column {
                        Field(key, { key = it }, stringResource(R.string.key_hint), label = stringResource(R.string.key),
                            icon = R.drawable.ms_key, enabled = !session.busy,
                            keyboard = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                            actions = KeyboardActions(onDone = { submit() }),
                            transformation = if (reveal) VisualTransformation.None else PasswordVisualTransformation()) {
                            Tool(if (reveal) R.drawable.ms_visibility_off else R.drawable.ms_visibility,
                                stringResource(if (reveal) R.string.hide_key else R.string.show_key)) { reveal = !reveal }
                        }
                        TextButton({ help = true }, contentPadding = PaddingValues(0.dp), shape = control) {
                            Text(stringResource(R.string.find_key), style = type.labelMedium, color = palette.secondary)
                        }
                    }
                }
                session.problem?.let { ProblemText(it) }
            }
            Column(Modifier.padding(horizontal = 24.dp).padding(top = 12.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val label = when {
                    session.busy -> R.string.signing_in
                    session.savedOrigin != null -> R.string.retry
                    else -> R.string.sign_in
                }
                ActionButton(stringResource(label), enabled = !session.busy, onClick = ::submit)
                if (session.savedOrigin != null) {
                    ActionButton(stringResource(R.string.sign_out), !session.busy, secondary = true, onClick = model::signOut)
                } else {
                    ActionButton(stringResource(R.string.demo), !session.busy, secondary = true, onClick = model::demo)
                }
            }
        }
    }
    if (help) AlertDialog(onDismissRequest = { help = false }, containerColor = palette.surface,
        title = { Text(stringResource(R.string.find_key), style = type.titleLarge) },
        text = { Text(stringResource(R.string.key_help), style = type.bodyLarge) },
        confirmButton = { TextButton({ help = false }) { Text(stringResource(R.string.close)) } })
}
