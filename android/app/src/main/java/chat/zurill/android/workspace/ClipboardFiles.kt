package chat.zurill.android.workspace

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Process
import android.widget.Toast
import chat.zurill.android.R
import chat.zurill.core.ComposerTools
import chat.zurill.core.LinkPaste
import chat.zurill.core.MAX_UPLOAD_FILES
import chat.zurill.core.Selection
import chat.zurill.core.Upload
import chat.zurill.core.pasteFormula
import chat.zurill.core.formattedPaste

/** Check the entire selection before querying even the first provider. */
internal fun Context.requireFileGrants(uris: List<Uri>) {
    require(uris.size in 1..MAX_UPLOAD_FILES && uris.distinct().size == uris.size)
    require(uris.all { it.scheme == "content" && !it.authority.isNullOrBlank() })
    for (uri in uris) enforceUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION, null)
}

/** Read only on a paste gesture. Never coerce file URIs or embedded intents to text. */
internal fun Context.readClip(): ClipData? = try {
    getSystemService(ClipboardManager::class.java)?.primaryClip
} catch (_: SecurityException) { null }

internal fun ClipData?.formula(selection: Selection): LinkPaste? {
    if (this == null || itemCount != 1) return null
    val item = getItemAt(0)
    if (item.uri != null || item.intent != null) return null
    return selection.pasteFormula(item.htmlText ?: return null, item.text?.toString() ?: return null)
}

internal fun ClipData?.formatted(selection: Selection): LinkPaste? {
    if (this == null || itemCount != 1) return null
    val item = getItemAt(0)
    if (item.intent != null || item.uri != null) return null
    val text = item.text ?: return null
    val html = item.htmlText ?: (text as? android.text.Spanned)?.let { android.text.Html.toHtml(it, android.text.Html.TO_HTML_PARAGRAPH_LINES_INDIVIDUAL) }
    return selection.formattedPaste(text.toString(), html)
}

/** Return false for ordinary keyboard pastes so Android keeps native selection and undo. */
internal fun Context.pasteFiles(tools: ComposerTools, keyboard: Boolean = false, clip: ClipData? = readClip()): Boolean {
    val count = clip?.itemCount ?: 0
    if (clip == null || count == 0 || (0 until count).none { clip.getItemAt(it).let { item -> item.uri != null || item.intent != null } }) {
        if (keyboard) return false
        Toast.makeText(this, R.string.clipboard_no_files, Toast.LENGTH_SHORT).show()
        return true
    }
    tools.selectFiles(count, reviewSingle = true, document = clipDocuments(clip))
    return true
}

internal fun Context.clipDocuments(clip: ClipData): (Int) -> Upload {
    val app = applicationContext
    val count = clip.itemCount
    val uris by lazy {
        List(count) { index ->
            val item = clip.getItemAt(index)
            require(item.intent == null && item.text.isNullOrEmpty() && item.htmlText == null)
            requireNotNull(item.uri)
        }.also(app::requireFileGrants)
    }
    return { app.contentResolver.document(uris[it]) }
}
