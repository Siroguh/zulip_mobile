package chat.rill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*

@Composable
internal fun PrivacyDialog(typing: Typing, close: () -> Unit) {
    val state by typing.privacy.collectAsStateWithLifecycle()
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        title = { Text(stringResource(R.string.privacy), style = type.titleLarge) },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            if (state.settings.isEmpty()) Text(stringResource(R.string.settings_unavailable))
            else Text(stringResource(R.string.account_settings_hint), style = type.bodySmall,
                modifier = Modifier.padding(bottom = 10.dp))
            if (state.saving != null) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.problem?.let { ProblemText(it) }
            for (setting in Privacy.entries) {
                val value = state.settings[setting] ?: continue
                val label = when (setting) {
                    Privacy.ChannelTyping -> R.string.channel_typing
                    Privacy.DirectTyping -> R.string.direct_typing
                    Privacy.ReceiveTyping -> R.string.receive_typing
                    Privacy.ReadReceipts -> R.string.share_read_receipts
                    Privacy.Presence -> R.string.share_presence
                }
                Option(value, label, state.saving == null) { typing.setPrivacy(setting, it) }
            }
        } }, confirmButton = { TextButton(close) { Text(stringResource(R.string.back)) } })
}
