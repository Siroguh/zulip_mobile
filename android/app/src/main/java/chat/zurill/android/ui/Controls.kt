package chat.zurill.android.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
fun Symbol(@DrawableRes id: Int, modifier: Modifier = Modifier, color: Color = LocalContentColor.current) {
    Icon(painterResource(id), null, modifier.size(21.dp), tint = color)
}

@Composable
fun Tool(@DrawableRes id: Int, label: String, onClick: () -> Unit) {
    IconButton(onClick, Modifier.size(48.dp).semantics { contentDescription = label }) { Symbol(id) }
}

@Composable
fun ActionButton(label: String, enabled: Boolean = true, secondary: Boolean = false, onClick: () -> Unit) {
    Button(
        onClick, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = enabled, shape = control,
        border = if (secondary) BorderStroke(1.dp, palette.outlineVariant) else null,
        colors = if (secondary) ButtonDefaults.buttonColors(palette.surfaceContainer, palette.onSurface)
        else ButtonDefaults.buttonColors(),
    ) { Text(label, style = type.labelLarge) }
}

@Composable
fun Field(
    value: String,
    onChange: (String) -> Unit,
    hint: String,
    modifier: Modifier = Modifier,
    label: String? = null,
    @DrawableRes icon: Int? = null,
    keyboard: KeyboardOptions = KeyboardOptions.Default,
    actions: KeyboardActions = KeyboardActions.Default,
    transformation: VisualTransformation = VisualTransformation.None,
    maxLines: Int = 1,
    enabled: Boolean = true,
    textStyle: TextStyle = type.bodyLarge,
    trailing: @Composable (() -> Unit)? = null,
) {
    val source = remember { MutableInteractionSource() }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (label != null) Text(label, style = type.titleSmall)
        BasicTextField(
            value, onChange, Modifier.fillMaxWidth().semantics { contentDescription = label ?: hint },
            enabled = enabled, singleLine = maxLines == 1, maxLines = maxLines,
            keyboardOptions = keyboard, keyboardActions = actions, visualTransformation = transformation,
            textStyle = textStyle.copy(color = palette.onSurface), cursorBrush = SolidColor(palette.primary),
            interactionSource = source,
        ) { inner -> FieldFrame(source, value, hint, textStyle, icon, trailing, inner) }
    }
}

@Composable
fun Field(value: TextFieldValue, onChange: (TextFieldValue) -> Unit, hint: String, modifier: Modifier,
           keyboard: KeyboardOptions, maxLines: Int, @DrawableRes icon: Int? = null,
           actions: KeyboardActions = KeyboardActions.Default, enabled: Boolean = true,
           textStyle: TextStyle = type.bodyLarge, trailing: @Composable () -> Unit) {
    val source = remember { MutableInteractionSource() }
    BasicTextField(value, onChange, modifier.semantics { contentDescription = hint }, enabled = enabled,
        singleLine = maxLines == 1, maxLines = maxLines, keyboardOptions = keyboard, keyboardActions = actions, interactionSource = source,
        textStyle = textStyle.copy(color = palette.onSurface), cursorBrush = SolidColor(palette.primary),
    ) { inner -> FieldFrame(source, value.text, hint, textStyle, icon, trailing, inner) }
}

@Composable
private fun FieldFrame(source: MutableInteractionSource, value: String, hint: String, textStyle: TextStyle, @DrawableRes icon: Int?,
                       trailing: (@Composable () -> Unit)?, inner: @Composable () -> Unit) {
    val focused by source.collectIsFocusedAsState()
    Row(Modifier.heightIn(min = 48.dp).background(palette.surface, control)
        .border(if (focused) 1.5.dp else 1.dp, if (focused) palette.primary else palette.outline, control)
        .padding(start = 12.dp, end = if (trailing == null) 12.dp else 0.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) {
            Symbol(icon, Modifier.size(19.dp), palette.onSurfaceVariant)
            Spacer(Modifier.width(10.dp))
        }
        Box(Modifier.weight(1f).padding(vertical = 10.dp)) {
            if (value.isEmpty()) Text(hint, color = palette.onSurfaceVariant, style = textStyle,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            inner()
        }
        trailing?.invoke()
    }
}
