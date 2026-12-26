package chat.zurill.android.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

internal val OrganizationImage.label get() = when (this) {
    OrganizationImage.Icon -> R.string.org_icon
    OrganizationImage.LightLogo -> R.string.org_logo_light
    OrganizationImage.DarkLogo -> R.string.org_logo_dark
}

internal data class OrganizationPicture(val kind: OrganizationImage, val organization: String, val changed: Boolean)

@Composable
internal fun OrganizationImagesDialog(panel: OrganizationPanel, settings: OrganizationSettings, organization: String, close: () -> Unit) {
    var selected by remember { mutableStateOf<OrganizationImage?>(null) }
    val kind = selected
    val busy = panel.loading || panel.saving
    if (kind != null) panel.images[kind]?.let { image ->
        key(kind, image, panel.owner) {
            PictureEditor(image.uploadedUrl, image.maxMiB, true, busy, panel.failed,
                load = { settings.previewImage(kind, image) }, save = { settings.changeImage(panel, kind, it) },
                back = { if (!busy) selected = null }, organizationPicture = OrganizationPicture(kind, organization, panel.changed))
        }
        return
    }
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        title = { Text(stringResource(R.string.org_images), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            Text(organization, style = type.titleMedium, modifier = Modifier.padding(bottom = 12.dp))
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (panel.changed) Text(stringResource(R.string.organization_changed), color = palette.error)
            for ((target, image) in panel.images) {
                HorizontalDivider(color = palette.outlineVariant)
                Row(Modifier.fillMaxWidth().clickable(!busy) { selected = target }.padding(vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(target.label), style = type.titleSmall)
                        Text(stringResource(if (image.uploadedUrl == null) R.string.org_image_default else R.string.org_image_current),
                            style = type.bodySmall, color = palette.onSurfaceVariant)
                    }
                    Symbol(R.drawable.ms_chevron_right)
                }
            }
        } }, confirmButton = { TextButton(close) { Text(stringResource(R.string.back)) } })
}
