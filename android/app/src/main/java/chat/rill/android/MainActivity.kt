package chat.rill.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import chat.rill.android.account.SessionModel
import chat.rill.android.account.SignIn
import chat.rill.android.ui.*

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val model = viewModel<SessionModel>()
            val session by model.session.collectAsStateWithLifecycle()
            RillTheme {
                Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
                    val store = session.workspace
                    if (store == null) SignIn(session, model)
                    else Column(Modifier.widthIn(max = 520.dp).padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text(store.client.me.name, style = type.titleLarge)
                        Text(store.client.organization)
                        session.problem?.let { ProblemText(it) }
                        ActionButton(stringResource(if (session.demo) R.string.leave_demo else R.string.sign_out),
                            enabled = !session.busy, onClick = model::signOut)
                    }
                }
            }
        }
    }
}
