package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

private val EmailRule.label get() = when (this) {
    EmailRule.AnyDomain -> R.string.domain_any
    EmailRule.NoDisposable -> R.string.domain_no_disposable
    EmailRule.Listed, EmailRule.ListedWithFallback -> R.string.domain_listed
}

@Composable
internal fun JoiningDialog(panel: JoiningPanel, joining: Joining, organization: String) {
    val rules = panel.rules
    var review by remember(panel) { mutableStateOf<JoinChange?>(null) }
    var adding by remember(panel) { mutableStateOf(false) }
    var input by remember(panel) { mutableStateOf("") }
    var subdomains by remember(panel) { mutableStateOf(false) }
    val list = rememberLazyListState()
    LaunchedEffect(panel.notice, panel.problem) {
        if (panel.notice != null || panel.problem != null) list.scrollToItem(0)
    }
    if (rules != null) {
        review?.let { change ->
            JoiningReview(organization, rules, change, { review = null }) { joining.save(rules, change) }
            return
        }
        if (adding) {
            val name = emailDomain(input)
            val duplicate = rules.domains.any { it.name == name }
            val cancel = { adding = false }
            AlertDialog(onDismissRequest = cancel, containerColor = palette.surface,
                title = { Text(stringResource(R.string.add_domain)) },
                text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(organization, style = type.titleMedium)
                    Field(input, { input = it }, stringResource(R.string.domain_hint), label = stringResource(R.string.email_domain),
                        keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
                    if (duplicate || input.isNotEmpty() && name == null)
                        Text(stringResource(if (duplicate) R.string.domain_duplicate else R.string.domain_invalid), color = palette.error)
                    Option(subdomains, stringResource(R.string.allow_subdomains), true) { subdomains = it }
                    Text(stringResource(R.string.domain_example, name ?: stringResource(R.string.domain_hint)), style = type.bodySmall)
                } }, confirmButton = {
                    TextButton({ if (name != null) review = JoinChange.Add(AllowedDomain(name, subdomains)) }, enabled = name != null && !duplicate) {
                        Text(stringResource(R.string.joining_review))
                    }
                }, dismissButton = { TextButton(cancel) { Text(stringResource(R.string.cancel)) } })
            return
        }
    }
    val close = { if (!panel.saving) joining.close() }
    Dialog(close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = palette.surface) {
            Column(Modifier.safeDrawingPadding().wrapContentWidth().widthIn(max = 720.dp).fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Tool(R.drawable.ms_chevron_left, stringResource(R.string.back), close)
                    Text(stringResource(R.string.joining_title), Modifier.weight(1f), style = type.titleMedium)
                    if (!panel.loading && !panel.saving) Tool(R.drawable.ms_refresh, stringResource(R.string.refresh), joining::refresh)
                }
                LazyColumn(state = list, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(organization, style = type.titleMedium)
                            if (panel.loading || panel.saving) LinearProgressIndicator(Modifier.fillMaxWidth())
                            panel.problem?.let { ProblemText(it) }
                            panel.notice?.let { Text(stringResource(when (it) {
                                JoinNotice.Saved -> R.string.joining_saved
                                JoinNotice.Changed -> R.string.organization_changed
                                JoinNotice.Unconfirmed -> R.string.joining_unconfirmed
                            }), color = if (it == JoinNotice.Saved) palette.onSurface else palette.error) }
                        }
                    }
                    if (rules == null) return@LazyColumn
                    val emails = rules.policy.emails
                    val editable = rules.editDomains && !panel.saving
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Option(rules.policy.invitation, stringResource(R.string.invitation_required), rules.owner && !panel.saving) {
                                review = JoinChange.Invitation(it)
                            }
                            HorizontalDivider(color = palette.outlineVariant)
                            if (rules.owner) {
                                val choices = buildList {
                                    add(EmailRule.AnyDomain)
                                    add(EmailRule.NoDisposable)
                                    if (rules.domains.isNotEmpty()) add(if (emails.listed) emails else EmailRule.Listed)
                                }
                                SelectSetting(R.string.domain_policy, emails, choices, !panel.saving, { stringResource(it.label) }) {
                                    if (it != emails) review = JoinChange.Emails(emails, it)
                                }
                            } else {
                                Text(stringResource(R.string.domain_policy), style = type.titleSmall)
                                Text(stringResource(emails.label))
                                Text(stringResource(R.string.joining_owner_only), style = type.bodySmall)
                            }
                            Text(stringResource(R.string.domain_effect), style = type.bodySmall, color = palette.onSurfaceVariant)
                            if (emails.listed) Text(stringResource(R.string.domain_plus), style = type.bodySmall)
                            HorizontalDivider(Modifier.padding(vertical = 10.dp), color = palette.outlineVariant)
                            Text(stringResource(R.string.allowed_domains), style = type.titleMedium)
                            if (!emails.listed) Text(stringResource(R.string.domain_inactive), style = type.bodySmall)
                            if (rules.domains.isEmpty()) Text(stringResource(R.string.no_domains))
                            if (rules.editDomains) ActionButton(stringResource(R.string.add_domain), editable, secondary = true) {
                                input = ""; subdomains = false; adding = true
                            }
                        }
                    }
                    items(rules.domains, key = { it.name }) { domain ->
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            HorizontalDivider(Modifier.padding(bottom = 8.dp), color = palette.outlineVariant)
                            Text(domain.name, style = type.titleSmall)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.weight(1f)) {
                                    Option(domain.subdomains, stringResource(R.string.allow_subdomains), editable) { review = JoinChange.Toggle(domain) }
                                }
                                if (rules.editDomains) {
                                    val remove = JoinChange.Remove(domain)
                                    TextButton({ review = remove }, enabled = editable && rules.after(remove) != null,
                                        colors = ButtonDefaults.textButtonColors(contentColor = palette.error)) { Text(stringResource(R.string.domain_remove)) }
                                }
                            }
                            if (rules.editDomains && emails.listed && rules.domains.size == 1)
                                Text(stringResource(R.string.domain_last), style = type.bodySmall)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun JoiningReview(organization: String, rules: JoiningRules, change: JoinChange, cancel: () -> Unit, save: () -> Unit) {
    val next = rules.after(change) ?: return
    val removing = change is JoinChange.Remove
    AlertDialog(onDismissRequest = cancel, containerColor = palette.surface,
        title = { Text(stringResource(if (removing) R.string.remove_domain else R.string.joining_review_title)) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(organization, style = type.titleMedium)
            when (change) {
                is JoinChange.Invitation -> Text(stringResource(if (change.required) R.string.joining_invite_only else R.string.joining_open))
                is JoinChange.Emails -> {
                    Text(stringResource(change.before.label) + " → " + stringResource(change.after.label))
                    Text(stringResource(R.string.domain_effect))
                    if (change.after.listed) {
                        Text(stringResource(R.string.domain_plus))
                        next.domains.forEach { DomainScope(it) }
                    }
                }
                is JoinChange.Add -> DomainScope(change.domain)
                is JoinChange.Toggle -> DomainScope(change.domain.copy(subdomains = !change.domain.subdomains))
                is JoinChange.Remove -> DomainScope(change.domain)
            }
            if (change !is JoinChange.Invitation && change !is JoinChange.Emails)
                Text(stringResource(if (next.policy.emails.listed) R.string.domain_active else R.string.domain_inactive))
            if (!next.policy.invitation && next.policy.emails == EmailRule.AnyDomain)
                Text(stringResource(R.string.joining_unrestricted), color = palette.error)
        } }, confirmButton = { TextButton(save) {
            if (removing) Text(stringResource(R.string.domain_remove), color = palette.error) else Text(stringResource(R.string.save))
        } }, dismissButton = { TextButton(cancel) { Text(stringResource(R.string.cancel)) } })
}

@Composable
private fun DomainScope(domain: AllowedDomain) {
    Text(stringResource(if (domain.subdomains) R.string.domain_including_subdomains else R.string.domain_exact, domain.name), style = type.titleSmall)
}
