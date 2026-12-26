package chat.zurill.android.workspace

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.Symbol
import chat.zurill.android.ui.palette
import chat.zurill.core.*

internal enum class FormattingTool(val format: Format?, @DrawableRes val icon: Int, @StringRes val label: Int) {
    Bold(Format.Bold, R.drawable.ms_format_bold, R.string.md_bold),
    Italic(Format.Italic, R.drawable.ms_format_italic, R.string.md_italic),
    Strike(Format.Strike, R.drawable.ms_strikethrough_s, R.string.md_strike),
    Code(Format.InlineCode, R.drawable.ms_code, R.string.code),
    Link(Format.Link, R.drawable.ms_link, R.string.md_link),
    Bullets(Format.Bullets, R.drawable.ms_format_list_bulleted, R.string.md_bullets),
    Numbers(Format.Numbers, R.drawable.ms_format_list_numbered, R.string.md_numbers),
    Quote(Format.Quote, R.drawable.ms_format_quote, R.string.md_quote),
    Table(Format.Table, R.drawable.ms_table, R.string.table),
    Diagram(Format.Mermaid, R.drawable.ms_account_tree, R.string.mermaid_diagram),
    Spoiler(Format.Spoiler, R.drawable.ms_visibility_off, R.string.spoiler),
    Divider(Format.Rule, R.drawable.ms_horizontal_rule, R.string.md_rule),
    WriteWithOpenCode(null, R.drawable.ms_edit_square, R.string.write_opencode);

    fun action(selection: Selection, write: (() -> Unit)?, change: (Selection) -> Unit): (() -> Unit)? {
        val style = format ?: return write
        return { change(selection.format(style)) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FormatButton(@DrawableRes icon: Int, @StringRes title: Int, enabled: Boolean = true, click: () -> Unit) {
    val label = stringResource(title)
    TooltipBox(positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(label) } }, state = rememberTooltipState(), focusable = false) {
        IconButton(click, Modifier.size(48.dp).semantics { contentDescription = label }, enabled = enabled) { Symbol(icon) }
    }
}

@Composable
internal fun FormattingBar(selection: Selection, header: Selection?, write: (() -> Unit)?,
                           onFocus: (Boolean) -> Unit, change: (Selection) -> Unit) {
    val indent = remember(selection) { selection.indentList(true) }
    val outdent = remember(selection) { selection.indentList(false) }
    val scroll = rememberScrollState()
    LaunchedEffect(indent != null, header != null) {
        if (indent != null || header != null) scroll.scrollTo(0)
    }
    HorizontalDivider(color = palette.outlineVariant)
    Row(Modifier.fillMaxWidth().onFocusChanged { onFocus(it.hasFocus) }.focusGroup()
        .horizontalScroll(scroll).padding(horizontal = 4.dp)) {
        if (header != null) FormatButton(R.drawable.ms_data_object, R.string.code_language) { change(header) }
        if (indent != null && outdent != null) {
            FormatButton(R.drawable.ms_format_indent_increase, R.string.indent) { change(indent) }
            FormatButton(R.drawable.ms_format_indent_decrease, R.string.outdent, outdent != selection) { change(outdent) }
        }
        for (tool in FormattingTool.entries) {
            val action = tool.action(selection, write, change) ?: continue
            FormatButton(tool.icon, tool.label, click = action)
        }
    }
}
