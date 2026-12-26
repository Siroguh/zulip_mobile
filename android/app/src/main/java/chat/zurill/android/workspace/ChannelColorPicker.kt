package chat.zurill.android.workspace

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.ChannelOptions
import chat.zurill.core.ChannelPanel

// A compact selection from Zulip's web/src/color_data.ts. Other RGB colors remain editable.
internal enum class ChannelSwatch(val hex: String, @StringRes val label: Int) {
    Red("#e4523d", R.string.swatch_red),
    Orange("#ee7e4a", R.string.swatch_orange),
    Amber("#f4ae55", R.string.swatch_amber),
    Yellow("#fae589", R.string.swatch_yellow),
    Lime("#94c849", R.string.swatch_lime),
    Green("#53a063", R.string.swatch_green),
    Mint("#a6dcbf", R.string.swatch_mint),
    Sky("#a6c7e5", R.string.swatch_sky),
    Blue("#4f8de4", R.string.swatch_blue),
    Violet("#9987e1", R.string.swatch_violet),
    Purple("#bd86e5", R.string.swatch_purple),
    Pink("#e79ab5", R.string.swatch_pink);

    fun matches(color: String) = hex.equals(color, ignoreCase = true)
}

internal fun ChannelPanel.Options.chooseColor(swatch: ChannelSwatch?): ChannelOptions {
    val saved = original.options.color
    // The properties request compares strings exactly. Preserve the server's spelling on re-selection.
    return input.copy(color = if (swatch == null || swatch.matches(saved)) saved else swatch.hex)
}

@Composable
internal fun ChannelColorPicker(panel: ChannelPanel.Options, enabled: Boolean, change: (ChannelOptions) -> Unit) {
    val input = panel.input
    val selected = ChannelSwatch.entries.firstOrNull { it.matches(input.color) }
    val changed = input.color != panel.original.options.color
    val keyboard = LocalSoftwareKeyboardController.current
    fun choose(swatch: ChannelSwatch?) {
        keyboard?.hide()
        change(panel.chooseColor(swatch))
    }

    FlowRow(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(stringResource(R.string.channel_color), Modifier.padding(end = 8.dp).semantics { heading() }, style = type.titleSmall)
        if (input.validColor) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ChannelColor(input)
            Text(stringResource(selected?.label ?: R.string.channel_color_custom), style = type.bodyMedium, color = palette.onSurface)
        }
    }
    FlowRow(Modifier.fillMaxWidth().padding(vertical = 6.dp).selectableGroup(), maxItemsInEachRow = 4,
        horizontalArrangement = Arrangement.SpaceEvenly) {
        for (swatch in ChannelSwatch.entries) {
            val checked = swatch == selected
            val label = stringResource(swatch.label)
            val color = remember(swatch) { Color(android.graphics.Color.parseColor(swatch.hex)) }
            var focused by remember(swatch) { mutableStateOf(false) }
            Box(Modifier.size(48.dp).clip(control).onFocusChanged { focused = it.isFocused }
                .selectable(checked, enabled, Role.RadioButton) { if (!checked) choose(swatch) }
                .semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
                if (focused) Box(Modifier.size(46.dp).border(2.dp, palette.secondary, control))
                else if (checked) Box(Modifier.size(44.dp).border(2.dp, palette.onSurface, CircleShape))
                Box(Modifier.size(34.dp).background(color, CircleShape).border(1.dp, palette.onSurface.copy(alpha = .45f), CircleShape),
                    contentAlignment = Alignment.Center) {
                    if (checked) Symbol(R.drawable.ms_check, color = if (color.luminance() > .179f) Color.Black else Color.White)
                }
            }
        }
    }
    Field(input.color, { change(input.copy(color = it.trim())) }, stringResource(R.string.channel_color_hex), enabled = enabled,
        keyboard = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false)) {
        if (changed) {
            val restore = stringResource(R.string.channel_color_restore)
            IconButton({ choose(null) }, Modifier.size(48.dp).semantics { contentDescription = restore }, enabled = enabled) {
                Symbol(R.drawable.ms_undo)
            }
        } else Spacer(Modifier.width(12.dp))
    }
    if (changed && !input.validColor) {
        Text(stringResource(R.string.invalid_color), color = palette.error, style = type.bodySmall)
    }
}
