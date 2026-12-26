package chat.zurill.android.ui

import android.app.LocaleConfig
import android.app.LocaleManager
import android.os.LocaleList
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import chat.zurill.android.R

@Composable
internal fun AppLanguage(compact: Boolean = false) {
    var open by remember { mutableStateOf(false) }
    val title = stringResource(R.string.app_language)
    if (compact) Tool(R.drawable.ms_language, title) { open = true }
    else TextButton({ open = true }) { Text(title) }
    if (!open) return

    val context = LocalContext.current
    val manager = requireNotNull(context.getSystemService(LocaleManager::class.java))
    val languages = remember(context) { requireNotNull(LocaleConfig(context).supportedLocales) }
    val current = manager.applicationLocales[0]?.language
    AlertDialog(onDismissRequest = { open = false }, containerColor = palette.surface,
        title = { Text(title, style = type.titleLarge) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup()) {
            Text(stringResource(R.string.app_language_hint), Modifier.padding(bottom = 12.dp))
            for (index in -1 until languages.size()) {
                val locale = if (index < 0) null else languages[index]
                val selected = current == locale?.language
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected, role = Role.RadioButton) {
                    open = false
                    if (!selected) manager.applicationLocales = if (locale == null) LocaleList.getEmptyLocaleList() else LocaleList(locale)
                }, verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected, onClick = null)
                    Text(locale?.getDisplayName(locale)?.replaceFirstChar { it.titlecase(locale) }
                        ?: stringResource(R.string.follow_system), Modifier.padding(start = 12.dp))
                }
            }
        } }, confirmButton = { TextButton({ open = false }) { Text(stringResource(R.string.cancel)) } })
}
