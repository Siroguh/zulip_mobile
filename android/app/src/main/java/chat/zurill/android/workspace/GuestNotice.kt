package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

internal val LocalGuestLabels = compositionLocalOf<Set<Long>?> { null }
internal val LocalGuestDirectory = staticCompositionLocalOf<GuestDirectory?> { null }

@Composable
private fun WatchGuests(ids: List<Long>) {
    val directory = LocalGuestDirectory.current ?: return
    DisposableEffect(directory, ids) { onDispose(directory.watch(ids)) }
}

@Composable
internal fun Person.displayName(label: String = name): String {
    val guests = LocalGuestLabels.current ?: return label
    WatchGuests(listOf(id))
    return if (id in guests) stringResource(R.string.guest_label, label) else label
}

@Composable
internal fun GuestNotice(chat: Conversation.Direct, me: Long) {
    val directory = LocalGuestDirectory.current ?: return
    val state by directory.state.collectAsStateWithLifecycle()
    if (!state.warning) return
    val ids = remember(chat) { chat.people.map { it.id }.filterNot { it == me } }
    if (ids.isEmpty()) return
    WatchGuests(ids)
    val guests = state.recipients(chat, me)
    val pending = ids.any { it !in state.checked }
    val unavailable = ids.any { it in state.unknown }
    if (guests.isEmpty() && !pending && !unavailable) return
    var dismissed by remember(chat.key, guests, unavailable, pending) { mutableStateOf(false) }
    if (dismissed) return
    val muted = LocalMutedUsers.current
    val hidden = stringResource(R.string.muted_user)
    val notice = buildList {
        if (guests.isNotEmpty()) {
            val names = guests.joinToString { if (it.id in muted) hidden else it.name }
            add(stringResource(if (guests.size == 1) R.string.guest_recipient else R.string.guest_recipients, names))
        }
        if (unavailable) add(stringResource(R.string.guest_unknown))
        else if (pending) add(stringResource(R.string.guest_checking))
    }.joinToString(" ")
    Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(notice, Modifier.weight(1f).heightIn(max = 90.dp).verticalScroll(rememberScrollState())
            .padding(vertical = 6.dp).semantics { liveRegion = LiveRegionMode.Polite }, style = type.bodySmall, color = palette.onSurface)
        if (!pending) Tool(R.drawable.ms_close, stringResource(R.string.dismiss_audience)) { dismissed = true }
    }
}
