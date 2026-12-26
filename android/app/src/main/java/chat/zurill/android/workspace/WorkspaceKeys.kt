package chat.zurill.android.workspace

import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.*
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

internal val UnreadKind.label get() = when (this) {
    UnreadKind.Any -> R.string.next_unread
    UnreadKind.Topic -> R.string.next_topic
    UnreadKind.Followed -> R.string.next_followed
    UnreadKind.Direct -> R.string.next_direct
}

/** Use the window's unhandled-key phase. Compose text editing, the IME and dialog windows
 * get first refusal, including when a hardware keyboard hides the on-screen keyboard. */
@Composable
internal fun WorkspaceKeys(store: WorkspaceStore, inbox: Inbox?, rows: ConversationFocus?, messages: MessageFocus?, search: () -> Unit,
                           compose: (() -> Unit)?, reply: (() -> Unit)?, help: () -> Unit) {
    val view = LocalView.current
    val focus = LocalFocusManager.current
    val currentInbox by rememberUpdatedState(inbox)
    val openSearch by rememberUpdatedState(search)
    val openHelp by rememberUpdatedState(help)
    val startTopic by rememberUpdatedState(compose)
    val writeReply by rememberUpdatedState(reply)
    DisposableEffect(view, store, rows, messages, focus) {
        val input = view.context.getSystemService(InputMethodManager::class.java)
        fun open(destination: BuiltInView) = store.openView(NavigationView(destination.fragment, true))
        fun next(kind: UnreadKind) {
            val state = store.state.value
            val index = currentInbox
            val message = when {
                index == null || !state.mutesLoaded -> R.string.unread_unavailable
                index.next(state, kind) != null -> return store.dispatch(Action.NextUnread(kind))
                index.incomplete -> R.string.unread_incomplete
                kind == UnreadKind.Direct -> R.string.no_next_direct
                kind == UnreadKind.Followed -> R.string.no_next_followed
                else -> R.string.no_next_topic
            }
            Toast.makeText(view.context, message, Toast.LENGTH_SHORT).show()
        }
        val listener = View.OnUnhandledKeyEventListener { _, event ->
            if (event.repeatCount != 0 || event.deviceId < 0 || !view.hasWindowFocus() ||
                event.flags and KeyEvent.FLAG_SOFT_KEYBOARD != 0 || input?.isAcceptingText == true ||
                event.isAltPressed || event.isMetaPressed || event.isSymPressed || event.isFunctionPressed)
                return@OnUnhandledKeyEventListener false
            if (messages?.scrollKey(event) == true) return@OnUnhandledKeyEventListener true
            if (event.action != KeyEvent.ACTION_DOWN) return@OnUnhandledKeyEventListener false
            val key = event.getUnicodeChar(if (event.isShiftPressed) KeyEvent.META_SHIFT_ON else 0).toChar()
            if (event.isCtrlPressed) when (key) {
                'k' -> openSearch()
                '@' -> open(BuiltInView.Mentions)
                else -> return@OnUnhandledKeyEventListener false
            } else when (key) {
                '?' -> openHelp()
                '/' -> openSearch()
                'I' -> open(BuiltInView.Inbox)
                'n' -> next(UnreadKind.Topic)
                'N' -> next(UnreadKind.Followed)
                'p' -> next(UnreadKind.Direct)
                'P' -> store.dispatch(Action.Select(Tab.Direct))
                't' -> open(BuiltInView.Recent)
                'a' -> open(BuiltInView.Feed)
                '*' -> open(BuiltInView.Starred)
                'd' -> open(BuiltInView.Drafts)
                'x' -> if (store.state.value.screen != Screen.Directory) store.dispatch(Action.NewDirect)
                'c' -> startTopic?.invoke() ?: return@OnUnhandledKeyEventListener false
                'r' -> writeReply?.invoke() ?: return@OnUnhandledKeyEventListener false
                'Y' -> store.availability.open()
                'M', 's', 'y' -> {
                    val state = store.state.value
                    val thread = (state.screen as? Screen.Thread)?.chat as? Conversation.Thread
                    val channel = state.screen.channelContext ?: return@OnUnhandledKeyEventListener false
                    when {
                        key == 'M' && thread != null -> store.dispatch(Action.ToggleTopicMute(thread))
                        key == 's' -> store.dispatch(Action.ToggleChannelFeed(channel))
                        key == 'y' && state.screen !is Screen.Topics && state.subscriptions[channel.id]?.channel == channel ->
                            store.dispatch(Action.OpenChannel(channel))
                        else -> return@OnUnhandledKeyEventListener false
                    }
                }
                'j', 'k' -> return@OnUnhandledKeyEventListener messages?.enter(key == 'j') ?: (rows?.move(key, focus) == true)
                'h', 'l' -> return@OnUnhandledKeyEventListener rows?.move(key, focus) == true
                else -> return@OnUnhandledKeyEventListener false
            }
            true
        }
        view.addOnUnhandledKeyEventListener(listener)
        onDispose { view.removeOnUnhandledKeyEventListener(listener) }
    }
}

/** Use the row that actually owns keyboard focus, including its count and menu button. */
internal fun Modifier.topicKeys(chat: Conversation.Thread, dispatch: (Action) -> Unit, inTopics: Boolean): Modifier {
    return onPreviewKeyEvent { event ->
        val key = event.nativeKeyEvent
        if (key.deviceId < 0 || key.flags and KeyEvent.FLAG_SOFT_KEYBOARD != 0) return@onPreviewKeyEvent false
        val action = when {
            key.hasModifiers(KeyEvent.META_SHIFT_ON) && key.getUnicodeChar(KeyEvent.META_SHIFT_ON) == 'M'.code -> Action.ToggleTopicMute(chat)
            !inTopics && key.hasNoModifiers() && key.getUnicodeChar(0) == 'y'.code -> Action.OpenChannel(chat.channel)
            else -> return@onPreviewKeyEvent false
        }
        if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) dispatch(action)
        true
    }
}

/** Use the native focus tree so Tab, arrow keys and Vim keys share the same selection.
 * LazyColumn brings offscreen rows into view and skips unmounted, folded sections. */
internal class ConversationFocus {
    private val list = FocusRequester()
    private var inside = false
    val modifier = Modifier.focusRequester(list).onFocusChanged { inside = it.hasFocus }.focusGroup()

    fun move(key: Char, focus: FocusManager): Boolean {
        if (!inside) return list.requestFocus()
        return focus.moveFocus(when (key) {
            'j' -> FocusDirection.Down
            'k' -> FocusDirection.Up
            'h' -> FocusDirection.Left
            else -> FocusDirection.Right
        })
    }
}

@Composable
internal fun ShortcutDialog(settings: PreferenceState, close: () -> Unit) {
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        title = { Text(stringResource(R.string.keyboard_shortcuts), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.shortcut_hint), style = type.bodySmall, color = palette.onSurfaceVariant)
            Shortcut(R.string.keyboard_shortcuts, "?")
            Shortcut(R.string.go_home, if (settings.enabled(Preference.EscapeHome) == true) "Ctrl + [ / Esc" else "Ctrl + [")
            Shortcut(R.string.shortcut_search, "/  ·  Ctrl + K")
            Shortcut(R.string.inbox, "Shift + I")
            Shortcut(R.string.next_topic, "N")
            if (settings.featureLevel >= 219) Shortcut(R.string.next_followed, "Shift + N")
            Shortcut(R.string.next_direct, "P")
            Shortcut(R.string.shortcut_rows, "↑ ↓  ·  K J")
            Shortcut(R.string.shortcut_actions, "← →  ·  H L")
            if (settings.featureLevel >= 134) Shortcut(R.string.shortcut_toggle_mute, "Shift + M")
            Shortcut(R.string.shortcut_channel_feed, "S")
            Shortcut(R.string.channel_topics, "Y")
            Shortcut(R.string.recent, "T")
            Shortcut(R.string.combined_feed, "A")
            Shortcut(R.string.direct_messages, "Shift + P")
            Shortcut(R.string.mentions, "Ctrl + @")
            Shortcut(R.string.starred, "*")
            Shortcut(R.string.directory, "X")
            Shortcut(R.string.new_topic, "C")
            Shortcut(R.string.shortcut_reply, "R")
            Shortcut(R.string.local_drafts, "D")
            Shortcut(R.string.shortcut_draft_keys, "Enter / ⌫")
            Shortcut(R.string.set_status, "Shift + Y")
            HorizontalDivider(color = palette.outlineVariant)
            Text(stringResource(R.string.shortcut_selected_message), style = type.titleSmall)
            MessageKey.entries.forEach { action ->
                if (action != MessageKey.Previous && (action != MessageKey.Previews || settings.featureLevel >= 510) &&
                    (action != MessageKey.Mute || settings.featureLevel >= 134) &&
                    (action != MessageKey.Unread || settings.featureLevel >= 155))
                    Shortcut(action.label, action.keys)
            }
            HorizontalDivider(color = palette.outlineVariant)
            Text(stringResource(R.string.composer_tools), style = type.titleSmall)
            Shortcut(R.string.go_to_conversation, "Ctrl + .")
            Shortcut(R.string.shortcut_send, if (settings.enterSends == true) "Enter" else "Ctrl + Enter")
            Shortcut(R.string.shortcut_newline, "Shift + Enter")
            if (settings.savedFeatures.available(CollectionKind.Snippets)) Shortcut(R.string.saved_snippets, "Ctrl + '")
            Shortcut(R.string.md_bold, "Ctrl + B")
            Shortcut(R.string.md_italic, "Ctrl + I")
            Shortcut(R.string.md_link, "Ctrl + Shift + L")
            Shortcut(R.string.paste_files, "Ctrl + V")
            Shortcut(R.string.paste_plain_text, "Ctrl + Shift + V")
            Shortcut(R.string.code, "Ctrl + Shift + C")
            Shortcut(R.string.indent, "Ctrl + ]")
            Shortcut(R.string.outdent, "Ctrl + [")
        } }, confirmButton = { TextButton(close) { Text(stringResource(R.string.close)) } })
}

@Composable
private fun Shortcut(label: Int, keys: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(label), Modifier.weight(1f), style = type.bodyMedium)
        Text(keys, style = type.labelMedium, color = palette.onSurface)
    }
}
