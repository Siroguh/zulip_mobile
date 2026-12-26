package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.account.Session
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun OrganizationDialog(panel: OrganizationPanel, settings: OrganizationSettings, organization: String, session: Session, signOut: () -> Unit) {
    val demo = session.demo
    val menuScroll = rememberScrollState()
    // Keep the initial selection consumed when returning from another subdialog.
    var signIn by remember(panel.signIn != null) { mutableStateOf(panel.initialSection == OrganizationLink.Authentication) }
    var code by remember { mutableStateOf(panel.initialSection == OrganizationLink.Playgrounds) }
    var profile by remember(panel.profile != null) { mutableStateOf(panel.initialSection == OrganizationLink.Profile) }
    var defaults by remember { mutableStateOf(panel.initialSection == OrganizationLink.Defaults) }
    val usage by settings.usage.state.collectAsStateWithLifecycle()
    usage?.let {
        UsageDialog(it, settings.usage, organization)
        return
    }
    val permissions by settings.permissions.state.collectAsStateWithLifecycle()
    permissions?.let {
        OrganizationPermissionsDialog(it, settings.permissions, organization)
        return
    }
    val fields by settings.fields.state.collectAsStateWithLifecycle()
    fields?.let {
        ProfileFieldsDialog(it, settings.fields, organization)
        return
    }
    val joining by settings.joining.state.collectAsStateWithLifecycle()
    joining?.let {
        JoiningDialog(it, settings.joining, organization)
        return
    }
    val exports by settings.exports.state.collectAsStateWithLifecycle()
    exports?.let {
        ExportsDialog(it, settings.exports, organization, demo)
        return
    }
    val consents by settings.consents.state.collectAsStateWithLifecycle()
    consents?.let {
        ExportConsentDialog(it, settings.consents, organization)
        return
    }
    val linkifiers by settings.linkifiers.state.collectAsStateWithLifecycle()
    linkifiers?.let {
        LinkifiersDialog(it, settings.linkifiers, organization)
        return
    }
    val welcome by settings.onboarding.state.collectAsStateWithLifecycle()
    welcome?.let {
        OnboardingDialog(it, settings.onboarding, organization)
        return
    }
    val policy = panel.policy
    val ready = !panel.saving && !panel.loading
    if (panel.notices?.channels != null) {
        NoticesDialog(panel, settings, organization)
        return
    }
    if (panel.moderation?.channels != null) {
        ModerationDialog(panel, settings, organization)
        return
    }
    if (signIn && panel.signIn != null) {
        SignInMethodsDialog(panel, settings, organization) { signIn = false }
        return
    }
    if (code && panel.code != null) {
        CodeSettingsDialog(panel, settings, organization) { code = false }
        return
    }
    var images by remember(panel.images.isNotEmpty()) { mutableStateOf(false) }
    if (images && panel.images.isNotEmpty()) {
        OrganizationImagesDialog(panel, settings, organization) { images = false }
        return
    }
    val closure by settings.deactivation.state.collectAsStateWithLifecycle()
    closure?.let {
        OrganizationDeactivationDialog(it, settings.deactivation, session, signOut)
        return
    }
    if (profile && panel.profile != null) {
        OrganizationProfileDialog(panel, settings, organization) { profile = false }
        return
    }
    var identity by remember(panel.identity.isNotEmpty()) { mutableStateOf(false) }
    if (identity && panel.identity.isNotEmpty()) {
        IdentityDialog(panel, settings, organization) { identity = false }
        return
    }
    var messages by remember(panel.messages != null) { mutableStateOf(false) }
    if (messages && panel.messages != null) {
        MessageSettingsDialog(panel, settings, organization) { messages = false }
        return
    }
    var notifications by remember(panel.notifications != null) { mutableStateOf(false) }
    if (notifications && panel.notifications != null) {
        NotificationPolicyDialog(panel, settings, organization) { notifications = false }
        return
    }
    var previews by remember(panel.previews != null) { mutableStateOf(false) }
    if (previews && panel.previews != null) {
        PreviewSettingsDialog(panel, settings, organization) { previews = false }
        return
    }
    var calls by remember(panel.calls != null) { mutableStateOf(false) }
    if (calls && panel.calls != null) {
        CallPolicyDialog(panel, settings, organization) { calls = false }
        return
    }
    var gifs by remember(panel.gifs != null) { mutableStateOf(false) }
    if (gifs && panel.gifs != null) {
        GifPolicyDialog(panel, settings, organization) { gifs = false }
        return
    }
    var language by remember { mutableStateOf(false) }
    if (language && panel.language != null) {
        LanguageDialog(requireNotNull(panel.language), organization, organization = true, ready = ready,
            problem = panel.failed, changed = panel.changed, close = { language = false }) { settings.changeLanguage(panel, it) }
        return
    }
    var resetting by remember { mutableStateOf(false) }
    val reset by settings.reset.state.collectAsStateWithLifecycle()
    if (reset != null || resetting && panel.resetValues.isNotEmpty()) {
        ResetPreferencesDialog(panel, settings, organization) { resetting = false }
        return
    }
    val hasDefaults = panel.hasDefaults
    if (defaults && hasDefaults) {
        NewUserDialog(panel, settings, organization) { defaults = false }
        return
    }
    var privacy by remember { mutableStateOf(false) }
    if (privacy && panel.privacy.isNotEmpty()) {
        OrganizationPrivacyDialog(panel, settings, organization) { privacy = false }
        return
    }
    var editing by remember(policy, panel.canChangeRetention) { mutableStateOf(false) }
    if (editing && policy != null && panel.canChangeRetention) {
        RetentionEditor(policy.organization, policy, ready, panel.failed, null, { editing = false }, organization) {
            settings.changeRetention(panel, it)
        }
        return
    }
    AlertDialog(onDismissRequest = settings::close, containerColor = palette.surface,
        title = { Text(stringResource(R.string.organization_settings), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(menuScroll), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(organization, style = type.titleMedium)
            if (!ready) LinearProgressIndicator(Modifier.fillMaxWidth())
            panel.problem?.let {
                ProblemText(it)
                TextButton(settings::open) { Text(stringResource(R.string.retry)) }
            }
            if (panel.changed) Text(stringResource(R.string.organization_changed), color = palette.error)
            if (panel.profile != null) {
                ActionButton(stringResource(R.string.org_profile), ready && panel.problem == null, secondary = true) { profile = true }
            }
            if (panel.images.isNotEmpty()) {
                ActionButton(stringResource(R.string.org_images), ready && panel.problem == null, secondary = true) { images = true }
            }
            if (panel.canViewUsage) {
                ActionButton(stringResource(R.string.usage_title), ready, secondary = true, onClick = settings::openUsage)
            }
            if (!demo && !session.busy && ready && panel.problem == null && panel.level >= PlanAccess.MIN_LEVEL) {
                PlanActions(settings.plans, panel.level, panel.revision)
            }
            if (policy != null) {
                RetentionRow(policy.organization, policy, panel.canChangeRetention, ready) { editing = true }
                Text(stringResource(R.string.organization_retention_scope), style = type.bodySmall)
                if (!panel.canChangeRetention) Text(stringResource(if (policy.customizable) R.string.retention_owner_only
                    else R.string.retention_unavailable), style = type.bodySmall, color = palette.onSurfaceVariant)
            }
            if (panel.privacy.isNotEmpty()) {
                HorizontalDivider(color = palette.outlineVariant)
                ActionButton(stringResource(R.string.organization_privacy), ready, secondary = true) { privacy = true }
            }
            if (panel.canViewPermissions) {
                ActionButton(stringResource(R.string.organization_permissions), ready, secondary = true, onClick = settings::openPermissions)
            }
            if (panel.identity.isNotEmpty()) {
                ActionButton(stringResource(R.string.identity_title), ready, secondary = true) { identity = true }
            }
            if (panel.messages != null) {
                ActionButton(stringResource(R.string.message_rules_title), ready, secondary = true) { messages = true }
            }
            if (panel.moderation != null) {
                ActionButton(stringResource(R.string.moderation_requests), ready, secondary = true, onClick = settings::openModeration)
            }
            if (panel.notices != null) {
                ActionButton(stringResource(R.string.automated_notices), ready, secondary = true, onClick = settings::openNotices)
            }
            if (panel.notifications != null) {
                ActionButton(stringResource(R.string.notification_policy), ready, secondary = true) { notifications = true }
            }
            if (panel.canViewJoining) {
                ActionButton(stringResource(R.string.joining_title), ready, secondary = true, onClick = settings::openJoining)
            }
            if (panel.signIn != null) {
                ActionButton(stringResource(R.string.sign_in_methods), ready, secondary = true) { signIn = true }
            }
            if (panel.canManageFields) {
                ActionButton(stringResource(R.string.profile_fields), ready, secondary = true, onClick = settings::openFields)
            }
            if (panel.canManageExports) {
                ActionButton(stringResource(R.string.data_exports), ready, secondary = true, onClick = settings::openExports)
            }
            if (panel.canReviewExports) {
                ActionButton(stringResource(R.string.export_consent), ready, secondary = true, onClick = settings::openConsents)
            }
            if (hasDefaults) {
                HorizontalDivider(color = palette.outlineVariant)
                ActionButton(stringResource(R.string.new_user_defaults), ready, secondary = true) { defaults = true }
            }
            if (panel.resetValues.isNotEmpty()) {
                ActionButton(stringResource(R.string.reset_existing), ready, secondary = true) { resetting = true }
            }
            if (panel.language != null) {
                HorizontalDivider(color = palette.outlineVariant)
                ActionButton(stringResource(R.string.organization_language), ready, secondary = true) { language = true }
            }
            if (panel.code != null) {
                HorizontalDivider(color = palette.outlineVariant)
                ActionButton(stringResource(R.string.code_blocks), ready, secondary = true) { code = true }
            }
            if (panel.previews != null) {
                ActionButton(stringResource(R.string.message_previews), ready, secondary = true) { previews = true }
            }
            if (panel.gifs != null) {
                ActionButton(stringResource(R.string.gif_policy), ready, secondary = true) { gifs = true }
            }
            if (panel.calls != null) {
                ActionButton(stringResource(R.string.call_provider), ready, secondary = true) { calls = true }
            }
            panel.welcome?.let { welcome ->
                HorizontalDivider(color = palette.outlineVariant)
                ActionButton(stringResource(R.string.onboarding), ready, secondary = true, onClick = settings::editWelcome)
                WelcomeSummary(welcome)
            }
            if (panel.level >= 176) {
                HorizontalDivider(color = palette.outlineVariant)
                ActionButton(stringResource(R.string.linkifiers), ready, secondary = true, onClick = settings::openLinkifiers)
            }
        } }, confirmButton = { TextButton(settings::close, enabled = !panel.saving) { Text(stringResource(R.string.back)) } })
}
