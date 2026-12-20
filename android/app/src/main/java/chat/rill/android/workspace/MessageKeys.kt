package chat.rill.android.workspace

import android.view.KeyEvent
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import chat.rill.android.R
import chat.rill.core.*
import kotlinx.coroutines.launch

internal enum class MessageKey(val label: Int, val keys: String, val character: Char? = null) {
    Next(R.string.shortcut_messages, "↓ ↑  ·  J K", 'j'),
    Previous(R.string.shortcut_messages, "K", 'k'),
    ReplyHere(R.string.reply, "R / Enter", 'r'),
    Private(R.string.reply_privately, "Shift + R", 'R'),
    Mention(R.string.reply_mention, "@", '@'),
    Conversation(R.string.shortcut_context, "S", 's'),
    Context(R.string.view_in_context, "Z", 'z'),
    Mute(R.string.shortcut_toggle_mute, "Shift + M", 'M'),
    Topics(R.string.channel_topics, "Y", 'y'),
    Menu(R.string.shortcut_message_actions, "I", 'i'),
    Edit(R.string.shortcut_edit_source, "E", 'e'),
    Move(R.string.move_messages, "M", 'm'),
    Profile(R.string.view_profile, "U", 'u'),
    Readers(R.string.readers, "Shift + V", 'V'),
    History(R.string.history, "Shift + H", 'H'),
    Image(R.string.shortcut_image, "V", 'v'),
    Link(R.string.copy_message_link, "L", 'l'),
    Quote(R.string.quote, ">", '>'),
    Forward(R.string.forward_message, "<", '<'),
    React(R.string.react, ":", ':'),
    FirstReaction(R.string.shortcut_first_reaction, "=", '='),
    Like(R.string.shortcut_like, "+", '+'),
    Collapse(R.string.shortcut_collapse, "−", '-'),
    Previews(R.string.shortcut_previews, "Shift + L", 'L'),
    Unread(R.string.unread_from, "Shift + U", 'U'),
    Star(R.string.shortcut_star, "Ctrl + S"),
}

/** Focus the sender control, not an arbitrary link, reaction or widget inside the message.
 * Only mounted headers have requesters. Resolve a scroll target by ID again after layout. */
internal class MessageFocus {
    private val headers = mutableMapOf<Long, FocusRequester>()
    private var navigate: ((Long?, Boolean) -> Boolean)? = null

    fun enter(down: Boolean) = navigate?.invoke(null, down) == true

    @Composable
    fun Bind(list: LazyListState, messages: List<Message>, muted: Set<Long>, results: Boolean, newer: Boolean) {
        val scope = rememberCoroutineScope()
        val order = remember(messages, muted) {
            messages.filterNot { it.sender.id in muted || it.conversation.mutedDirect(muted) }.map { it.id }
        }
        val ids = remember(messages) { messages.asReversed().map { it.id } }
        DisposableEffect(list, ids, order, results, newer) {
            var active = true
            navigate = move@{ from, down ->
                val forward = down != results
                val rows = if (forward) order else order.asReversed()
                val id = if (from == null) {
                    val visible = list.layoutInfo.visibleItemsInfo.mapNotNull { it.key as? Long }.toSet()
                    rows.firstOrNull { it in visible }
                } else {
                    val index = rows.indexOf(from)
                    if (index < 0) return@move false
                    rows.getOrNull(index + 1)
                } ?: return@move false
                headers[id]?.let { return@move it.requestFocus() }
                val index = ids.indexOf(id)
                scope.launch {
                    list.scrollToItem(index + if (newer) 1 else 0)
                    withFrameNanos { if (active) headers[id]?.requestFocus() }
                }
                true
            }
            onDispose { active = false; navigate = null }
        }
    }

    @Composable
    fun header(id: Long, shortcut: (MessageKey) -> Unit): Modifier {
        val requester = remember(id) { FocusRequester() }
        DisposableEffect(id, requester) {
            headers[id] = requester
            onDispose { headers.remove(id, requester) }
        }
        return Modifier.focusRequester(requester).onPreviewKeyEvent { event ->
            val key = event.nativeKeyEvent
            if (key.deviceId < 0 || key.flags and KeyEvent.FLAG_SOFT_KEYBOARD != 0) return@onPreviewKeyEvent false
            val action = when {
                key.hasModifiers(KeyEvent.META_CTRL_ON) && key.getUnicodeChar(0) == 's'.code -> MessageKey.Star
                key.hasNoModifiers() && key.keyCode == KeyEvent.KEYCODE_DPAD_DOWN -> MessageKey.Next
                key.hasNoModifiers() && key.keyCode == KeyEvent.KEYCODE_DPAD_UP -> MessageKey.Previous
                key.hasNoModifiers() && (key.keyCode == KeyEvent.KEYCODE_ENTER || key.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) -> MessageKey.ReplyHere
                key.hasNoModifiers() || key.hasModifiers(KeyEvent.META_SHIFT_ON) -> {
                    val char = key.unicodeChar.toChar()
                    MessageKey.entries.find { it.character == char } ?: return@onPreviewKeyEvent false
                }
                else -> return@onPreviewKeyEvent false
            }
            if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) {
                if (action == MessageKey.Next || action == MessageKey.Previous) navigate?.invoke(id, action == MessageKey.Next) else shortcut(action)
            }
            true
        }
    }
}

@Composable
internal fun messageKeys(focus: MessageFocus, message: Message, client: ChatClient, rules: MessagePolicy, subscribed: Boolean,
                         inFeed: Boolean, busy: Boolean, canHide: Boolean, dispatch: (Action) -> Unit,
                         reply: (Reply) -> Unit, unreadFrom: (() -> Unit)?, context: () -> Unit, show: (MessagePopup) -> Unit): Modifier {
    val copy = rememberCopyMessageLink()
    val downloads = LocalDownloads.current
    val catalog = LocalEmoji.current
    val me = client.me.id
    fun inspect(detail: Detail) = dispatch(Action.Inspect(message.id, detail))
    fun change(change: MessageChange) = dispatch(Action.ChangeMessage(message.id, change))
    fun react(emoji: Emoji) {
        val mine = message.reactions.find { it.userId == me && it.emoji.key == emoji.key }
        if (mine != null || catalog.find(emoji)?.inactive != true) change(MessageChange.React(mine?.emoji ?: emoji, mine == null))
    }
    return focus.header(message.id) { key ->
        if (!busy) when (key) {
            MessageKey.Next, MessageKey.Previous -> Unit
            MessageKey.ReplyHere -> reply(Reply.Conversation)
            MessageKey.Private -> reply(Reply.Sender)
            MessageKey.Context -> context()
            MessageKey.Mention -> if (message.conversation is Conversation.Thread && message.sender.id != me) reply(Reply.Mention)
            MessageKey.Conversation -> if (inFeed) dispatch(Action.Open(message.conversation, message.id))
                else (message.conversation as? Conversation.Thread)?.let { dispatch(Action.ToggleChannelFeed(it.channel)) }
            MessageKey.Mute -> (message.conversation as? Conversation.Thread)?.let { dispatch(Action.ToggleTopicMute(it)) }
            MessageKey.Topics -> if (subscribed) (message.conversation as? Conversation.Thread)?.let { dispatch(Action.OpenChannel(it.channel)) }
            MessageKey.Menu -> show(MessagePopup.Menu)
            MessageKey.Edit -> inspect(if (rules.editable(message, me)) Detail.Edit else Detail.Source)
            MessageKey.Move -> if (message.conversation is Conversation.Thread) show(MessagePopup.Move)
            MessageKey.Profile -> dispatch(Action.ViewProfile(message.sender))
            MessageKey.Readers -> if (rules.receipts) inspect(Detail.Readers)
            MessageKey.History -> if (rules.canInspect(message, me, Detail.History)) inspect(Detail.History)
            MessageKey.Image -> if (!message.collapsed && message.widget == null) message.body.images(client.organization).firstOrNull()?.let(downloads::open)
            MessageKey.Link -> copy(message)
            MessageKey.Quote -> inspect(Detail.Quote)
            MessageKey.Forward -> if (!message.collapsed) dispatch(Action.SelectMessages(message.id, forward = true))
            MessageKey.React -> show(MessagePopup.Reaction)
            MessageKey.FirstReaction -> if (!message.collapsed) message.reactions.firstOrNull()?.let { react(it.emoji) }
            MessageKey.Like -> react(Emoji("+1", "1f44d"))
            MessageKey.Collapse -> change(MessageChange.Collapse(!message.collapsed))
            MessageKey.Previews -> if (canHide && (message.previewsHidden || message.body.hasLinkPreviews)) change(MessageChange.HidePreviews(!message.previewsHidden))
            MessageKey.Unread -> unreadFrom?.invoke()
            MessageKey.Star -> change(MessageChange.Star(!message.starred))
        }
    }
}
