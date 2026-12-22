package chat.rill.android.account

import androidx.compose.runtime.Composable
import chat.rill.core.ChatClient
import chat.rill.core.SpectatorClient

internal const val LOCAL_WORKSPACES = false
internal fun isLocalClient(client: ChatClient?) = false

@Composable
internal fun LocalWorkspaceButton(model: SessionModel, enabled: Boolean) = Unit
@Composable
internal fun LocalSpectatorButton(enabled: Boolean, open: (SpectatorClient) -> Unit) = Unit
internal fun verifyLocalPush() = Unit
