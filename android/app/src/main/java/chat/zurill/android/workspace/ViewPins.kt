package chat.zurill.android.workspace

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

internal fun Workspace.pinSubscriptions(disconnected: Boolean): Map<Long, Subscription>? =
    subscriptions.takeIf { mutesLoaded && !subscriptionsStale && !disconnected && problem != Problem.Forbidden && problem != Problem.Unsubscribed }

/** A missing subscription must never fall back to a name from history or a stored topic. */
internal fun ViewPin.channelIn(joined: Map<Long, Subscription>?): Channel? =
    joined?.get(channelId)?.channel?.takeIf { it.id == channelId }

internal fun ViewPin.destination(joined: Map<Long, Subscription>?): Action? {
    val channel = channelIn(joined) ?: return null
    return topic?.let { Action.Open(Conversation.Thread(channel, it)) } ?: Action.SelectChannel(channel)
}

/** Bind menu callbacks to the visit that produced them, even if navigation wins a race
 * with a tap. Removal remains possible when a subscription is no longer available. */
internal class ViewPinActions(private val store: WorkspaceStore, private val visit: Long, val scope: String,
                              val joined: Map<Long, Subscription>?, private val state: ViewPinState,
                              private val active: () -> Boolean = { store.state.value.screen.pinScope() == scope },
                              private val beforeOpen: () -> Unit = {}) {
    val items = state.pins(scope)
    val problem = state.problem
    fun dismissProblem() = store.viewPins.dismissProblem()
    fun contains(pin: ViewPin) = state.contains(scope, pin)
    fun available(channelId: Long) = joined?.get(channelId)?.channel?.id == channelId

    // These built-ins open over a Screen, so the underlying screen's scope never identifies the list.
    fun forList(view: BuiltInView, active: () -> Boolean, close: () -> Unit) =
        ViewPinActions(store, visit, view.fragment, joined, state, active, close)

    private fun current(pin: ViewPin): Boolean {
        val now = store.state.value
        return !now.subscriptionsStale && now.visit == visit && active() && store.viewPins.state.value.contains(scope, pin) == contains(pin)
    }

    private fun accessible(pin: ViewPin): Boolean {
        val now = store.state.value.pinSubscriptions(store.disconnected.value)
        return available(pin.channelId) && pin.channelIn(now) == pin.channelIn(joined)
    }

    fun toggle(pin: ViewPin) {
        if (current(pin) && (contains(pin) || accessible(pin))) store.viewPins.toggle(scope, pin)
    }

    fun open(pin: ViewPin) {
        if (!current(pin) || !contains(pin) || !accessible(pin)) return
        val destination = pin.destination(joined) ?: return
        beforeOpen()
        store.dispatch(destination)
    }
}

@Composable
internal fun ViewPinButton(pins: ViewPinActions, manage: () -> Unit) {
    val icon = if (pins.items.any { pins.available(it.channelId) }) R.drawable.ms_push_pin_fill else R.drawable.ms_push_pin
    Tool(icon, stringResource(R.string.view_pins_title), manage)
}

@Composable
internal fun ListPinButton(pins: ViewPinActions, store: WorkspaceStore, state: Workspace) {
    var managing by remember(store, state.visit, pins.scope) { mutableStateOf(false) }
    if (!state.subscriptionsStale) ViewPinButton(pins) { store.interaction(); managing = true }
    if (managing) {
        val preferences by store.preferences.state.collectAsStateWithLifecycle()
        ViewPinManager(pins, state, preferences, store::pinTopics) { managing = false }
    }
}

@Composable
internal fun ViewPinProblem(pins: ViewPinActions) {
    val problem = pins.problem ?: return
    Row(Modifier.padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        ProblemText(problem, Modifier.weight(1f).padding(vertical = 8.dp))
        Tool(R.drawable.ms_close, stringResource(R.string.close), pins::dismissProblem)
    }
}

private fun ViewPin.label(channel: Channel, empty: String): String =
    topic?.let { "#${channel.name} › ${it.ifEmpty { empty }}" } ?: "#${channel.name}"

@Composable
internal fun ViewPinShortcuts(pins: ViewPinActions) {
    val visible = remember(pins) { pins.items.mapNotNull { pin -> pin.channelIn(pins.joined)?.let { pin to it } } }
    if (visible.isEmpty()) return
    val empty = LocalEmptyTopic.current
    key(pins.scope) {
        LazyRow(contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(visible) { (pin, channel) ->
                val label = pin.label(channel, empty)
                Box {
                    // Keep the visual strip slim while both actions have full-height touch targets.
                    Box(Modifier.matchParentSize().padding(vertical = 7.dp).background(palette.surfaceContainerHigh, control))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Row(Modifier.widthIn(min = 48.dp, max = 224.dp).heightIn(min = 48.dp)
                            .clickable(role = Role.Button) { pins.open(pin) }.padding(start = 12.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (channel.private) ChannelSymbol(channel)
                            Text(label, style = type.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        val remove = stringResource(R.string.view_pins_unpin, label)
                        IconButton({ pins.toggle(pin) }, Modifier.size(48.dp).semantics { contentDescription = remove }) {
                            Symbol(R.drawable.ms_close, Modifier.size(16.dp), palette.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ViewPinManager(pins: ViewPinActions, state: Workspace, preferences: PreferenceState,
                            topics: suspend (Channel) -> List<Topic>, close: () -> Unit) {
    var adding by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Channel?>(null) }
    var filter by remember { mutableStateOf("") }
    val list = rememberLazyListState()
    val channel = selected?.takeIf { pins.joined?.get(it.id)?.channel == it }
    fun back() {
        when {
            selected != null -> selected = null
            adding -> { adding = false; filter = "" }
            else -> close()
        }
    }
    Dialog(::back, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = palette.surface) {
            Column(Modifier.safeDrawingPadding().wrapContentWidth().widthIn(max = 720.dp).fillMaxSize()) {
                val focus = LocalFocusManager.current
                Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (adding) Tool(R.drawable.ms_chevron_left, stringResource(R.string.back)) { focus.clearFocus(); back() }
                    val title = when {
                        channel != null -> stringResource(R.string.view_pins_topics, channel.name)
                        adding -> stringResource(R.string.view_pins_add)
                        else -> stringResource(R.string.view_pins_title)
                    }
                    Text(title, Modifier.weight(1f).padding(start = if (adding) 0.dp else 12.dp).semantics { heading() },
                        style = type.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Tool(R.drawable.ms_close, stringResource(R.string.close), close)
                }
                ViewPinProblem(pins)
                when {
                    state.subscriptionsStale -> PinNotice(R.string.view_pins_waiting)
                    !adding -> PinnedItems(pins, { list.requestScrollToItem(0); adding = true }, close)
                    pins.joined == null || selected != null && channel == null -> PinNotice(R.string.view_pins_waiting)
                    channel == null -> PinChannels(pins, state, list, filter, { filter = it }) { focus.clearFocus(); selected = it }
                    else -> key(channel) { PinTopics(pins, channel, state, preferences, topics) }
                }
            }
        }
    }
}

@Composable
private fun PinnedItems(pins: ViewPinActions, add: () -> Unit, close: () -> Unit) {
    val empty = LocalEmptyTopic.current
    LazyColumn(Modifier.fillMaxWidth()) {
        item {
            PinNotice(R.string.view_pins_help)
            TextButton(add, Modifier.padding(horizontal = 8.dp)) {
                Symbol(R.drawable.ms_add)
                Text(stringResource(R.string.view_pins_add), Modifier.padding(start = 8.dp))
            }
        }
        itemsIndexed(pins.items) { index, pin ->
            val channel = pin.channelIn(pins.joined)
            val title = if (channel == null) stringResource(R.string.view_pins_unavailable, index + 1) else pin.label(channel, empty)
            HorizontalDivider(color = palette.outlineVariant)
            Row(Modifier.padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).heightIn(min = 48.dp).clickable(enabled = channel != null, role = Role.Button) {
                    close()
                    pins.open(pin)
                }.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (channel?.private == true) ChannelSymbol(channel)
                    Text(title, color = if (channel == null) palette.onSurfaceVariant else palette.onSurface)
                }
                Tool(R.drawable.ms_close, stringResource(R.string.view_pins_unpin, title)) { pins.toggle(pin) }
            }
        }
    }
}

@Composable
private fun PinFilter(value: String, hint: Int, list: LazyListState, update: (String) -> Unit) {
    val focus = LocalFocusManager.current
    fun change(next: String) {
        update(next)
        list.requestScrollToItem(0)
    }
    Field(value, ::change, stringResource(hint), Modifier.padding(horizontal = 16.dp), icon = R.drawable.ms_search,
        keyboard = KeyboardOptions(imeAction = ImeAction.Done), actions = KeyboardActions(onDone = { focus.clearFocus() })) {
        if (value.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { change("") }
    }
    Spacer(Modifier.height(8.dp))
    HorizontalDivider(color = palette.outlineVariant)
}

@Composable
private fun PinChannels(pins: ViewPinActions, state: Workspace, list: LazyListState, query: String,
                        update: (String) -> Unit, topics: (Channel) -> Unit) {
    PinFilter(query, R.string.filter_channels, list, update)
    val channels = remember(state.subscriptions, pins.joined) { state.channels.filter { pins.joined?.get(it.id)?.channel == it } }
    val matches = remember(channels, query) {
        val text = query.trim().removePrefix("#")
        channels.filter { it.name.contains(text, ignoreCase = true) }
    }
    LazyColumn(Modifier.fillMaxWidth(), state = list) {
        item { PinNotice(when {
            channels.isEmpty() -> R.string.view_pins_no_channels
            matches.isEmpty() -> R.string.no_matches
            else -> R.string.view_pins_choose
        }) }
        items(matches, key = Channel::id) { channel ->
            Row(Modifier.padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                PinChoice(pins, ViewPin(channel.id), channel, channel.name, Modifier.weight(1f))
                val label = stringResource(R.string.view_pins_topics, channel.name)
                TextButton({ topics(channel) }, Modifier.semantics { contentDescription = label }) {
                    Text(stringResource(R.string.channel_topics))
                    Symbol(R.drawable.ms_chevron_right, Modifier.size(16.dp))
                }
            }
            HorizontalDivider(Modifier.padding(start = 16.dp), color = palette.outlineVariant)
        }
    }
}

@Composable
private fun PinTopics(pins: ViewPinActions, channel: Channel, state: Workspace, preferences: PreferenceState,
                      load: suspend (Channel) -> List<Topic>) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val list = rememberLazyListState()
    var query by remember { mutableStateOf("") }
    var retry by remember { mutableIntStateOf(0) }
    var topics by remember(retry, state.permissionVersion) { mutableStateOf<List<Topic>?>(null) }
    var problem by remember(retry, state.permissionVersion) { mutableStateOf<Problem?>(null) }
    LaunchedEffect(lifecycle, channel, state.permissionVersion, retry) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            topics = null
            problem = null
            try { topics = load(channel) } catch (e: ChatFailure) { problem = e.problem }
        }
    }
    PinFilter(query, R.string.filter_topics, list) { query = it }
    val rows = topics
    val failure = problem
    if (failure != null) {
        Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            ProblemText(failure, Modifier.weight(1f))
            TextButton({ retry++ }) { Text(stringResource(R.string.retry)) }
        }
    } else if (rows == null) LinearProgressIndicator(Modifier.fillMaxWidth())
    else {
        val order = state.topicOrder(channel, preferences)
        val empty = LocalEmptyTopic.current
        val ranked = remember(rows, order) { rows.orderedBy(order) }
        val matches = remember(ranked, query, empty) {
            val filter = TopicFilter(query = query)
            ranked.filter { filter.matches(it, TopicVisibility.Default, empty) }
        }
        LazyColumn(Modifier.fillMaxWidth(), state = list) {
            if (matches.isEmpty()) item { PinNotice(if (rows.isEmpty()) R.string.view_pins_no_topics else R.string.no_matches) }
            items(matches) { topic ->
                PinChoice(pins, ViewPin(channel.id, topic.name), channel, topic.name.ifEmpty { empty }, Modifier.fillMaxWidth())
                HorizontalDivider(Modifier.padding(start = 16.dp), color = palette.outlineVariant)
            }
        }
    }
}

@Composable
private fun PinChoice(pins: ViewPinActions, pin: ViewPin, channel: Channel, title: String, modifier: Modifier) {
    val pinned = pins.contains(pin)
    val action = stringResource(if (pinned) R.string.view_pins_unpin else R.string.view_pins_pin, pin.label(channel, LocalEmptyTopic.current))
    Row(modifier.heightIn(min = 48.dp).clickable(role = Role.Button) { pins.toggle(pin) }
        .semantics { contentDescription = action; selected = pinned }
        .padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Symbol(if (pinned) R.drawable.ms_push_pin_fill else R.drawable.ms_push_pin,
            Modifier.size(20.dp), if (pinned) palette.secondary else palette.onSurfaceVariant)
        if (pin.topic == null) ChannelSymbol(channel)
        Text(title, Modifier.weight(1f))
    }
}

@Composable
private fun PinNotice(label: Int) {
    Text(stringResource(label), Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
        color = palette.onSurfaceVariant, style = type.bodySmall)
}
