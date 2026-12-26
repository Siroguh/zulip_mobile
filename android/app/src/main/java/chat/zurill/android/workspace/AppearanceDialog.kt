package chat.zurill.android.workspace

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

internal val webAppearance = mapOf(
    Preference.WebTheme to R.string.color_theme,
    Preference.WebFont to R.string.web_font_size,
    Preference.WebSpacing to R.string.web_line_spacing,
    Preference.FullWidth to R.string.web_full_width,
    Preference.AnimatedPreviews to R.string.animate_images,
    Preference.UserList to R.string.user_list_style,
    Preference.LeftUsers to R.string.user_list_left,
    Preference.InactiveChannels to R.string.hide_inactive_channels,
    Preference.RightClickActions to R.string.right_click_actions,
)

@Composable
internal fun AppearanceDialog(state: PreferenceState, set: (Preference, Setting) -> Unit, reading: DeviceReading, close: () -> Unit) {
    val device by reading.state.collectAsStateWithLifecycle()
    val ready = state.saving == null && !device.saving
    AlertDialog(onDismissRequest = { if (ready) close() }, containerColor = palette.surface,
        title = { Text(stringResource(R.string.appearance), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            if (!ready) LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(stringResource(R.string.read_device), style = type.titleMedium, color = palette.onSurface)
            device.options?.let {
                SelectSetting(R.string.color_theme, it.theme, Setting.Theme.entries, ready, { theme -> theme.description() }, reading::theme)
                MessageTextSettings(it.messageTypography, ready, reading::messageTypography)
                Option(it.autoplayImages, R.string.autoplay_images, ready, reading::autoplayImages)
                Text(stringResource(R.string.autoplay_images_hint), style = type.bodySmall, color = palette.onSurfaceVariant)
            }
            device.problem?.let {
                ProblemText(it)
                if (device.options == null) TextButton(reading::restore, enabled = ready) { Text(stringResource(R.string.retry)) }
            }
            if (webAppearance.keys.any(state::available)) {
                Text(stringResource(R.string.read_web), Modifier.padding(top = 12.dp, bottom = 8.dp),
                    style = type.titleMedium, color = palette.onSurface)
                for ((preference, label) in webAppearance) if (state.available(preference)) key(preference) {
                    HorizontalDivider(color = palette.outlineVariant)
                    PreferenceControl(state, preference, state.values.getValue(preference), label, ready) { set(preference, it) }
                    if (preference == Preference.InactiveChannels && state.featureLevel >= 323) {
                        Text(stringResource(R.string.inactive_channels_hint), Modifier.padding(bottom = 8.dp),
                            style = type.bodySmall, color = palette.onSurfaceVariant)
                    }
                    if (state.failed == preference) state.problem?.let { ProblemText(it) }
                }
            }
        } }, confirmButton = { TextButton(close, enabled = ready) { Text(stringResource(R.string.close)) } })
}

@Composable
private fun MessageTextSettings(value: MessageTypography, enabled: Boolean, change: (MessageTypography) -> Unit) {
    val percent: @Composable (Int) -> String = {
        stringResource(if (it == 100) R.string.spacing_default else R.string.spacing_percent, it)
    }
    HorizontalDivider(color = palette.outlineVariant)
    SelectSetting(R.string.message_text_size, value.size, MessageTypography.sizes, enabled, percent) {
        change(value.copy(size = it))
    }
    SelectSetting(R.string.message_line_spacing, value.spacing, MessageTypography.spacings, enabled, percent) {
        change(value.copy(spacing = it))
    }
    val description = stringResource(R.string.message_text_values, value.size, value.spacing)
    Column(Modifier.fillMaxWidth().border(1.dp, palette.outlineVariant, control).padding(12.dp)
        .semantics(mergeDescendants = true) {
            liveRegion = LiveRegionMode.Polite
            stateDescription = description
        }, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(R.string.message_text_preview), style = type.labelMedium, color = palette.onSurfaceVariant)
        Text(stringResource(R.string.message_text_sample), style = messageType.bodyLarge, color = palette.onSurface)
    }
    Text(stringResource(R.string.message_text_hint), Modifier.padding(top = 8.dp),
        style = type.bodySmall, color = palette.onSurfaceVariant)
    TextButton({ change(MessageTypography()) }, enabled = enabled && value != MessageTypography()) {
        Text(stringResource(R.string.message_text_reset))
    }
    HorizontalDivider(color = palette.outlineVariant)
}
