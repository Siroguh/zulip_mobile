package chat.rill.android.workspace

import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import android.os.SystemClock
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import chat.rill.android.R
import chat.rill.android.account.LOCAL_WORKSPACES
import chat.rill.android.ui.*
import chat.rill.core.*

@Composable
internal fun PersonalKeyDialog(panel: PersonalKeyPanel, keys: PersonalKeys, organization: String, rules: AccountRules, demo: Boolean) {
    val step = panel.step
    val review = step == KeyStep.Review
    val locked = step == KeyStep.Locked
    val passwordLogin = demo || rules.passwordLogin != false
    val title = stringResource(R.string.personal_key)
    val identity = panel.profile.email ?: panel.profile.person.name
    var username by remember { mutableStateOf(panel.profile.email.orEmpty()) }
    var password by remember { mutableStateOf("") }
    var prompt by remember { mutableStateOf<CancellationSignal?>(null) }
    var authenticated by remember { mutableStateOf<Pair<PersonalKeyPanel, Long>?>(null) }
    val activity = LocalActivity.current
    val resumed = LocalLifecycleOwner.current.lifecycle.currentStateAsState().value == Lifecycle.State.RESUMED
    val methods = BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
    val device = remember(activity) { !demo && activity?.getSystemService(BiometricManager::class.java)?.canAuthenticate(methods) == BiometricManager.BIOMETRIC_SUCCESS }
    val focus = LocalFocusManager.current
    val ready = locked && passwordLogin && prompt == null && username.isNotBlank() && password.isNotEmpty()
    fun submit() {
        if (!ready) return
        focus.clearFocus()
        keys.password(panel, username, password)
        password = ""
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        password = ""
        authenticated = null
        if (!locked || prompt == null) keys.clear()
    }
    DisposableEffect(keys) {
        onDispose {
            prompt?.cancel()
            keys.clear()
        }
    }
    LaunchedEffect(resumed, authenticated) {
        if (resumed) authenticated?.let { (challenge, time) ->
            authenticated = null
            if (SystemClock.elapsedRealtime() - time < 5_000) keys.deviceAuthenticated(challenge)
        }
    }
    AlertDialog(onDismissRequest = keys::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false, securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(if (review) stringResource(R.string.personal_key_replace) else title, style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(identity, style = type.titleSmall)
            Text(organization, style = type.bodyMedium)
            when (step) {
                KeyStep.Locked -> {
                    Text(stringResource(if (LOCAL_WORKSPACES && demo) R.string.personal_key_demo else R.string.personal_key_access))
                    if (device && activity != null) ActionButton(stringResource(R.string.personal_key_device), prompt == null, secondary = true) {
                        focus.clearFocus()
                        password = ""
                        val signal = CancellationSignal()
                        prompt = signal
                        BiometricPrompt.Builder(activity).setTitle(title).setSubtitle("$identity · $organization")
                            .setAllowedAuthenticators(methods).build().authenticate(signal, activity.mainExecutor,
                                object : BiometricPrompt.AuthenticationCallback() {
                                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                                        if (prompt !== signal || signal.isCanceled) return
                                        authenticated = panel to SystemClock.elapsedRealtime()
                                        prompt = null
                                    }
                                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                                        if (prompt === signal) prompt = null
                                    }
                                })
                    }
                    if (!demo && passwordLogin) Field(username, { username = it }, stringResource(R.string.username_hint), label = stringResource(R.string.username),
                        keyboard = KeyboardOptions(keyboardType = KeyboardType.Email, autoCorrectEnabled = false, imeAction = ImeAction.Next))
                    if (passwordLogin) Field(password, { password = it }, stringResource(R.string.password_hint), label = stringResource(R.string.current_password),
                        keyboard = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = ImeAction.Done),
                        transformation = PasswordVisualTransformation(), actions = KeyboardActions(onDone = { submit() }))
                    if (!demo && !device) Text(stringResource(R.string.personal_key_lock), style = type.bodySmall)
                    panel.problem?.let {
                        if (it == Problem.Credentials || it == Problem.Forbidden) Text(stringResource(R.string.personal_key_failed), color = palette.error)
                        else ProblemText(it)
                    }
                }
                KeyStep.Checking, KeyStep.Replacing -> LinearProgressIndicator(Modifier.fillMaxWidth())
                KeyStep.Unlocked, KeyStep.Replaced -> {
                    if (step == KeyStep.Replaced) {
                        Text(stringResource(if (LOCAL_WORKSPACES && demo) R.string.personal_key_demo_done else R.string.personal_key_done), style = type.titleSmall)
                        if (panel.problem == Problem.Storage) Text(stringResource(R.string.personal_key_storage), color = palette.error)
                    }
                    Text(stringResource(R.string.personal_key_note))
                    panel.key?.let { SensitiveValue(it.value, false, R.string.show_key, R.string.hide_key, R.string.copy_key, R.string.key_copied) }
                    if (step == KeyStep.Unlocked) TextButton(keys::review) { Text(stringResource(R.string.replace_bot_key), color = palette.error) }
                }
                KeyStep.Review -> {
                    Text(stringResource(if (LOCAL_WORKSPACES && demo) R.string.personal_key_demo_review else R.string.personal_key_effect))
                    if (!demo && rules.featureLevel < 492) Text(stringResource(R.string.personal_key_old_push), style = type.bodySmall)
                }
                KeyStep.Unconfirmed -> Text(stringResource(R.string.personal_key_unconfirmed), color = palette.error)
            }
        } }, confirmButton = {
            if (review) TextButton({ keys.replace(panel) }) { Text(stringResource(R.string.replace_bot_key), color = palette.error) }
            if (locked && passwordLogin) TextButton(::submit, enabled = ready) { Text(stringResource(R.string.personal_key_unlock)) }
        }, dismissButton = { TextButton(keys::back, enabled = step != KeyStep.Replacing) {
            Text(stringResource(if (review) R.string.cancel else R.string.close))
        } })
}
