package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun channelCodeDefault(code: CodeSettings) = if (code.defaultTag.isEmpty()) stringResource(R.string.organization_default)
    else stringResource(R.string.channel_code_inherit, code.defaultTag)

@Composable
internal fun ChannelCodeRow(code: CodeSettings, tag: String, editable: Boolean, enabled: Boolean, open: () -> Unit) {
    val value = tag.ifEmpty { channelCodeDefault(code) }
    if (editable) {
        ActionButton(stringResource(R.string.default_code_language), enabled, secondary = true, onClick = open)
        Text(stringResource(R.string.current_language, value), style = type.bodySmall)
    } else Text(stringResource(R.string.channel_code_summary, value), style = type.bodySmall)
}

@Composable
internal fun ChannelCodeDialog(panel: ChannelPanel.Details, close: () -> Unit, save: (String) -> Unit) {
    val code = requireNotNull(panel.code)
    val tag = requireNotNull(panel.info.codeTag)
    val inherit = channelCodeDefault(code)
    var query by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<String?>(null) }
    val next = pending
    if (next == null) {
        CodeLanguageDialog(code.sites, tag, inherit, true, query, { query = it }, close) { pending = it }
        return
    }
    AlertDialog(onDismissRequest = { pending = null }, containerColor = palette.surface,
        title = { Text(stringResource(R.string.default_code_language), style = type.titleLarge) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("#${panel.info.channel.name}", style = type.titleMedium)
            Text(stringResource(R.string.default_transition, tag.ifEmpty { inherit }, next.ifEmpty { inherit }), color = palette.onSurface)
            Text(stringResource(R.string.channel_code_scope))
        } }, confirmButton = { TextButton({ save(next) }) { Text(stringResource(R.string.save)) } },
        dismissButton = { TextButton({ pending = null }) { Text(stringResource(R.string.cancel)) } })
}
