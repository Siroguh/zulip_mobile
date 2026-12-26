package chat.zurill.android

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Browser
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.net.toUri
import java.net.URI

/** Resolve a generic browser before attaching the actual URL. Apps registered only
 * for a particular site must never receive sign-in tokens or reviewed playground code. */
internal fun Context.openBrowser(url: String, inApp: Boolean = false) {
    val uri = URI(url)
    require(uri.scheme.equals("https", true) || uri.scheme.equals("http", true))
    require(uri.host != null && uri.rawUserInfo == null && !uri.rawAuthority.endsWith(':'))
    require(uri.port == -1 || uri.port in 1..65535)
    val generic = Intent(Intent.ACTION_VIEW, "https://example.invalid/".toUri())
        .addCategory(Intent.CATEGORY_BROWSABLE)
    val flags = PackageManager.ResolveInfoFlags.of((PackageManager.MATCH_DEFAULT_ONLY or PackageManager.GET_RESOLVED_FILTER).toLong())
    val preferred = packageManager.resolveActivity(generic, flags)?.activityInfo?.packageName
    val browsers = packageManager.queryIntentActivities(generic, flags)
        .filter { it.filter?.countDataAuthorities() == 0 }.map { it.activityInfo.packageName }.distinct()
    // Both intents are ACTION_VIEW. Browsers without Custom Tabs support open a regular page.
    val view = if (inApp) CustomTabsIntent.Builder().setShowTitle(true).setInstantAppsEnabled(false).build().intent.apply {
        addCategory(Intent.CATEGORY_BROWSABLE)
        // Let the browser apply its own language and privacy preferences.
        removeExtra(Browser.EXTRA_HEADERS)
    } else generic
    val destination = url.toUri().normalizeScheme()
    val targets = browsers.map { Intent(view).setPackage(it).setData(destination) }
    val direct = targets.firstOrNull { it.`package` == preferred } ?: targets.singleOrNull()
    if (direct != null) startActivity(direct) else {
        check(targets.isNotEmpty())
        startActivity(Intent.createChooser(targets.first(), null)
            .putExtra(Intent.EXTRA_INITIAL_INTENTS, targets.drop(1).toTypedArray()))
    }
}
