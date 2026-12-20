package chat.rill.android.workspace

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Process
import android.widget.Toast
import chat.rill.android.R
import chat.rill.core.ComposerTools
import chat.rill.core.MAX_UPLOAD_FILES
import chat.rill.core.Upload

/** Check the entire selection before querying even the first provider. */
internal fun Context.requireFileGrants(uris: List<Uri>) {
    require(uris.size in 1..MAX_UPLOAD_FILES && uris.distinct().size == uris.size)
    require(uris.all { it.scheme == "content" && !it.authority.isNullOrBlank() })
    for (uri in uris) enforceUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION, null)
}

/** Read only on a paste gesture. Return false for ordinary text so Android keeps its
 * native selection/undo behavior. Never coerce file URIs or embedded intents to text. */
internal fun Context.pasteFiles(tools: ComposerTools, keyboard: Boolean = false): Boolean {
    val clip = try { getSystemService(ClipboardManager::class.java)?.primaryClip } catch (_: SecurityException) { null }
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
