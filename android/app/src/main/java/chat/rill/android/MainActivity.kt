package chat.rill.android

import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.rill.android.account.SessionModel
import chat.rill.android.account.AccountPicker
import chat.rill.android.account.SignIn
import chat.rill.android.ui.RillTheme
import chat.rill.android.workspace.WorkspaceView
import chat.rill.core.Preference

class MainActivity : ComponentActivity() {
    private val model by viewModels<SessionModel>()

    override fun onUserInteraction() {
        super.onUserInteraction()
        model.session.value.workspace?.interaction()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val session = model.session.value
        val store = session.workspace
        if (store != null && !session.adding && !session.choosing && !session.busy) {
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val session by model.session.collectAsStateWithLifecycle()
            RillTheme {
                Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
                    val store = session.workspace
                    if (store == null || session.adding) SignIn(session, model)
                    else key(store) { WorkspaceView(store, session, { model.chooseAccounts(true) }, model::signOut) }
                    if (session.choosing) AccountPicker(session, model::switchAccount, model::removeOther, model::addAccount) {
                        model.chooseAccounts(false)
                    }
                }
            }
        }
    }
}
