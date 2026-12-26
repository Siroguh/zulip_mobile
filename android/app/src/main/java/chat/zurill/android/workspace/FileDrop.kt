package chat.zurill.android.workspace

import android.widget.Toast
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.toAndroidDragEvent
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

/** Ask Android for access only on drop. Never convert an untrusted URI to text. */
@Composable
internal fun Modifier.fileDrop(store: WorkspaceStore, visit: Long, enabled: Boolean, choose: Boolean = false, edit: Long? = null,
                               saved: SavedComposer? = null): Modifier {
    val activity = LocalActivity.current ?: return this
    if (!enabled) return this
    val tools = saved?.tools ?: if (edit == null) store.composer else store.editTools
    fun ready() = store.state.value.visit == visit && tools.panel.value == null && store.quotes.state.value == null &&
        when {
            saved != null -> saved.canAttach()
            store.library.composer != null || store.schedule.composer != null -> false
            choose -> store.state.value.inspection == null
            else -> store.canAttachUpload(edit)
        }
    var over by remember(store, visit, edit, choose, saved) { mutableStateOf(false) }
    val target = remember(activity, store, visit, edit, choose, saved) {
        object : DragAndDropTarget {
            override fun onEntered(event: DragAndDropEvent) { over = true }
            override fun onExited(event: DragAndDropEvent) { over = false }
            override fun onEnded(event: DragAndDropEvent) { over = false }

            override fun onDrop(event: DragAndDropEvent): Boolean {
                over = false
                val drag = event.toAndroidDragEvent()
                val clip = drag.clipData ?: return false
                if (!ready() || (0 until clip.itemCount).none { clip.getItemAt(it).uri != null }) return false
                if (clip.itemCount > MAX_UPLOAD_FILES) {
                    Toast.makeText(activity, activity.getString(R.string.upload_count_error, MAX_UPLOAD_FILES), Toast.LENGTH_SHORT).show()
                    return false
                }
                val access = try { activity.requestDragAndDropPermissions(drag) } catch (_: SecurityException) { null }
                if (access == null) {
                    Toast.makeText(activity, R.string.upload_access_error, Toast.LENGTH_SHORT).show()
                    return false
                }
                val documents = activity.clipDocuments(clip)
                if (choose) store.quotes.dropFiles(visit, clip.itemCount, access::release, documents)
                else tools.selectFiles(clip.itemCount, reviewSingle = true, release = access::release, document = documents)
                return true
            }
        }
    }
    val drop = dragAndDropTarget(shouldStartDragAndDrop = { ready() }, target = target)
    return if (!over) drop else drop.background(palette.secondary.copy(alpha = .1f), control).border(2.dp, palette.secondary, control)
}
