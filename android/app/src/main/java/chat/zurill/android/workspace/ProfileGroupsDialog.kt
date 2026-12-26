package chat.zurill.android.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.semantics.Role
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun ProfileGroupsDialog(profile: ProfileGroups, state: GroupState, groups: UserGroups, me: Long) {
    var filter by remember { mutableStateOf("") }
    val rows = remember(state.directory, state.settings, profile.person) { state.memberships(me) }
    val pending = profile.pending
    val available = profile.person in state.directory?.people.orEmpty()
    val ready = available && !state.loading && !state.saving && state.problem == null
    val list = rememberLazyListState()
    LaunchedEffect(filter) { list.scrollToItem(0) }
    AlertDialog(onDismissRequest = groups::backFromProfile, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(R.string.user_groups), style = type.titleLarge) },
        text = {
            LazyColumn(Modifier.fillMaxWidth(), state = if (pending == null) list else rememberLazyListState()) {
                item {
                    Text(stringResource(R.string.user_identity, profile.person.displayName(), profile.person.id), style = type.titleSmall,
                        modifier = Modifier.padding(bottom = 12.dp))
                    if (state.loading || state.saving) LinearProgressIndicator(Modifier.fillMaxWidth())
                    state.problem?.let {
                        ProblemText(it)
                        TextButton(groups::load) { Text(stringResource(R.string.retry)) }
                    }
                    if (!available && !state.loading && state.problem == null) Text(stringResource(R.string.user_changed))
                }
                if (!available || state.problem != null) return@LazyColumn
                if (pending != null) {
                    item {
                        if (pending !in rows) Text(stringResource(R.string.membership_changed), color = palette.error)
                        else {
                            Text(stringResource(if (pending.direct) R.string.remove_from_group else R.string.add_to_group,
                                profile.person.displayName(), pending.group.name))
                            if (pending.inherited.isNotEmpty()) Text(stringResource(R.string.retains_membership,
                                pending.inherited.joinToString { it.displayName }), Modifier.padding(top = 12.dp))
                            profile.problem?.let { ProblemText(it) }
                        }
                    }
                } else {
                    item {
                        Field(filter, { filter = it }, stringResource(R.string.filter_groups), icon = R.drawable.ms_search)
                    }
                    val results = rows.filter { it.group.name.contains(filter.trim(), true) }
                    if (results.isEmpty() && !state.loading) item { Text(stringResource(R.string.empty), Modifier.padding(top = 12.dp)) }
                    for ((member, items) in results.groupBy { it.member }) {
                        item { Text(stringResource(if (member) R.string.membership_current else R.string.membership_available),
                            style = type.labelMedium, modifier = Modifier.padding(vertical = 12.dp)) }
                        items(items, key = { it.group.id }) { row ->
                            val label = stringResource(if (row.direct) R.string.remove_group_member else R.string.add_group_member)
                            HorizontalDivider(color = palette.outlineVariant)
                            Row(Modifier.fillMaxWidth().heightIn(min = 52.dp)
                                .then(if (row.editable) Modifier.clickable(ready, label, Role.Button) { groups.askMembership(row) } else Modifier)
                                .padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Column(Modifier.weight(1f)) {
                                    Text(row.group.name, style = type.titleSmall)
                                    if (row.direct) Text(stringResource(R.string.direct_membership), style = type.bodySmall)
                                    if (row.inherited.isNotEmpty()) Text(stringResource(R.string.via_groups,
                                        row.inherited.joinToString { it.displayName }), style = type.bodySmall)
                                }
                                if (row.editable) Text(label, style = type.labelLarge, color = palette.primary)
                            }
                        }
                    }
                }
            }
        }, confirmButton = {
            if (pending != null && pending in rows) TextButton(groups::confirmMembership, enabled = ready) {
                Text(stringResource(if (pending.direct) R.string.remove_group_member else R.string.add_group_member))
            }
        }, dismissButton = {
            TextButton(groups::backFromProfile, enabled = !state.saving) {
                Text(stringResource(if (pending == null) R.string.back else R.string.cancel))
            }
        })
}
