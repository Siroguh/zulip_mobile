package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun CallDialog(calls: CallLinks, editing: Long?, insert: (String, String) -> Unit) {
    val editor by calls.editor.collectAsStateWithLifecycle()
    val state = editor?.takeIf { it.editing == editing } ?: return
    val options by calls.options.collectAsStateWithLifecycle()
    val config = options ?: return
    val url = state.url
    if (url != null) {
        val label = stringResource(if (state.voice) R.string.join_voice_call else R.string.join_video_call)
        LaunchedEffect(state) {
            if (calls.editor.value == state) {
                calls.close()
                insert(label, url)
            }
        }
        return
    }
    val browser = LocalUriHandler.current
    var failed by remember(config) { mutableStateOf(false) }
    val authorize = calls.authorization
    fun connect() {
        if (authorize != null) failed = runCatching { browser.openUri(authorize) }.isFailure
    }
    AlertDialog(onDismissRequest = calls::close, containerColor = palette.surface,
        title = { Text(stringResource(R.string.add_call), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(config.provider.label, style = type.titleMedium)
            if (config.voice) Column(Modifier.selectableGroup()) {
                for (voice in listOf(false, true)) {
                    val selected = state.voice == voice
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected, !state.busy, Role.RadioButton) {
                        calls.edit(state.name, voice)
                    }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        RadioButton(selected, onClick = null, enabled = !state.busy)
                        Text(stringResource(if (voice) R.string.voice_call else R.string.video_call), style = type.bodyLarge)
                    }
                }
            }
            if (config.provider.named) Field(state.name, { calls.edit(it, state.voice) }, stringResource(R.string.meeting_name),
                label = stringResource(R.string.meeting_name), enabled = !state.busy)
            Text(stringResource(if (config.connected) R.string.call_review else R.string.call_authorize),
                color = palette.onSurfaceVariant, style = type.bodyMedium)
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.problem?.let {
                ProblemText(it)
                if (authorize != null) TextButton(::connect) { Text(stringResource(R.string.connect_call, config.provider.label)) }
            }
            if (failed) Text(stringResource(R.string.link_failed), color = palette.error)
        } }, confirmButton = {
            if (!config.connected) TextButton(::connect) { Text(stringResource(R.string.connect_call, config.provider.label)) }
            else TextButton(calls::create, enabled = !state.busy && (!config.provider.named || state.name.isNotBlank())) {
                Text(stringResource(R.string.insert))
            }
        }, dismissButton = { TextButton(calls::close) { Text(stringResource(R.string.cancel)) } })
}
