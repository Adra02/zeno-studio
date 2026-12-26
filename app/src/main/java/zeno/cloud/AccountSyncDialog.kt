package zeno.cloud

import android.app.Activity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun AccountSyncDialog(
    auth: SupabaseAuth,
    sync: SupabaseProjectSync,
    onDismiss: () -> Unit,
    refreshKey: Int = 0,
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val lifecycle = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var session by remember { mutableStateOf(auth.currentSession()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }

    fun refreshSession() { session = auth.currentSession() }
    LaunchedEffect(refreshKey) { refreshSession() }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshSession()
        }
        lifecycle.lifecycle.addObserver(observer)
        onDispose { lifecycle.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(session?.userId) {
        if (session != null && message.isBlank()) {
            busy = true
            runCatching { withContext(Dispatchers.IO) { sync.syncNow() } }
                .onSuccess { message = it.message }
                .onFailure { message = it.message ?: "Sincronizzazione non riuscita." }
            busy = false
        }
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Account Zeno") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!auth.configured()) {
                    Text("Supabase non è ancora configurato. Inserisci URL e chiave pubblica in local.properties e abilita Google nel progetto Supabase.")
                } else if (session == null) {
                    Text("Accedi con lo stesso account Google in Zeno REC e Zeno Start.")
                } else {
                    Text("Accesso attivo${session?.email?.let { ": $it" } ?: ""}")
                    Text("ID account: ${session?.userId?.take(8)}…")
                }
                if (busy) Row { CircularProgressIndicator(); Text("  Sincronizzazione in corso…") }
                if (message.isNotBlank()) Text(message, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (session == null && auth.configured()) {
                    TextButton(enabled = !busy && activity != null, onClick = {
                        runCatching { auth.beginGoogleOAuth(activity!!) }
                            .onFailure { message = it.message ?: "Avvio accesso Google non riuscito." }
                    }) { Text("Continua con Google") }
                } else if (session != null) {
                    TextButton(enabled = !busy, onClick = {
                        message = ""
                        busy = true
                        scope.launch {
                            runCatching { withContext(Dispatchers.IO) { sync.syncNow() } }
                                .onSuccess { message = it.message }
                                .onFailure { message = it.message ?: "Sincronizzazione non riuscita." }
                            busy = false
                        }
                    }) { Text("Sincronizza ora") }
                    TextButton(enabled = !busy, onClick = {
                        busy = true
                        scope.launch {
                            runCatching { withContext(Dispatchers.IO) { auth.logout() } }
                                .onSuccess {
                                    session = null
                                    message = "Sessione e token rimossi. I progetti locali restano nascosti fino al nuovo accesso con lo stesso account; il cloud non viene cancellato."
                                }
                                .onFailure { message = it.message ?: "Logout locale non riuscito." }
                            busy = false
                        }
                    }) { Text("Esci dall'account") }
                }
                TextButton(enabled = !busy, onClick = onDismiss) { Text("Chiudi") }
            }
        },
    )
}
