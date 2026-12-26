package chat.zurill.android.workspace

import android.view.KeyEvent
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.core.*
import kotlinx.coroutines.launch

/** LazyColumn always receives newest first, even when reverseLayout puts it at the bottom. */
internal fun List<Long>.displayIndex(id: Long?): Int {
    val index = binarySearch(id ?: return -1)
    return if (index < 0) -1 else lastIndex - index
}

/** Layout offsets have the opposite sign to scroll offsets, in either layout direction. */
internal fun List<Long>.replacementPosition(first: Long, visible: () -> List<Pair<Long, Int>>): Pair<Int, Int>? {
    val found = binarySearch(first)
    if (found >= 0 || isEmpty()) return null
    for ((id, offset) in visible()) {
        val index = displayIndex(id)
        if (index >= 0) return index to -offset
    }
    // A tall post or a bulk deletion can leave no other visible key.
    val older = -found - 2
    return (lastIndex - older.coerceAtLeast(0)) to 0
}

internal fun List<Long>.focusTarget(from: Long?, forward: Boolean, visible: () -> List<Long>): Long? {
    if (from == null) {
        val candidates = visible().filter { binarySearch(it) >= 0 }
        return if (forward) candidates.minOrNull() else candidates.maxOrNull()
    }
    val index = binarySearch(from)
    if (index < 0) return null
    return getOrNull(if (forward) index + 1 else index - 1)
}

internal enum class MessageKey(val label: Int, val keys: String, val character: Char? = null) {
    Next(R.string.shortcut_messages, "↓ ↑  ·  J K", 'j'),
    Previous(R.string.shortcut_messages, "K", 'k'),
    Oldest(R.string.oldest_message, "Home"),
    Newest(R.string.newest_message, "End / Shift + G"),
    PageUp(R.string.shortcut_page_up, "PgUp / Shift + K"),
    PageDown(R.string.shortcut_page_down, "PgDn / Shift + J / Space"),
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
    private val viewport = FocusRequester()
    private var navigate: ((Long?, Boolean) -> Boolean)? = null
    private var scroll: ((MessageKey) -> Unit)? = null
    private var scrollDownTime: Long? = null

    fun enter(down: Boolean) = navigate?.invoke(null, down) == true

    // Keep Space on the transcript after paging. Clearing focus would give Android's
    // default focus target (often the Back button) the next activation key.
    fun viewportKeys() = Modifier.focusRequester(viewport).onKeyEvent { event ->
        val key = event.nativeKeyEvent
        key.deviceId >= 0 && key.flags and KeyEvent.FLAG_SOFT_KEYBOARD == 0 && scrollKey(key)
    }.focusable()

    fun scrollKey(key: KeyEvent): Boolean {
        val move = scroll ?: return false
        val action = if (key.hasNoModifiers()) when (key.keyCode) {
            KeyEvent.KEYCODE_MOVE_HOME -> MessageKey.Oldest
            KeyEvent.KEYCODE_MOVE_END -> MessageKey.Newest
            KeyEvent.KEYCODE_PAGE_UP -> MessageKey.PageUp
            KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_SPACE -> MessageKey.PageDown
            else -> return false
        } else if (key.hasModifiers(KeyEvent.META_SHIFT_ON)) when (key.unicodeChar.toChar()) {
            'G' -> MessageKey.Newest
            'J' -> MessageKey.PageDown
            'K' -> MessageKey.PageUp
            else -> return false
        } else return false
        // Android may consume the first navigation DOWN after a tap to leave touch mode.
        // Its unhandled UP still belongs to this view. Never jump twice for a normal press.
        when (key.action) {
            KeyEvent.ACTION_DOWN -> if (key.repeatCount == 0) {
                scrollDownTime = key.downTime
                move(action)
            }
            KeyEvent.ACTION_UP -> if (!key.isCanceled && key.downTime != scrollDownTime && !key.isShiftPressed &&
                key.keyCode != KeyEvent.KEYCODE_SPACE) move(action)
        }
        return true
    }

    @Composable
    fun Bind(list: LazyListState, messages: List<Message>, ids: List<Long>, state: Workspace, positioned: Boolean, leading: Int, dispatch: (Action) -> Unit) {
        val results = state.screen is Screen.Results
        val muted = state.mutedUsers
        val scope = rememberCoroutineScope()
        val order = remember(messages, muted) {
            if (muted.isEmpty()) ids else messages.mapNotNull { if (it.sender.id in muted || it.conversation.mutedDirect(muted)) null else it.id }
        }
        // A server jump replaces the window. Wait for the new layout before moving keyboard
        // focus, and don't take it back from a text field while the request is in flight.
        var pending by remember { mutableStateOf<Pair<Long, Boolean>?>(null) }
        val view = LocalView.current
        val current by rememberUpdatedState(state)
        val overlap = with(LocalDensity.current) { 56.dp.toPx() }
        DisposableEffect(list, results, overlap) {
            scroll = { action ->
                if (action == MessageKey.PageUp || action == MessageKey.PageDown) {
                    pending = null
                    val older = (action == MessageKey.PageDown) == results
                    // A tall message can span several screens. Keep the viewport, rather
                    // than pulling an offscreen sender back into view to give it focus.
                    val height = list.layoutInfo.viewportSize.height.toFloat()
                    val distance = height - minOf(overlap, height / 2)
                    if (if (older) list.canScrollForward else list.canScrollBackward) {
                        viewport.requestFocus()
                        scope.launch { list.scrollBy(if (older) distance else -distance) }
                    } else if (!current.loading) dispatch(if (older) Action.Older else Action.Newer)
                } else {
                    val oldest = action == MessageKey.Oldest
                    pending = current.jump + 1 to oldest
                    dispatch(Action.JumpBoundary(oldest))
                }
            }
            onDispose { scroll = null }
        }
        LaunchedEffect(pending, state.jump, state.loading, positioned, order) {
            val (expected, oldest) = pending ?: return@LaunchedEffect
            if (state.loading || state.jump == expected && !positioned && messages.isNotEmpty()) return@LaunchedEffect
            if (state.jump == expected && order.isNotEmpty()) {
                val id = if (oldest) order.first() else order.last()
                if (headers[id] == null) list.showAnchor(ids.displayIndex(id) + leading, id, !results)
                withFrameNanos {
                    val input = view.context.getSystemService(InputMethodManager::class.java)
                    if (view.hasWindowFocus() && input?.isAcceptingText != true) headers[id]?.requestFocus()
                }
            }
            pending = null
        }
        DisposableEffect(list, ids, order, results, leading) {
            var active = true
            navigate = move@{ from, down ->
                val id = order.focusTarget(from, down != results) {
                    list.layoutInfo.visibleItemsInfo.mapNotNull { it.key as? Long }
                } ?: return@move false
                headers[id]?.let { return@move it.requestFocus() }
                val index = ids.displayIndex(id)
                scope.launch {
                    list.scrollToItem(index + leading)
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
            if (scrollKey(key)) return@onPreviewKeyEvent true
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
            MessageKey.Next, MessageKey.Previous, MessageKey.Oldest, MessageKey.Newest, MessageKey.PageUp, MessageKey.PageDown -> Unit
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
            MessageKey.Image -> if (!message.collapsed && message.widget == null) message.body.images(client.uploadHost).firstOrNull()?.let(downloads::open)
            MessageKey.Link -> copy(message)
            MessageKey.Quote -> inspect(Detail.Quote)
            MessageKey.Forward -> if (!message.collapsed) dispatch(Action.SelectMessages(message.id, forward = true))
            MessageKey.React -> dispatch(Action.PickReactions(message.id))
            MessageKey.FirstReaction -> if (!message.collapsed) message.reactions.firstOrNull()?.let { react(it.emoji) }
            MessageKey.Like -> react(Emoji("+1", "1f44d"))
            MessageKey.Collapse -> change(MessageChange.Collapse(!message.collapsed))
            MessageKey.Previews -> if (canHide && (message.previewsHidden || message.body.hasLinkPreviews)) change(MessageChange.HidePreviews(!message.previewsHidden))
            MessageKey.Unread -> unreadFrom?.invoke()
            MessageKey.Star -> change(MessageChange.Star(!message.starred))
        }
    }
}
