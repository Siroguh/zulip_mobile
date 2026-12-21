package chat.rill.android.workspace

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*

@Composable
internal fun RecipientBar(state: Workspace, dispatch: (Action) -> Unit) {
    val selected = state.recipients
    if (selected == null) {
        TextButton({ dispatch(Action.NewGroup) }, Modifier.padding(horizontal = 8.dp)) {
            Symbol(R.drawable.ms_group)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.new_group))
        }
        return
    }
    val unavailable = !state.loading && selected.any { it !in state.people || it.id in state.mutedUsers }
    Text(stringResource(when {
        unavailable -> R.string.recipients_unavailable
        selected.size < 2 -> R.string.choose_recipients
        else -> R.string.separate_group
    }), Modifier.padding(horizontal = 16.dp, vertical = 6.dp), style = type.bodySmall,
        color = if (unavailable) palette.error else palette.onSurfaceVariant)
    if (selected.isNotEmpty()) LazyRow(contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(selected, key = Person::id) { person ->
            RecipientChip(person, person.id in state.mutedUsers, !state.loading && person !in state.people) {
                dispatch(Action.ToggleRecipient(person))
            }
        }
    }
}

@Composable
internal fun RecipientChip(person: Person, muted: Boolean, missing: Boolean, enabled: Boolean = true, remove: () -> Unit) {
    val name = if (muted) stringResource(R.string.muted_user) else person.displayName()
    val label = stringResource(R.string.remove_recipient, name)
    InputChip(selected = true, onClick = remove, enabled = enabled,
        modifier = Modifier.semantics { contentDescription = label }, shape = control,
        colors = InputChipDefaults.inputChipColors(selectedContainerColor = palette.surfaceContainerHigh,
            selectedTrailingIconColor = palette.onSurfaceVariant),
        border = BorderStroke(1.dp, palette.outlineVariant),
        label = { Text(name, color = if (muted || missing) palette.error else palette.onSurface) },
        trailingIcon = { Symbol(R.drawable.ms_close, Modifier.size(16.dp)) })
}

@Composable
internal fun RecipientRow(person: Person, selected: Boolean, detail: StatusLine?, dispatch: (Action) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(selected, role = Role.Checkbox) { dispatch(Action.ToggleRecipient(person)) }
        .heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Checkbox(selected, null)
        Column(Modifier.weight(1f)) {
            Text(person.displayName(), style = type.bodyLarge)
            StatusText(detail)
        }
    }
    HorizontalDivider(Modifier.padding(start = 49.dp), color = palette.outlineVariant)
}
