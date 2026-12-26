package chat.zurill.android.workspace

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.ImeAction
import chat.zurill.android.R
import chat.zurill.android.ui.Field
import chat.zurill.android.ui.Tool
import chat.zurill.core.*

@Composable
internal fun TopicField(topic: String, change: (String) -> Unit, enabled: Boolean = true, search: Boolean = false,
                        focus: FocusRequester = remember { FocusRequester() }, next: (() -> Unit)? = null) {
    var editing by remember { mutableStateOf(TextFieldValue(topic, TextRange(topic.length))) }
    val value = if (editing.text == topic) editing else TextFieldValue(topic, TextRange(topic.length))
    SideEffect { editing = value }
    val selection = Selection(topic, value.selection.min, value.selection.max)
    var focused by remember { mutableStateOf(false) }
    var dismissed by remember(selection) { mutableStateOf(false) }
    var picking by remember(topic, enabled) { mutableStateOf(false) }
    fun update(next: TextFieldValue) {
        editing = next
        if (next.text != topic) change(next.text)
    }
    fun insert(range: Selection, choice: EmojiChoice) {
        val next = range.insert(choice.text)
        update(TextFieldValue(next.text, TextRange(next.start)))
        focus.requestFocus()
    }
    Field(value, ::update, stringResource(R.string.topic_name), Modifier.fillMaxWidth().focusRequester(focus)
        .onFocusChanged { focused = it.isFocused }, if (next == null) KeyboardOptions.Default else KeyboardOptions(imeAction = ImeAction.Next),
        1, icon = if (search) R.drawable.ms_search else null,
        actions = if (next == null) KeyboardActions.Default else KeyboardActions(onNext = { next() }),
        enabled = enabled) {
        if (enabled) Tool(R.drawable.ms_mood, stringResource(R.string.topic_emoji)) { picking = true }
    }
    if (picking) EmojiPicker({ picking = false }, topic = true) { choice ->
        picking = false
        insert(selection, choice)
    }
    val query = if (focused && enabled && !dismissed && !picking) selection.emojiQuery() else null
    if (query != null) {
        val index = emojiIndex(topic = true)
        val matches = remember(index, query.query) { index?.search(query.query)?.take(12).orEmpty() }
        if (matches.isNotEmpty()) {
            BackHandler { dismissed = true }
            Row(Modifier.fillMaxWidth()) {
                key(query.query) {
                    Row(Modifier.weight(1f).horizontalScroll(rememberScrollState())) {
                        matches.forEach { choice ->
                            EmojiCell(choice, named = false, selected = false, reacting = false) { insert(query.range, choice) }
                        }
                    }
                }
                Tool(R.drawable.ms_close, stringResource(R.string.close)) { dismissed = true }
            }
        }
    }
}
