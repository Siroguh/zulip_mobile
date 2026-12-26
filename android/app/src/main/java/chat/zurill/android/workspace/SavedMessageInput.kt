package chat.zurill.android.workspace

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.core.*

@Composable
internal fun SavedMessageInput(store: WorkspaceStore, composer: SavedComposer, busy: Boolean) = key(composer) {
    val state by store.state.collectAsStateWithLifecycle()
    val preferences by store.preferences.state.collectAsStateWithLifecycle()
    val posting by composer.posting.collectAsStateWithLifecycle()
    posting?.let { PostingNotice(it, composer::refreshPosting) }
    val drop = !busy && state.uploadLimitMiB != 0 && composer.canAttach()
    Column(Modifier.fillMaxWidth().fileDrop(store, state.visit, drop, saved = composer)) {
        // Save and Schedule belong to the enclosing review. Enter always edits the message.
        MessageInput(state, store, preferences, composer.chat, allowed = false, submit = {}, saved = composer, saving = busy)
    }
    UploadsDialog(store, state, composer)
}
