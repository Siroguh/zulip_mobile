package chat.zurill.android.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import chat.zurill.android.R
import chat.zurill.android.account.LOCAL_WORKSPACES
import chat.zurill.android.account.DevicePreferences
import chat.zurill.android.ui.*
import chat.zurill.core.*
import java.io.IOException
import kotlinx.coroutines.launch

/** Dismissal is local to this installation. The demo has its own prompt. */
@Composable
internal fun rememberGuidePrompt(demo: Boolean): (() -> Unit)? {
    val context = LocalContext.current.applicationContext
    val preferences = remember(context) { DevicePreferences(context) }
    val scope = rememberCoroutineScope()
    var visible by remember(demo) { mutableStateOf(false) }
    LaunchedEffect(demo) {
        visible = try { preferences.showGuide(demo) } catch (_: IOException) { false }
    }
    if (!visible) return null
    return {
        visible = false
        scope.launch {
            try { preferences.dismissGuide(demo) } catch (_: IOException) { /* Hidden for this visit. */ }
        }
    }
}

@Composable
internal fun GuidePrompt(open: () -> Unit, dismiss: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).heightIn(min = 48.dp).clickable(role = Role.Button, onClick = open)
            .padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.getting_started), Modifier.weight(1f), color = palette.secondary, style = type.titleSmall)
            Symbol(R.drawable.ms_chevron_right, color = palette.secondary)
        }
        Tool(R.drawable.ms_close, stringResource(R.string.guide_dismiss), dismiss)
    }
    HorizontalDivider(color = palette.outlineVariant)
}

internal enum class GuideAction(val icon: Int, val title: Int, val hint: Int) {
    Channels(R.drawable.ms_tag, R.string.browse_channels, R.string.guide_channels),
    Topics(R.drawable.ms_chat_bubble, R.string.guide_topics, R.string.guide_topic_hint),
    Inbox(R.drawable.ms_inbox, R.string.inbox, R.string.guide_inbox),
    Direct(R.drawable.ms_edit_square, R.string.directory, R.string.guide_direct),
    Profile(R.drawable.ms_account_circle, R.string.my_profile, R.string.guide_profile),
    Alerts(R.drawable.ms_alternate_email, R.string.notifications, R.string.guide_alerts),
}

@Composable
internal fun GettingStarted(demo: Boolean, preferences: PreferenceState, ready: Boolean,
                           close: () -> Unit, choose: (GuideAction) -> Unit) {
    Dialog(close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = palette.surface) {
            Column(Modifier.safeDrawingPadding().wrapContentWidth().widthIn(max = 600.dp).fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Tool(R.drawable.ms_chevron_left, stringResource(R.string.back), close)
                    Text(stringResource(R.string.getting_started), style = type.titleMedium)
                }
                HorizontalDivider(color = palette.outlineVariant)
                Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
                    Text(stringResource(if (LOCAL_WORKSPACES && demo) R.string.guide_demo else R.string.guide_intro),
                        Modifier.padding(vertical = 16.dp), style = type.bodyLarge)
                    for (item in GuideAction.entries) {
                        if (item == GuideAction.Alerts && preferences.notifications == null) continue
                        val enabled = ready || item == GuideAction.Profile || item == GuideAction.Alerts
                        HorizontalDivider(color = palette.outlineVariant)
                        Row(Modifier.fillMaxWidth().clickable(enabled, role = Role.Button) { choose(item) }
                            .padding(vertical = 14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Symbol(item.icon, color = palette.onSurfaceVariant)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(stringResource(item.title), style = type.titleMedium)
                                val follow = item == GuideAction.Topics && TopicVisibility.Followed.supported(preferences.featureLevel)
                                Text(stringResource(if (follow) R.string.guide_follow else item.hint),
                                    color = palette.onSurfaceVariant, style = type.bodyMedium)
                            }
                            if (enabled) Symbol(R.drawable.ms_chevron_right, color = palette.onSurfaceVariant)
                        }
                    }
                    HorizontalDivider(color = palette.outlineVariant)
                    Text(stringResource(R.string.guide_return), Modifier.padding(vertical = 16.dp),
                        style = type.bodySmall, color = palette.onSurfaceVariant)
                }
            }
        }
    }
}
