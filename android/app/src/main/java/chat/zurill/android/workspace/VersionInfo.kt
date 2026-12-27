package chat.zurill.android.workspace

import android.content.pm.PackageManager
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.account.LOCAL_WORKSPACES
import chat.zurill.android.ui.palette
import chat.zurill.android.ui.type
import chat.zurill.core.AccountRules

internal data class ZurillRelease(val version: String, val changes: List<Int>, @StringRes val heading: Int = R.string.zurill_version)

// Newest first, including notes prepared before a version bump.
private val releases = listOf(
    ZurillRelease("0.1.22", listOf(R.string.release_0122_license, R.string.release_0122_companies,
        R.string.release_0122_sharing, R.string.release_0122_writer)),
    ZurillRelease("0.1.21", listOf(R.string.release_0121_alerts, R.string.release_0121_channels)),
    ZurillRelease("0.1.20", listOf(R.string.release_0120_reconnect, R.string.release_0120_checks, R.string.release_0120_retry,
        R.string.release_0120_view_pins)),
    ZurillRelease("0.1.19", listOf(R.string.release_0119_direct, R.string.release_0119_stop, R.string.release_0119_battery)),
    ZurillRelease("0.1.18", listOf(R.string.release_0118_zurill, R.string.release_0118_legal, R.string.release_0118_services)),
    ZurillRelease("0.1.17", listOf(R.string.release_0117_diagrams, R.string.release_0117_tables)),
    ZurillRelease("0.1.16", listOf(R.string.release_0116_clear)),
    ZurillRelease("0.1.15", listOf(R.string.release_0115_lock_screen)),
    ZurillRelease("0.1.14", listOf(R.string.release_0114_delete, R.string.release_0114_media)),
    ZurillRelease("0.1.13", listOf(R.string.release_0113_video, R.string.release_0113_svg, R.string.release_0113_limits)),
    ZurillRelease("0.1.12", listOf(R.string.release_0112_attachments, R.string.release_0112_files)),
    ZurillRelease("0.1.11", listOf(R.string.release_0111_lists, R.string.release_0111_reviews,
        R.string.release_0111_writer, R.string.release_0111_offline)),
    ZurillRelease("0.1.10", listOf(R.string.release_0110_uploads, R.string.release_0110_bots, R.string.release_0110_math,
        R.string.release_0110_writer)),
    ZurillRelease("0.1.9", listOf(R.string.release_019_invitations, R.string.release_019_emoji,
        R.string.release_019_help, R.string.release_019_channels)),
    ZurillRelease("0.1.8", listOf(R.string.release_018_about, R.string.release_018_account, R.string.release_018_groups,
        R.string.release_018_people, R.string.release_018_bots, R.string.release_018_plans)),
    ZurillRelease("0.1.7", listOf(R.string.release_017_sign_in, R.string.release_017_device, R.string.release_017_schedule,
        R.string.release_017_drafts, R.string.release_017_links)),
)

internal fun zurillReleases(installed: String?): List<ZurillRelease> {
    val current = releases.indexOfFirst { it.version == installed }
    if (current < 0) return releases
    return listOf(releases[current].copy(heading = R.string.zurill_installed)) +
        releases.take(current).map { it.copy(heading = R.string.zurill_planned) } + releases.drop(current + 1)
}

@Composable
internal fun VersionInfo(rules: AccountRules, demo: Boolean) {
    val context = LocalContext.current
    val installed = remember(context) {
        try {
            context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0L))
                .versionName?.takeIf { it.isNotBlank() }
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
    }
    var notes by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(if (installed == null) stringResource(R.string.zurill_version_unavailable) else stringResource(R.string.zurill_installed, installed),
            style = type.titleSmall, color = palette.onSurface)
        val version = rules.version ?: if (LOCAL_WORKSPACES && demo) stringResource(R.string.demo_server) else null
        if (rules.featureLevel > 0) {
            Text(stringResource(R.string.server_version, version ?: "—", rules.featureLevel), style = type.bodyMedium)
        } else if (version != null) {
            Text(stringResource(R.string.zulip_version, version), style = type.bodyMedium)
        }
        TextButton({ notes = true }, contentPadding = PaddingValues(0.dp)) { Text(stringResource(R.string.release_notes)) }
        LegalLink()
    }
    if (notes) ReleaseNotesDialog(installed) { notes = false }
}

@Composable
private fun ReleaseNotesDialog(installed: String?, close: () -> Unit) {
    val sections = remember(installed) { zurillReleases(installed) }
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        title = { Text(stringResource(R.string.release_notes), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            for ((index, section) in sections.withIndex()) {
                if (index > 0) HorizontalDivider(color = palette.outlineVariant)
                Text(stringResource(section.heading, section.version), Modifier.semantics { heading() },
                    style = type.titleMedium, color = palette.onSurface)
                for (change in section.changes) Text(stringResource(change), style = type.bodyMedium)
            }
        } }, confirmButton = { TextButton(close) { Text(stringResource(R.string.back)) } })
}
