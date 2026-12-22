package chat.rill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.rill.android.R
import chat.rill.android.ui.palette
import chat.rill.android.ui.type
import chat.rill.core.*

@Composable
internal fun LinkedSettingsDialog(link: LinkedDialog, store: WorkspaceStore, preferences: PreferenceState, identity: String,
                                  privacy: () -> Unit, preferencesMenu: @Composable () -> Unit) {
    val close = store::dismissLinkedDialog
    val article = when (link) {
        LinkedDialog.Formatting -> "/help/format-your-message-using-markdown"
        LinkedDialog.Search -> "/help/search-for-messages#search-filters"
        LinkedDialog.About -> "/help"
        else -> null
    }
    val website = LocalWebsite.current
    var failed by remember(link) { mutableStateOf(false) }
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        title = { Text(stringResource(link.openLabel), Modifier.semantics { heading() }, style = type.titleLarge) },
        text = { key(link) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                when (link) {
                    LinkedDialog.Personal -> {
                        Text(identity, style = type.bodyMedium)
                        for (destination in listOf<PanelLink>(SettingsLink.Profile, LinkedDialog.AccountPrivacy, LinkedDialog.Preferences,
                            LinkedDialog.Notifications, DirectoryLink.MyBots, SettingsLink.AlertWords, SettingsLink.Uploads,
                            SettingsLink.Topics, SettingsLink.MutedUsers)) {
                            if (destination == SettingsLink.Topics && preferences.featureLevel < 134) continue
                            TextButton({ store.links.open(destination) }) { Text(stringResource(destination.openLabel)) }
                        }
                    }
                    LinkedDialog.AccountPrivacy -> {
                        Text(identity, style = type.bodyMedium)
                        TextButton(store.account::open) { Text(stringResource(R.string.account_details)) }
                        TextButton(privacy) { Text(stringResource(R.string.privacy)) }
                    }
                    LinkedDialog.Preferences -> {
                        Text(identity, style = type.bodyMedium)
                        preferencesMenu()
                    }
                    LinkedDialog.Formatting -> FormattingReference()
                    LinkedDialog.Search -> SearchReference(preferences.featureLevel)
                    LinkedDialog.About -> {
                        val rules by store.account.rules.collectAsStateWithLifecycle()
                        Text(store.links.origin, style = type.titleSmall)
                        rules.version?.let { Text(stringResource(R.string.server_version, it, rules.featureLevel)) }
                    }
                    LinkedDialog.Notifications, LinkedDialog.Shortcuts -> Unit // Shown directly by WorkspaceContent.
                }
                if (failed) Text(stringResource(R.string.no_browser), color = palette.error)
            }
        } }, confirmButton = { TextButton(close) { Text(stringResource(R.string.close)) } },
        dismissButton = {
            if (article != null) TextButton({ failed = !website("https://zulip.com$article") }) {
                Text(stringResource(R.string.open_zulip_help))
            }
        })
}

@Composable
private fun Example(label: Int, example: String) {
    Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.padding(vertical = 6.dp)) {
        Text(stringResource(label), style = type.labelLarge)
        Text(example, style = type.bodyMedium, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun FormattingReference() {
    val text = stringResource(R.string.format_sample)
    val sample = Selection(text, 0, text.length)
    for (tool in FormattingTool.entries) {
        val format = tool.format ?: continue
        val example = when (format) {
            Format.Rule -> Selection("", 0).format(format).text
            Format.Mermaid -> "flowchart LR\n  A --> B".let { Selection(it, 0, it.length).format(format).text }
            Format.Link -> "[$text](https://example.org)"
            Format.Table -> "$text | B\n--- | ---\n1 | 2"
            else -> sample.format(format).text
        }
        Example(tool.label, example.trim())
    }
    Example(R.string.md_block, sample.format(Format.CodeBlock).text.trim())
    Example(R.string.md_math, Selection("x^2", 0, 3).format(Format.Math).text)
}

@Composable
private fun SearchReference(level: Int) {
    val operators = remember(level) { Search("").filterOperators(level, excluded = false) }
    Example(R.string.search_channel, "channel:42")
    Example(R.string.search_topic, "topic:\"${stringResource(R.string.format_sample)}\"")
    Example(R.string.search_sender, "sender:me")
    Example(R.string.search_exact_dm, "dm:4,5")
    if ("dm-including" in operators) Example(R.string.search_including, "dm-including:4,5")
    if ("mentions" in operators) Example(R.string.search_mentions, "mentions:5")
    Example(R.string.search_id, "id:109")
    Example(R.string.search_near, "near:109")
    if ("with" in operators) Example(R.string.search_with, "with:109")
    if ("date" in operators) Example(R.string.search_date, "date:2026-01-31")
    Example(R.string.search_exclude, "-has:image")
    for (filter in SearchFilter.entries) if (level >= filter.since) Example(filter.label, filter.syntax)
}
