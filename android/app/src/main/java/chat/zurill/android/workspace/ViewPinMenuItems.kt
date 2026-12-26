package chat.zurill.android.workspace

import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import chat.zurill.android.R
import chat.zurill.core.Channel
import chat.zurill.core.ViewPin

@Composable
internal fun ViewPinMenuItems(channel: Channel, topic: String? = null, enabled: Boolean = true, close: () -> Unit) {
    val pins = LocalViewPins.current ?: return
    if (!pins.available(channel.id)) return

    @Composable fun item(pin: ViewPin, add: Int, remove: Int) {
        val label = if (pins.contains(pin)) remove else add
        DropdownMenuItem(text = { Text(stringResource(label)) }, enabled = enabled, onClick = {
            close()
            pins.toggle(pin)
        })
    }
    if (topic != null) item(ViewPin(channel.id, topic), R.string.pin_topic_in_view, R.string.unpin_topic_from_view)
    item(ViewPin(channel.id), R.string.pin_channel_in_view, R.string.unpin_channel_from_view)
}
