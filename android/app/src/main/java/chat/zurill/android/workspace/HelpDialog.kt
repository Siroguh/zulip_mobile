package chat.zurill.android.workspace

import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import chat.zurill.android.R
import chat.zurill.android.openBrowser
import chat.zurill.android.ui.*
import java.net.URI

private const val FEEDBACK_ADDRESS = "feedback@zulip.com"

// Only public destinations. No account, organization, message or diagnostic data is needed.
internal enum class HelpOption(val label: Int, private val path: String? = null) {
    Center(R.string.help_center, "/help/"),
    Support(R.string.help_support, "/help/contact-support"),
    Integrations(R.string.help_integrations, "/integrations/"),
    RequestIntegration(R.string.help_request_integration, "/help/request-an-integration"),
    Feedback(R.string.help_feedback, "/help/contact-support#product-feedback"),
    Email(R.string.help_email);

    fun open(browser: (String) -> Unit, composeEmail: (String) -> Unit): Boolean = try {
        if (this == Email) {
            composeEmail("mailto:$FEEDBACK_ADDRESS")
        } else {
            val url = URI.create("https://zulip.com${requireNotNull(path)}")
            require(url.scheme == "https" && url.rawAuthority == "zulip.com" && url.rawQuery == null)
            browser(url.toASCIIString())
        }
        true
    } catch (_: RuntimeException) {
        // Android may have no handler, or device policy may block it.
        false
    }
}

@Composable
internal fun HelpDialog(close: () -> Unit) {
    val context = LocalContext.current
    var failed by remember { mutableStateOf<HelpOption?>(null) }
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        title = { Text(stringResource(R.string.help), Modifier.semantics { heading() }, style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            Text(stringResource(R.string.help_browser_hint), style = type.bodyMedium, color = palette.onSurfaceVariant)
            for (option in HelpOption.entries) {
                val email = option == HelpOption.Email
                if (email) {
                    HorizontalDivider(Modifier.padding(vertical = 8.dp), color = palette.outlineVariant)
                    Text(stringResource(R.string.help_email_hint), style = type.bodyMedium, color = palette.onSurfaceVariant)
                }
                if (failed == option) Text(stringResource(if (email) R.string.help_no_email else R.string.no_browser),
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = type.bodyMedium, color = palette.error)
                TextButton(onClick = {
                    val opened = option.open(browser = { context.openBrowser(it) }, composeEmail = {
                        context.startActivity(Intent(Intent.ACTION_SENDTO, it.toUri()))
                    })
                    failed = if (opened) null else option
                }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = control) {
                    Column(Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(stringResource(option.label), style = type.titleSmall)
                        if (email) Text(FEEDBACK_ADDRESS, style = type.bodySmall, color = palette.onSurfaceVariant)
                    }
                    Symbol(if (email) R.drawable.ms_alternate_email else R.drawable.ms_open_in_new)
                }
            }
        } }, confirmButton = { TextButton(close) { Text(stringResource(R.string.close)) } })
}
