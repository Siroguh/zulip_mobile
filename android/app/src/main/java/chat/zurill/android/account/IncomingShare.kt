package chat.zurill.android.account

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.android.workspace.LocalReading
import chat.zurill.android.workspace.MarkdownSummary
import chat.zurill.android.workspace.document
import chat.zurill.android.workspace.label
import chat.zurill.android.workspace.openLabel
import chat.zurill.android.workspace.requireFileGrants
import chat.zurill.core.ExternalConversation
import chat.zurill.core.MAX_UPLOAD_FILES
import chat.zurill.core.Upload
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Identity matters: two shares with the same text are independent requests. */
internal class IncomingShare(val text: String? = null, val files: List<Upload> = emptyList(),
                             val loading: Boolean = false, val denied: Boolean = false,
                             val viewing: Boolean = false, val conversation: ExternalConversation? = null)

// Read metadata only after checking the whole batch. Never coerce a URI into text or
// use general provider access in place of a read grant from the sharing app.
internal suspend fun Intent.readShare(context: Context): IncomingShare = try {
    val multiple = action == Intent.ACTION_SEND_MULTIPLE
    val clip = clipData
    val count = clip?.itemCount ?: 0
    require(count <= MAX_UPLOAD_FILES && (multiple || count <= 1))
    val items = List(count) { requireNotNull(clip).getItemAt(it) }
    require(items.none { it.intent != null })
    val streams = when {
        !hasExtra(Intent.EXTRA_STREAM) -> emptyList()
        multiple -> requireNotNull(IntentCompat.getParcelableArrayListExtra(this, Intent.EXTRA_STREAM, Uri::class.java))
        else -> listOf(requireNotNull(IntentCompat.getParcelableExtra(this, Intent.EXTRA_STREAM, Uri::class.java)))
    }
    val clipped = items.mapNotNull { it.uri }
    val uris = streams.ifEmpty { clipped }
    // EXTRA_TEXT may be a single caption or a parallel list for SEND_MULTIPLE.
    @Suppress("DEPRECATION") val caption = extras?.get(Intent.EXTRA_TEXT)
    val text = when (caption) {
        null -> items.mapNotNull { it.text }.joinToString("\n")
        is CharSequence -> caption.toString()
        is List<*> -> {
            require(multiple && caption.size == uris.size && caption.all { it == null || it is CharSequence })
            caption.filterNotNull().joinToString("\n")
        }
        else -> throw IllegalArgumentException()
    }
    require(text.length <= 65_536 && '\u0000' !in text)
    if (uris.isEmpty()) {
        require(!multiple && !hasExtra(Intent.EXTRA_STREAM) && type in setOf("text/plain", "text/markdown") && text.isNotBlank())
        IncomingShare(text, conversation = ExternalConversation.parse(text.trim()))
    } else {
        require(clipped == uris && items.size == uris.size)
        if (flags and Intent.FLAG_GRANT_READ_URI_PERMISSION == 0) throw SecurityException()
        context.requireFileGrants(uris)
        val files = uris.map { uri ->
            currentCoroutineContext().ensureActive()
            context.contentResolver.document(uri)
        }
        IncomingShare(text, files)
    }
} catch (_: IllegalArgumentException) { IncomingShare() }
catch (_: Exception) { currentCoroutineContext().ensureActive(); IncomingShare(denied = true) }

@Composable
internal fun ShareAccount(session: Session, model: SessionModel) {
    val pending by model.incoming.collectAsStateWithLifecycle()
    val share = pending ?: return
    val text = share.text
    val link = share.conversation
    val search = link?.search
    val view = link?.view
    val panel = link?.panel
    val openLabel = when {
        panel != null -> panel.openLabel
        view != null -> R.string.open_view_link
        search != null -> R.string.open_search_link
        else -> R.string.open_link
    }
    if ((text != null || link != null) && (session.workspace == null || session.adding || session.choosing)) return
    var opening by remember(share) { mutableStateOf(share.viewing && link != null) }
    val accounts = if (session.demo) listOf(null) else session.accounts
    val choices = if (opening && link != null) accounts.filter { session.matches(link, it) } else accounts
    fun cancel() = model.dismiss(share)
    AlertDialog(onDismissRequest = ::cancel, containerColor = palette.surface,
        title = { Text(stringResource(when {
            opening -> openLabel
            share.viewing -> R.string.link_failed
            else -> R.string.share_to_zurill
        }), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (share.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            else if (text == null && link == null) Text(stringResource(when {
                share.viewing -> R.string.invalid_conversation_link
                share.denied -> R.string.upload_access_error
                else -> R.string.share_invalid
            })) else {
                if (opening && link != null) {
                    Text(link.origin, style = type.titleSmall)
                    if (view != null) Text(stringResource(view.label), style = type.bodyMedium)
                    if (search != null) Text(search.text, style = type.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis)
                    Text(stringResource(when {
                        choices.isEmpty() -> R.string.link_no_account
                        panel != null -> R.string.panel_choose_account
                        view != null -> R.string.view_choose_account
                        search != null -> R.string.search_choose_account
                        else -> R.string.link_choose_account
                    }), style = type.bodyMedium)
                    if (choices.isEmpty() && !session.demo) TextButton(model::addAccount, enabled = !session.busy) {
                        Text(stringResource(R.string.add_account))
                    }
                } else {
                    if (share.files.isNotEmpty()) Text(stringResource(R.string.share_files_count, share.files.size), style = type.titleSmall)
                    if (!text.isNullOrEmpty()) LocalReading { MarkdownSummary(text) }
                    Text(stringResource(R.string.share_choose_account), style = type.bodySmall, color = palette.onSurfaceVariant)
                }
                if (text != null && link != null) TextButton({ opening = !opening }, enabled = !session.busy) {
                    Text(stringResource(if (opening) R.string.share_link_instead else openLabel))
                }
                if (session.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                session.problem?.let { ProblemText(it) }
                for (account in choices) {
                    HorizontalDivider(color = palette.outlineVariant)
                    Column(Modifier.fillMaxWidth().clickable(!session.busy) { model.shareTo(share, account, opening) }
                        .heightIn(min = 56.dp).padding(vertical = 8.dp)) {
                        Text(account?.id?.origin?.removePrefix("https://") ?: session.workspace?.client?.organization.orEmpty(), style = type.titleSmall)
                        Text(account?.email ?: session.workspace?.client?.me?.name.orEmpty(), style = type.bodyMedium)
                    }
                }
            }
        } }, confirmButton = { TextButton(::cancel) { Text(stringResource(if (text == null && link == null && !share.loading) R.string.close else R.string.cancel)) } })
}
