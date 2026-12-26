package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun WorkplaceDialog(organization: String, workplace: WorkplaceMembership, group: UserGroup,
                             close: () -> Unit, save: (WorkplaceChange) -> Unit) {
    var filter by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<WorkplaceChange?>(null) }
    val query = filter.trim()
    val list = key(query) { rememberLazyListState() }
    val people by produceState<List<Person>?>(null, query) {
        value = withContext(Dispatchers.Default) { workplace.people(group, query) }
    }
    val edit = pending
    if (edit != null) {
        val action = if (edit.add) R.string.workplace_add else R.string.workplace_remove
        AlertDialog(onDismissRequest = { pending = null }, containerColor = palette.surface,
            title = { Text(stringResource(R.string.review_changes), style = type.titleLarge) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(organization, style = type.titleMedium)
                Text(stringResource(if (edit.add) R.string.workplace_review_add else R.string.workplace_review_remove,
                    edit.person.displayName(), edit.person.id, group.name))
                Text(stringResource(when {
                    edit.otherMembership -> R.string.workplace_other
                    edit.add -> R.string.workplace_enters
                    else -> R.string.workplace_leaves
                }))
                Text(stringResource(R.string.workplace_access), style = type.bodySmall)
            } },
            confirmButton = { TextButton({ save(edit) }) { Text(stringResource(action)) } },
            dismissButton = { TextButton({ pending = null }) { Text(stringResource(R.string.back)) } })
        return
    }
    val remove = workplace.allowed(group, false)
    AlertDialog(onDismissRequest = close, modifier = Modifier.safeDrawingPadding(), containerColor = palette.surface,
        properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(R.string.org_workplace), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(group.name, style = type.titleMedium)
            Field(filter, { filter = it }, stringResource(R.string.filter_people), icon = R.drawable.ms_search) {
                if (filter.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { filter = "" }
            }
            val rows = people
            if (rows == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            else LazyColumn(state = list) {
                if (rows.isEmpty()) item { Text(stringResource(R.string.no_matches)) }
                items(rows, key = { it.id }) { person ->
                    val direct = person.id in group.members
                    val label = when {
                        !direct -> R.string.workplace_add
                        remove -> R.string.workplace_remove
                        else -> R.string.workplace_direct
                    }
                    GroupRow(person.displayName(), stringResource(label), !direct || remove) { pending = workplace.review(group, person) }
                }
            }
        } }, confirmButton = { TextButton(close) { Text(stringResource(R.string.back)) } })
}
