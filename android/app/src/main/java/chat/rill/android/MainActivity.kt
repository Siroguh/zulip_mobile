package chat.rill.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.rill.android.account.SessionModel
import chat.rill.android.account.SignIn
import chat.rill.android.ui.RillTheme
import chat.rill.android.workspace.WorkspaceView

class MainActivity : ComponentActivity() {
    private val model by viewModels<SessionModel>()

    override fun onUserInteraction() {
        super.onUserInteraction()
        model.session.value.workspace?.availability?.interaction()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val session by model.session.collectAsStateWithLifecycle()
            RillTheme {
                Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
                    val store = session.workspace
                    if (store == null) SignIn(session, model)
                    else WorkspaceView(store, session, model::signOut)
                }
            }
        }
    }
}
