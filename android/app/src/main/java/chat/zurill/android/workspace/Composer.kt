package chat.zurill.android.workspace

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.contextmenu.builder.item
import androidx.compose.foundation.text.contextmenu.modifier.appendTextContextMenuComponents
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.*

@Composable
internal fun ColumnScope.MessageInput(state: Workspace, store: WorkspaceStore, preferences: PreferenceState, chat: Conversation?,
                                      allowed: Boolean, view: Inspection? = null, submit: () -> Unit,
                                      expanded: Boolean = false, expand: (() -> Unit)? = null,
                                      saved: SavedComposer? = null, saving: Boolean = false,
                                      focus: FocusRequester = remember { FocusRequester() },
                                      editor: MutableState<TextFieldValue?> = remember(view?.id) { mutableStateOf(null) }) {
    val edit = saved?.selection?.collectAsStateWithLifecycle()?.value ?: view?.edit
    val text = edit?.text ?: state.draft
    val busy = saving || view != null && state.changing != null
    val reply = saved == null && view == null
    val tools = saved?.tools ?: if (view == null) store.composer else store.editTools
    var editing by editor
    val value = editing?.takeIf { it.text == text } ?: TextFieldValue(text,
        if (edit == null) TextRange(text.length) else TextRange(edit.start, edit.end))
    SideEffect { editing = value }
    val keyboard = LocalSoftwareKeyboardController.current
    val context = LocalContext.current
    val rules = store.composer.linkifiers.collectAsStateWithLifecycle().value
    val shortcuts = remember(rules) { LinkShortcuts(rules) }
    var paste by remember(state.visit, view?.id) { mutableStateOf<LinkPaste?>(null) }
    var largePaste by remember(state.visit, view?.id) { mutableStateOf<PastedText?>(null) }
    var toolbarFocused by remember(state.visit, view?.id) { mutableStateOf(false) }
    var timePicker by remember { mutableStateOf(false) }
    var emojiPicker by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    var dismissal by remember { mutableStateOf<Selection?>(null) }
    val selection = Selection(value.text, value.selection.min, value.selection.max)
    val applied = paste?.takeIf { it.current == selection }
    val conversion = largePaste?.displayed(selection, applied)
    if (largePaste != null && conversion == null) SideEffect { largePaste = null }
    val plain = applied?.plain?.takeUnless { it == selection }
    if (paste != null && applied == null) SideEffect { paste = null }
    val dismissed = dismissal == selection
    var keys by remember(chat?.key) { mutableStateOf(false) }
    var composing by remember(store, state.visit, chat?.key) { mutableStateOf(false) }
    if (keys) SendKeys(preferences, store.preferences::set) { keys = false }
    val active = !busy && (!reply || state.inspection == null)
    val cursor = if (focused && !dismissed && active) selection else null
    val channels = remember(state.subscriptions) { state.channels }
    val mention = remember(cursor) { cursor?.mentionQuery() }
    val emoji = remember(cursor) { cursor?.emojiQuery() }
    val code = remember(cursor) { cursor?.codeQuery() }
    val header = remember(selection) { selection.untaggedHeader() }
    val link = remember(cursor, chat, channels) {
        cursor?.channelQuery(channels, (chat as? Conversation.Thread)?.channel)
    }
    fun change(next: TextFieldValue) {
        if (saved != null && !saved.change(Selection(next.text, next.selection.min, next.selection.max))) return
        if (next.text != value.text || next.selection != value.selection) dismissal = null
        editing = next
        if (view != null) store.updateEdit(view, Selection(next.text, next.selection.min, next.selection.max))
        else if (reply && next.text != value.text) {
            store.dispatch(Action.Edit(next.text))
            store.dispatch(Action.Typing())
        }
    }
    if (applied?.pending != null) LaunchedEffect(applied, active, focused, shortcuts) {
        if (!active || !focused || applied.pending !== shortcuts) {
            if (paste === applied) paste = applied.stop()
            return@LaunchedEffect
        }
        val result = withContext(Dispatchers.Default) { applied.finish() }
        // An IME event or a send can beat recomposition. Recheck both the field and the store.
        val live = store.state.value
        val current = if (saved != null) saved.editable(selection)
            else if (view == null) live.inspection == null && live.draft == selection.text
            else live.changing == null && live.inspection?.info === view.info && live.inspection?.edit == selection
        if (paste !== applied) return@LaunchedEffect
        if (editing != value || !current || live.visit != state.visit || !focused || store.composer.linkifiers.value != rules) {
            paste = applied.stop()
            return@LaunchedEffect
        }
        paste = result.takeIf { it.current != it.plain }
        if (result.current != selection) change(TextFieldValue(result.current.text, TextRange(result.current.start)))
    }
    fun input(next: TextFieldValue) {
        // Ignore the field's automatic deselection when focus moves to another control.
        if (!focused && next.text == value.text && next.selection.collapsed && !value.selection.collapsed) return
        if (next.composition == null && next.selection.collapsed && next.selection.start - selection.start >= 3) {
            val inserted = Selection(next.text, next.selection.start)
            largePaste = PastedText.from(selection, inserted)
            val cells = if (next.text.length - inserted.start == selection.text.length - selection.end &&
                next.text.regionMatches(0, selection.text, 0, selection.start) &&
                next.text.regionMatches(inserted.start, selection.text, selection.end, selection.text.length - selection.end))
                selection.spreadsheetPaste(next.text.substring(selection.start, inserted.start)) else null
            val formatted = cells ?: store.links.topics.formatPaste(selection, inserted, state, preferences.featureLevel,
                shortcuts.takeIf { rules.isNotEmpty() })
            if (formatted != null) {
                paste = formatted
                change(TextFieldValue(formatted.current.text, TextRange(formatted.current.start)))
                return
            }
        }
        val list = if (next.selection.collapsed) selection.continueList(next.text, next.selection.start) else null
        change(if (list == null) next else TextFieldValue(list.text, TextRange(list.start)))
    }
    fun transform(action: (Selection) -> Selection) {
        if (saved != null && !saved.editable(selection)) return
        val result = action(selection)
        change(TextFieldValue(result.text, TextRange(result.start, result.end)))
        focus.requestFocus()
        keyboard?.show()
    }
    fun apply(format: Format) = transform { it.format(format) }
    fun insertFormatted(result: LinkPaste) {
        largePaste = PastedText.from(selection, result.plain)
        paste = result
        transform { result.current }
    }
    fun pasteFormatted() {
        val formatted = context.readClip().formatted(selection)
        if (formatted != null) insertFormatted(formatted)
        else Toast.makeText(context, R.string.no_copied_format, Toast.LENGTH_SHORT).show()
    }
    val snippetTarget = SnippetTarget(state.visit, view?.id, selection)
    val snippets = LocalSavedFeatures.current.available(CollectionKind.Snippets)
    val library = saved?.snippets ?: store.library
    fun openSnippets() {
        if (active && snippets) library.open(CollectionKind.Snippets, snippetTarget)
    }
    if (active) LibraryDialog(store, library, chat, text, snippetTarget) { entry ->
        val next = if (saved != null) saved.pickSnippet(entry, snippetTarget) else store.pickSnippet(entry, snippetTarget)
        if (next != null) transform { next }
    }
    fun trigger(prefix: String) = transform { selection ->
        val previous = selection.text.getOrNull(selection.start - 1)
        selection.insert(if (previous == null || previous.isWhitespace()) prefix else " $prefix")
    }
    val callLinks = saved?.calls ?: store.calls
    val calls by callLinks.options.collectAsStateWithLifecycle()
    fun writable() = saved?.canAttach() ?: store.canAttachUpload(view?.id)
    val posting = saved?.posting?.collectAsStateWithLifecycle()?.value
    val canAttach = active && posting == null && writable()
    val gifs = saved?.gifs ?: store.gifs
    val gifProvider by gifs.available.collectAsStateWithLifecycle()
    val gifPanel by gifs.panel.collectAsStateWithLifecycle()
    gifPanel?.takeIf { it.target.editing == view?.id }?.let { panel ->
        if (!canAttach || panel.target != snippetTarget) LaunchedEffect(panel) { gifs.close() }
        else GifPickerDialog(panel, gifs, state.previews.images) { item ->
            gifs.choose(item, snippetTarget)?.let { next -> transform { next } }
        }
    }
    fun openGifs() {
        val language = preferences.language?.code ?: "en"
        val locale = if (gifProvider == GifProvider.Klipy) {
            val full = android.icu.util.ULocale.addLikelySubtags(android.icu.util.ULocale.forLanguageTag(language))
            "${full.language}_${full.country}"
        } else language
        gifs.open(snippetTarget, locale)
    }
    CallDialog(callLinks, view?.id) { label, url ->
        if (writable()) transform { it.insertCall(label, url) }
    }
    if (emojiPicker) EmojiPicker({ emojiPicker = false }) { choice ->
        emojiPicker = false
        transform { selection ->
            val previous = selection.text.getOrNull(selection.start - 1)
            selection.insert(if (previous == null || previous.isWhitespace()) choice.text else " ${choice.text}")
        }
    }
    if (timePicker) GlobalTimePicker({ timePicker = false }) { instant ->
        timePicker = false
        transform { it.time(instant) }
    }
    val pasteLabel = stringResource(R.string.paste_formatted)
    val field = Modifier.focusRequester(focus).onFocusChanged { focused = it.isFocused }.appendTextContextMenuComponents {
        if (active) item(R.string.paste_formatted, pasteLabel) { close(); pasteFormatted() }
    }.onPreviewKeyEvent { event ->
        if (!event.isCtrlPressed || event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
        when (event.key) {
            Key.V if !event.isShiftPressed && !event.isAltPressed && !event.isMetaPressed -> {
                if (!active || event.nativeKeyEvent.repeatCount != 0) return@onPreviewKeyEvent true
                val clip = context.readClip()
                val formatted = clip.formatted(selection)
                if (formatted != null) {
                    insertFormatted(formatted)
                    return@onPreviewKeyEvent true
                }
                return@onPreviewKeyEvent context.pasteFiles(tools, keyboard = true, clip = clip)
            }
            Key.V if event.isShiftPressed && !event.isAltPressed -> {
                if (active && event.nativeKeyEvent.repeatCount == 0) {
                    val clip = context.readClip()
                    clip?.getItemAt(0)?.text?.let { pasted ->
                        val inserted = selection.insert(pasted.toString())
                        largePaste = PastedText.from(selection, inserted)
                        paste = null
                        transform { inserted }
                    }
                }
            }
            Key.Apostrophe if snippets && !event.isShiftPressed && !event.isAltPressed -> {
                if (event.nativeKeyEvent.repeatCount == 0) openSnippets()
            }
            Key.B -> apply(Format.Bold)
            Key.I -> apply(Format.Italic)
            Key.L if event.isShiftPressed -> apply(Format.Link)
            Key.C if event.isShiftPressed -> apply(Format.InlineCode)
            Key.LeftBracket, Key.RightBracket -> {
                val indented = selection.indentList(event.key == Key.RightBracket) ?: return@onPreviewKeyEvent false
                transform { indented }
            }
            else -> return@onPreviewKeyEvent false
        }
        true
    }
    if (expanded) {
        val hint = stringResource(R.string.message)
        BasicTextField(value, ::input,
            field.fillMaxWidth().weight(1f).padding(horizontal = 16.dp, vertical = 12.dp)
                .semantics { contentDescription = hint }.sendKeys(preferences.enterSends) { if (allowed && !busy) submit() },
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            textStyle = messageType.bodyLarge.copy(color = palette.onSurface), cursorBrush = SolidColor(palette.primary),
        ) { inner ->
            Box(Modifier.fillMaxSize()) {
                if (text.isEmpty()) Text(hint, style = messageType.bodyLarge, color = palette.onSurfaceVariant)
                inner()
            }
        }
        LaunchedEffect(focus) { focus.requestFocus(); keyboard?.show() }
        HorizontalDivider(color = palette.outlineVariant)
    }
    val schedule by store.schedule.state.collectAsStateWithLifecycle()
    val write: (() -> Unit)? = if (active && reply && store.writer != null) ({ composing = true }) else null
    if (write != null && chat != null) key(store, state.visit, chat.key) {
        WriterPanel(store, state, chat, composing, write) { composing = false }
    }
    if (active && schedule == null && saved == null && chat != null) AudienceNotice(store, state, chat, text,
        visible = mention == null && link == null && emoji == null && code == null)
    if (code != null) {
        CodeSuggestions(code, dismiss = { dismissal = selection }, change = { next -> transform { next } })
    } else if (emoji != null && (link == null || emoji.range.start > link.range.start)) {
        EmojiSuggestions(emoji, dismiss = { dismissal = selection }, change = { next -> transform { next } })
    } else if (link != null && (mention == null || link.range.start > mention.range.start)) {
        ChannelSuggestions(link, store, state, channels, dismiss = { dismissal = selection }, change = { next -> transform { next } })
    } else if (mention != null) {
        MentionSuggestions(store.groups, mention, store.client.me.id, chat is Conversation.Thread,
            dismiss = { dismissal = selection }, change = { next -> transform { next } })
    }
    if (conversion != null && canAttach && state.uploadLimitMiB != 0) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton({
                paste = applied?.stop()
                if (saved != null) saved.convertPaste(conversion) else store.convertPaste(conversion, state.visit, view?.id)
            }, Modifier.weight(1f).heightIn(min = 48.dp)) {
                Text(stringResource(R.string.convert_paste), Modifier.fillMaxWidth(), style = type.labelMedium)
            }
            Tool(R.drawable.ms_close, stringResource(R.string.dismiss_conversion)) { largePaste = null }
        }
    }
    if (plain != null && focused && active) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton({ paste = null; transform { plain } }, Modifier.weight(1f).heightIn(min = 48.dp)) {
                Text(stringResource(R.string.undo_link_format), Modifier.fillMaxWidth(), style = type.labelMedium)
            }
            Tool(R.drawable.ms_close, stringResource(R.string.close)) { paste = null }
        }
    } else if (mention == null && link == null && emoji == null && code == null && header == null && focused && active) key(chat?.key) {
        if (rules.isNotEmpty() && applied?.pending == null) key(shortcuts) {
            LinkSuggestion(value, shortcuts) { result -> transform { result }; dismissal = result }
        }
    }
    if (active && (focused || toolbarFocused)) {
        FormattingBar(selection, header, write, { toolbarFocused = it }) { next -> transform { next } }
    }
    Row(Modifier.fillMaxWidth().padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        if (reply || !busy) ComposerMenu(store, !reply, text, write = write, saved = saved,
            previewImages = if (view == null) state.canPreviewUploads(chat)
                else state.messages.messageById(view.id)?.let(state::canPreviewLinkedMedia) == true,
            chat = chat, startAnother = if (!reply || busy || text.isBlank()) null else { draft ->
                if (store.putAside(draft, state.visit)) {
                    focus.requestFocus()
                    keyboard?.show()
                }
            },
            uploadLimitMiB = state.uploadLimitMiB, canAttach = canAttach, emoji = { emojiPicker = true },
            gif = if (gifProvider != null) ::openGifs else null,
            call = if (calls == null || chat == null || !canAttach) null else { { callLinks.open(view?.id) } },
            widget = { if (text.isBlank() && !busy) change(TextFieldValue(it, TextRange(it.length))) },
            format = ::apply, pasteFormatted = ::pasteFormatted, pasteFormula = {
                val formula = context.readClip().formula(selection)
                if (formula != null) insertFormatted(formula)
                else Toast.makeText(context, R.string.no_copied_formula, Toast.LENGTH_SHORT).show()
            }, globalTime = { timePicker = true },
            action = { transform(Selection::toggleAction) }, snippets = if (snippets && active) ::openSnippets else null,
            mention = { trigger("@") }, channelLink = { trigger("#") },
            sendKeys = if (saved != null || preferences.enterSends == null) null else { { keys = true } },
            sendLater = if (!allowed || state.sending || !reply) null else { { store.dispatch(Action.SendLater) } },
            expand = expand.takeUnless { busy || expanded })
        if (expanded) {
            Tool(R.drawable.ms_alternate_email, stringResource(R.string.mention_person_group)) { trigger("@") }
            Tool(R.drawable.ms_mood, stringResource(R.string.insert_emoji)) { emojiPicker = true }
            Spacer(Modifier.weight(1f))
            SendButton(allowed && !busy, busy, submit)
            Spacer(Modifier.width(8.dp))
        } else if (saved != null) {
            Field(value, ::input, stringResource(R.string.saved_content), field.weight(1f),
                KeyboardOptions.Default, maxLines = 9, enabled = !busy, textStyle = messageType.bodyLarge) {}
        } else if (view == null) {
            MessageField(value, busy, allowed, preferences.enterSends, field.weight(1f), ::input, submit)
        } else {
            Field(value, ::input, stringResource(R.string.message), field.weight(1f).sendKeys(preferences.enterSends, submit),
                KeyboardOptions.Default, maxLines = 9, enabled = !busy, textStyle = messageType.bodyLarge) {}
        }
    }
}

@Composable
internal fun MessageCounter(count: Int, limit: Int, modifier: Modifier = Modifier) {
    if (count == 0 || limit - count > (limit / 10).coerceIn(1, 200)) return
    val over = count > limit
    Text(stringResource(if (over) R.string.message_too_long else R.string.message_count, count, limit),
        modifier.semantics { if (over) liveRegion = LiveRegionMode.Polite },
        style = type.bodySmall, color = if (over) palette.error else palette.onSurfaceVariant)
}

@Composable
internal fun PostingNotice(issue: PostingIssue, retry: (() -> Unit)? = null, topics: (() -> Unit)? = null) {
    val message = when (issue) {
        PostingIssue.Checking -> R.string.checking_posting
        PostingIssue.Unavailable -> R.string.post_channel_unavailable
        PostingIssue.Join -> R.string.post_join_required
        PostingIssue.ReadOnly -> R.string.post_read_only
        PostingIssue.RepliesOnly -> R.string.post_replies_only
        PostingIssue.DirectDenied -> R.string.post_direct_denied
        PostingIssue.DirectStart -> R.string.post_direct_start
        PostingIssue.DirectHistory -> R.string.post_direct_history
        PostingIssue.Retry -> R.string.post_check_failed
    }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(message), Modifier.weight(1f).padding(vertical = 8.dp), style = type.bodySmall,
            color = if (issue == PostingIssue.Retry) palette.error else palette.onSurfaceVariant)
        if ((issue == PostingIssue.Retry || issue == PostingIssue.DirectHistory) && retry != null) TextButton(retry) { Text(stringResource(R.string.retry)) }
        if (issue == PostingIssue.RepliesOnly && topics != null) TextButton(topics) { Text(stringResource(R.string.channel_topics)) }
    }
}

@Composable
internal fun ColumnScope.Composer(state: Workspace, store: WorkspaceStore, preferences: PreferenceState,
                                  dispatch: (Action) -> Unit, expanded: Boolean, expand: () -> Unit, focus: FocusRequester,
                                  editor: MutableState<TextFieldValue?>) {
    val chat = (state.screen as Screen.Thread).chat
    val keyboard = LocalSoftwareKeyboardController.current
    var review by remember(chat, state.draft) { mutableStateOf<SendAttempt?>(null) }
    fun send() {
        val attempt = store.localDrafts.value.find { it.key == chat.key }?.retry
        if (attempt != null && attempt.duplicateRisk(store.preferences.state.value.featureLevel)) review = attempt
        else dispatch(Action.Send)
    }
    review?.let { attempt ->
        AlertDialog(onDismissRequest = { review = null }, containerColor = palette.surface,
            title = { Text(stringResource(R.string.send_again), style = type.titleLarge) },
            text = { Text(stringResource(R.string.duplicate_risk)) },
            confirmButton = { TextButton({
                review = null
                if (store.localDrafts.value.any { it.key == chat.key && it.retry == attempt }) dispatch(Action.Send)
            }) { Text(stringResource(R.string.send_again)) } },
            dismissButton = { TextButton({ review = null; keyboard?.hide(); store.lookup.close(); dispatch(Action.Latest) }) { Text(stringResource(R.string.check_latest)) } })
    }
    state.sendProblem?.let { problem ->
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            ProblemText(problem, Modifier.weight(1f).padding(vertical = 8.dp))
            if (problem == Problem.Send || problem == Problem.SendPending) {
                TextButton({ keyboard?.hide(); store.lookup.close(); dispatch(Action.Latest) }) { Text(stringResource(R.string.check_latest)) }
            }
            Tool(R.drawable.ms_close, stringResource(R.string.close)) { dispatch(Action.DismissSendProblem) }
        }
    }
    val issue = state.topicIssue(chat)
    if (preferences.syncComposer && state.draft.isEmpty() && !state.sending) {
        val destinations by store.serverDraftDestinations.collectAsStateWithLifecycle()
        if (chat.key in destinations) TextButton({ store.library.open(CollectionKind.Drafts) }, Modifier.padding(start = 8.dp)) {
            Text(stringResource(R.string.draft_sync_available))
        }
    } else if (preferences.syncComposer && state.draft.isNotEmpty()) {
        val drafts by store.localDrafts.collectAsStateWithLifecycle()
        val issues by store.draftSyncIssues.collectAsStateWithLifecycle()
        val token = drafts.firstOrNull { it.key == chat.key }?.sync?.token
        token?.let(issues::get)?.let { problem ->
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                val label = when (problem) {
                    DraftSyncIssue.Conflict -> R.string.draft_sync_conflict
                    DraftSyncIssue.Unavailable -> R.string.draft_sync_unavailable
                    DraftSyncIssue.Unconfirmed -> R.string.draft_sync_unconfirmed
                }
                Text(stringResource(label), Modifier.weight(1f).padding(vertical = 8.dp), style = type.bodySmall, color = palette.error)
                if (problem == DraftSyncIssue.Unavailable) TextButton(store::checkDraftSync) { Text(stringResource(R.string.retry)) }
                else TextButton({ store.library.open(CollectionKind.Drafts) }) { Text(stringResource(R.string.server_drafts)) }
            }
        }
    }
    val moved = state.topicMoves[chat.key]
    val posting = state.postingIssue(chat)
    val allowed = issue == null && moved == null && state.deletingTopic != chat.key && posting == null
    if (allowed && chat is Conversation.Thread && state.mutesLoaded && state.draft.isNotBlank() &&
        chat.visibility(state.policies, state.subscriptions) == TopicVisibility.Muted &&
        (chat.topic.isNotEmpty() || preferences.featureLevel >= 334)) {
        val subscription = state.subscriptions[chat.channel.id]
        val next = if (subscription?.options?.muted == true) TopicVisibility.Unmuted else TopicVisibility.Default
        var dismissed by remember(state.visit) { mutableStateOf(false) }
        if (!dismissed && subscription?.channel == chat.channel && next.supported(preferences.featureLevel)) {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.reply_muted_topic), Modifier.weight(1f), style = type.bodySmall, color = palette.onSurfaceVariant)
                TextButton({ dispatch(Action.SetVisibility(next)) }, enabled = state.changing == null && !state.markingRange) {
                    Text(stringResource(R.string.unmute_topic))
                }
                Tool(R.drawable.ms_close, stringResource(R.string.close)) { dismissed = true }
            }
        }
    }
    if (moved != null && chat is Conversation.Thread) {
        MoveNotice(chat, moved, state.moveReview, store)
    }
    if (posting != null && moved == null) {
        PostingNotice(posting, { dispatch(Action.Refresh) }, (chat as? Conversation.Thread)?.let { { dispatch(Action.OpenChannel(it.channel)) } })
    } else if (issue != null && chat is Conversation.Thread) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(issue.label(state.topicRules), Modifier.weight(1f), style = type.bodySmall, color = palette.error)
            TextButton({ dispatch(Action.OpenChannel(chat.channel)) }) { Text(stringResource(R.string.channel_topics)) }
        }
    }
    val count = remember(state.draft) { state.draft.messageLength() }
    MessageCounter(count, preferences.messageLimit, Modifier.padding(horizontal = 16.dp))
    MessageInput(state, store, preferences, chat, allowed && count in 1..preferences.messageLimit, submit = ::send,
        expanded = expanded, expand = expand, focus = focus, editor = editor)
}

@Composable
private fun LinkSuggestion(value: TextFieldValue, shortcuts: LinkShortcuts, replace: (Selection) -> Unit) {
    val current = Selection(value.text, value.selection.min, value.selection.max)
    var undone by remember { mutableStateOf<Pair<Selection, Selection>?>(null) }
    var suggestion by remember(current) { mutableStateOf<LinkShortcut?>(null) }
    var hidden by remember(current) { mutableStateOf(false) }
    val restore = undone?.takeIf { it.second == current }?.first
    LaunchedEffect(current, hidden, restore) {
        if (restore == null) {
            undone = null
            if (!hidden && current.text.contains("://")) suggestion = withContext(Dispatchers.Default) { shortcuts.suggest(current) }
        }
    }
    val offer = suggestion
    if (hidden || restore == null && offer == null) return
    HorizontalDivider(color = palette.outlineVariant)
    Row(Modifier.fillMaxWidth().padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton({
            if (restore != null) {
                undone = null
                replace(restore)
            } else if (offer != null) {
                val next = offer.apply()
                undone = current to next
                replace(next)
            }
        }, Modifier.weight(1f).heightIn(min = 48.dp)) {
            Text(if (restore != null) stringResource(R.string.restore_original_url) else stringResource(R.string.use_shortcut, offer!!.replacement),
                Modifier.fillMaxWidth(), maxLines = 2, overflow = TextOverflow.Ellipsis, style = type.labelMedium)
        }
        Tool(R.drawable.ms_close, stringResource(R.string.close)) { hidden = true; undone = null }
    }
}

@Composable
private fun MessageField(value: TextFieldValue, sending: Boolean, allowed: Boolean, enterSends: Boolean?, modifier: Modifier, change: (TextFieldValue) -> Unit, send: () -> Unit) {
    val ready = allowed && value.text.isNotBlank() && !sending
    val style = messageType.bodyLarge
    // Keep room for the conversation and keyboard. One line would switch Field to single-line input.
    val lineHeight = with(LocalDensity.current) { style.fontSize.toDp() * style.lineHeight.value }
    val lines = (144.dp / lineHeight).toInt().coerceIn(2, 6)
    Field(value, change, stringResource(R.string.message),
        modifier.sendKeys(enterSends) { if (ready) send() }
            .padding(start = 2.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
        keyboard = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences), maxLines = lines, textStyle = style) {
        SendButton(ready, sending, send)
    }
}

@Composable
private fun SendButton(ready: Boolean, sending: Boolean, send: () -> Unit) {
    IconButton(send, enabled = ready, modifier = Modifier.size(48.dp)) {
        Surface(shape = control, color = if (ready) palette.primary else palette.surfaceContainerHigh) {
            if (sending) CircularProgressIndicator(Modifier.padding(8.dp).size(16.dp), strokeWidth = 2.dp)
            else Icon(painterResource(R.drawable.ms_arrow_upward), stringResource(R.string.send),
                Modifier.padding(6.dp).size(20.dp), tint = if (ready) palette.onPrimary else palette.onSurfaceVariant)
        }
    }
}

@Composable
private fun GlobalTimePicker(close: () -> Unit, insert: (ZonedDateTime) -> Unit) {
    val context = LocalContext.current
    val now = remember { ZonedDateTime.now() }
    val use24 = LocalClock.current.use24
    var date by remember { mutableStateOf<LocalDate?>(null) }
    val submit by rememberUpdatedState(insert)
    DisposableEffect(context, date, use24) {
        val day = date
        val dialog = if (day == null) DatePickerDialog(context, { _, y, m, d -> date = LocalDate.of(y, m + 1, d) },
            now.year, now.monthValue - 1, now.dayOfMonth)
        else TimePickerDialog(context, { _, h, m -> submit(day.atTime(h, m).atZone(now.zone)) },
            now.hour, now.minute, use24)
        dialog.setOnCancelListener { close() }
        dialog.show()
        onDispose { dialog.dismiss() }
    }
}

@Composable
internal fun NewTopic(channel: Channel, rules: TopicRules, policy: TopicPolicy, posting: PostingIssue?, close: () -> Unit, open: (Conversation.Thread) -> Unit) {
    var title by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val name = rules.canonical(title)
    val issue = rules.issue(title, policy)
    val known = name.isNotEmpty() || policy != TopicPolicy.Inherit || rules.allowEmpty != null
    val ready = known && issue == null && posting == null
    fun proceed() { if (ready) open(Conversation.Thread(channel, name)) }
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        title = { Text(stringResource(R.string.new_in, channel.name), style = type.titleLarge) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TopicField(title, { title = it }, focus = focus, next = ::proceed)
                if (posting != null) PostingNotice(posting)
                if (issue != null && title.isNotEmpty()) Text(issue.label(rules), color = palette.error, style = type.bodySmall)
            }
            LaunchedEffect(Unit) { focus.requestFocus() }
        },
        confirmButton = {
            TextButton(::proceed, enabled = ready) {
                Text(if (known && name.isEmpty() && issue == null) stringResource(R.string.open_empty_topic, LocalEmptyTopic.current)
                    else stringResource(R.string.continue_label))
            }
        },
        dismissButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } })
}
