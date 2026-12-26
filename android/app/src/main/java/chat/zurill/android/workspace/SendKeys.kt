package chat.zurill.android.workspace

import android.view.KeyEvent.FLAG_EDITOR_ACTION
import android.view.KeyEvent.FLAG_SOFT_KEYBOARD
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

/** Handle hardware events after the IME has had a chance to consume them. LatinIME can
 * keep a composing span on the last word even when it passes Enter through to the app. */
internal fun Modifier.sendKeys(enterSends: Boolean?, submit: () -> Unit) = onPreviewKeyEvent { event ->
    if (event.key != Key.Enter && event.key != Key.NumPadEnter || event.isShiftPressed || event.isAltPressed)
        return@onPreviewKeyEvent false
    val key = event.nativeKeyEvent
    if (key.flags and (FLAG_SOFT_KEYBOARD or FLAG_EDITOR_ACTION) != 0) return@onPreviewKeyEvent false
    if (!event.isCtrlPressed && !event.isMetaPressed && (enterSends != true || key.deviceId < 0)) return@onPreviewKeyEvent false
    if (event.type == KeyEventType.KeyDown && key.repeatCount == 0) submit()
    true
}

@Composable
internal fun SendKeys(state: PreferenceState, set: (Preference, Setting) -> Unit, close: () -> Unit) {
    val value = state.enterSends ?: return
    val enabled = state.saving == null
    AlertDialog(onDismissRequest = { if (enabled) close() }, containerColor = palette.surface,
        title = { Text(stringResource(R.string.send_keys), style = type.titleLarge) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!enabled) LinearProgressIndicator(Modifier.fillMaxWidth())
            Option(value, R.string.enter_sends, enabled) { set(Preference.EnterSends, Setting.Toggle(it)) }
            Text(stringResource(R.string.send_keys_hint), style = type.bodySmall, color = palette.onSurfaceVariant)
            if (state.failed == Preference.EnterSends) state.problem?.let { ProblemText(it) }
        } }, confirmButton = { TextButton(close, enabled = enabled) { Text(stringResource(R.string.close)) } })
}
