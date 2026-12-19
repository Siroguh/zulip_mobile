package chat.rill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.SearchIssue

internal val SearchIssue.label get() = when (this) {
    SearchIssue.InvalidId -> R.string.search_invalid_id
    SearchIssue.InvalidDate -> R.string.search_invalid_date
    SearchIssue.MultipleAnchors -> R.string.search_one_anchor
    SearchIssue.UnsupportedDate -> R.string.search_no_dates
    SearchIssue.ConflictingScope -> R.string.search_scope_conflict
    SearchIssue.UnsupportedWith -> R.string.search_no_with
    SearchIssue.MultipleWith -> R.string.search_one_with
}

@Composable
internal fun SearchFilters(level: Int, scoped: Boolean, insert: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        AssistChip(onClick = { open = true }, label = { Text(stringResource(R.string.search_filters), style = type.labelMedium) })
        DropdownMenu(open, { open = false }, containerColor = palette.surface) {
            @Composable fun option(prefix: String, label: Int, example: String) {
                DropdownMenuItem(text = { Column {
                    Text(stringResource(label), style = type.bodyMedium)
                    Text(prefix + example, style = type.bodySmall, color = palette.onSurfaceVariant)
                } }, onClick = { open = false; insert(prefix) })
            }
            option("id:", R.string.search_id, "12345")
            if (!scoped && level >= 271) option("with:", R.string.search_with, "12345")
            option("near:", R.string.search_near, "12345")
            if (level >= 445) option("date:", R.string.search_date, "2025-01-31")
            option("sender:", R.string.search_sender, "me")
            if (!scoped) {
                option("channel:", R.string.search_channel, "design")
                option("topic:", R.string.search_topic, "\"Inbox layout\"")
                option("dm:", R.string.direct_messages, "42,57")
            }
        }
    }
}
