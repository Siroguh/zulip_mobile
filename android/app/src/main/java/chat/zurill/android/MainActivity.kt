package chat.zurill.android

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowInsetsController
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.lifecycleScope
import chat.zurill.android.account.SessionModel
import chat.zurill.android.account.AccountPicker
import chat.zurill.android.account.LaunchScreen
import chat.zurill.android.account.AndroidAlerts
import chat.zurill.android.account.DirectAlerts
import chat.zurill.android.account.SignIn
import chat.zurill.android.account.ShareAccount
import chat.zurill.android.ui.ZurillTheme
import chat.zurill.android.workspace.DiagramSession
import chat.zurill.android.workspace.LocalAutoplayImages
import chat.zurill.android.workspace.WorkspaceView
import chat.zurill.android.workspace.prepareMerfolk
import chat.zurill.core.Preference
import chat.zurill.core.Setting
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val model by viewModels<SessionModel>()

    private companion object {
        // Once per process, only after the UI starts. A missing native library
        // must not prevent startup or disable the on-demand fallback.
        val merfolk = lazy {
            try { prepareMerfolk() } catch (_: LinkageError) { } catch (_: Exception) { }
        }
    }

    override fun onStart() {
        super.onStart()
        if (!merfolk.isInitialized()) lifecycleScope.launch(Dispatchers.Default) { merfolk.value }
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        model.session.value.workspace?.takeIf { it.preview.value == null }?.interaction()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val session = model.session.value
        val store = session.workspace
        if (store != null && store.preview.value == null && !session.adding && !session.choosing && !session.busy) {
            if (store.lookup.state.value != null && event.deviceId >= 0 && event.hasModifiers(KeyEvent.META_CTRL_ON) &&
                event.getUnicodeChar(0) == '.'.code) {
                if (event.repeatCount == 0) store.lookup.close()
                return true
            }
            val shortcut = keyCode == KeyEvent.KEYCODE_LEFT_BRACKET && event.hasModifiers(KeyEvent.META_CTRL_ON)
            val escape = keyCode == KeyEvent.KEYCODE_ESCAPE && event.hasNoModifiers() &&
                store.preferences.state.value.enabled(Preference.EscapeHome) == true
            if (shortcut || escape) {
                if (event.repeatCount == 0) store.goHome()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receive(intent)
    }

    private fun receive(incoming: Intent) {
        if (incoming.action == AndroidAlerts.ACTION) {
            if (incoming.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) model.openAlert(incoming.identifier)
            setIntent(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_MAIN))
            return
        }
        val callback = incoming.action == Intent.ACTION_VIEW && incoming.data?.scheme == "zulip" && incoming.data?.host == "login"
        if (incoming.action != Intent.ACTION_VIEW && incoming.action != Intent.ACTION_SEND && incoming.action != Intent.ACTION_SEND_MULTIPLE) return
        // A task restored from Recents is not a new share.
        if (incoming.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) {
            if (callback) model.browserCallback(incoming.dataString.orEmpty()) else model.receive(incoming)
        }
        setIntent(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_MAIN))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) receive(intent)
        enableEdgeToEdge()
        setContent {
            val session by model.session.collectAsStateWithLifecycle()
            val counts by model.unreads.state.collectAsStateWithLifecycle()
            val workspace = session.workspace.takeUnless { session.adding || session.preview != null }
            // Only a visible app may restore an opted-in listener. A periodic job
            // can also start this process, even when Android has just rebooted.
            LifecycleResumeEffect(Unit) {
                DirectAlerts.visible(applicationContext, true)
                onPauseOrDispose { DirectAlerts.visible(applicationContext, false) }
            }
            LifecycleStartEffect(workspace) {
                DiagramSession.start(workspace != null)
                onStopOrDispose { DiagramSession.stop() }
            }
            LifecycleResumeEffect(session.accounts, session.workspace, session.adding) {
                val others = if (session.adding || session.demo || session.workspace == null) emptySet()
                    else session.accounts.drop(1).mapTo(mutableSetOf()) { it.id }
                model.unreads.resume(others)
                onPauseOrDispose { model.unreads.pause() }
            }
            val device by model.reading.state.collectAsStateWithLifecycle()
            val dark = when (device.options?.theme) {
                Setting.Theme.Dark -> true
                Setting.Theme.Light -> false
                Setting.Theme.System, null -> isSystemInDarkTheme()
            }
            SideEffect {
                val bars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                window.insetsController?.setSystemBarsAppearance(if (dark) 0 else bars, bars)
            }
            ZurillTheme(dark, device.options?.messageTypography) {
                CompositionLocalProvider(LocalAutoplayImages provides (device.options?.autoplayImages == true)) {
                    Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
                        val store = session.workspace
                        if (session.preview != null) LaunchScreen(requireNotNull(session.preview), session.accounts.first(), session.offlineFiles, model::dismissPreview)
                        else if (store == null || session.adding) SignIn(session, model)
                        else key(store) {
                            val unreadElsewhere = session.accounts.drop(1).any { account ->
                                counts[account.id]?.let { !it.failed && (it.total?.count ?: 0) > 0 } == true
                            }
                            WorkspaceView(store, session, model.pause(session.demo), unreadElsewhere,
                                { model.chooseAccounts(true) }, { if (model.session.value.workspace === store) model.signOut() }, model::signInAgain,
                                model::choosePanelAccount)
                        }
                        if (session.choosing) AccountPicker(session, counts, { model.unreads.refresh(force = true) },
                            model::switchAccount, model::removeOther, model::addAccount) {
                            model.chooseAccounts(false)
                        }
                        ShareAccount(session, model)
                    }
                }
            }
        }
    }
}
