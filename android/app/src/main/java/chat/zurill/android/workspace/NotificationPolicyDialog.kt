package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*
import chat.zurill.core.NotificationPolicy.Field
import java.time.DayOfWeek
import java.time.format.TextStyle

@Composable
internal fun NotificationPolicyDialog(panel: OrganizationPanel, settings: OrganizationSettings, organization: String, close: () -> Unit) {
    val before = panel.notifications ?: return
    val ready = !panel.saving && !panel.loading
    var pending by remember(panel.revision, ready) { mutableStateOf<NotificationPolicy?>(null) }
    val next = pending
    val field = next?.let(before::change)
    val scroll = rememberScrollState()
    val locale = LocalConfiguration.current.locales[0]
    val strict = NotificationPolicy.blocksLegacyPush(panel.level)
    val pushTitle = if (strict) R.string.require_encrypted_push else R.string.redact_legacy_push
    fun day(value: DayOfWeek) = value.getDisplayName(TextStyle.FULL, locale)
    fun back() { if (next != null) pending = null else if (ready) close() }
    AlertDialog(onDismissRequest = ::back, containerColor = palette.surface,
        title = { Text(stringResource(R.string.notification_policy), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(if (field == null) scroll else rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(organization, style = type.titleMedium)
            if (!ready) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (panel.changed) Text(stringResource(R.string.organization_changed), color = palette.error)
            panel.failed?.let { ProblemText(it) }
            if (field != null) {
                val title = when (field) {
                    Field.Digests -> R.string.organization_digests
                    Field.Day -> R.string.digest_day
                    Field.EmailContent -> R.string.allow_email_content
                    Field.EncryptedPush -> pushTitle
                }
                Text(stringResource(title), style = type.titleMedium)
                @Composable fun label(policy: NotificationPolicy): String {
                    val enabled = when (field) {
                        Field.Digests -> policy.digests
                        Field.Day -> return day(requireNotNull(policy.day))
                        Field.EmailContent -> policy.emailContent
                        Field.EncryptedPush -> policy.encryptedPush
                    }
                    return stringResource(if (enabled == true) R.string.enabled else R.string.disabled)
                }
                Text(stringResource(R.string.default_transition, label(before), label(next)), style = type.bodyLarge)
            }
            @Composable fun hint(id: Int) = Text(stringResource(id), style = type.bodyMedium, color = palette.onSurfaceVariant)
            if (before.digests != null && (field == null || field == Field.Digests || field == Field.Day)) {
                if (field == null) {
                    Option(requireNotNull(before.digests), R.string.organization_digests, ready) { pending = before.copy(digests = it) }
                    if (before.digests == true) before.day?.let { current ->
                        SelectSetting(R.string.digest_day, current, DayOfWeek.values().toList(), ready, { day(it) }) {
                            if (it != current) pending = before.copy(day = it)
                        }
                    }
                } else if (field == Field.Digests && next.digests == true) next.day?.let {
                    Text(stringResource(R.string.digest_on_day, day(it)), style = type.bodyMedium)
                }
                hint(R.string.organization_digests_hint)
            }
            before.emailContent?.let { allowed ->
                if (field == null) {
                    if (before.digests != null) HorizontalDivider(color = palette.outlineVariant)
                    Option(allowed, R.string.allow_email_content, ready) { pending = before.copy(emailContent = it) }
                }
                if (field == null || field == Field.EmailContent) hint(R.string.allow_email_content_hint)
            }
            before.encryptedPush?.let { required ->
                if (field == null) {
                    if (before.digests != null || before.emailContent != null) HorizontalDivider(color = palette.outlineVariant)
                    Option(required, pushTitle, ready) { pending = before.copy(encryptedPush = it) }
                }
                if (field == null || field == Field.EncryptedPush) {
                    hint(if (strict) R.string.require_encrypted_push_hint else R.string.redact_legacy_push_hint)
                }
            }
        } }, confirmButton = {
            if (next == null) TextButton(::back, enabled = ready) { Text(stringResource(R.string.back)) }
            else TextButton({ pending = null; settings.changeNotifications(panel, next) }, enabled = ready && field != null) {
                Text(stringResource(R.string.save))
            }
        }, dismissButton = { if (next != null) TextButton(::back) { Text(stringResource(R.string.cancel)) } })
}
