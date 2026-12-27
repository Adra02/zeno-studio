package zeno.cloud

import android.app.Activity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Green success, amber warning, red error: same colours in REC and Start. */
@Composable
fun SyncMessageLines(lines: List<SyncMessageLine>, modifier: Modifier = Modifier) {
    if (lines.isEmpty()) return
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        for (line in lines) {
            Text(
                line.text,
                color = when (line.severity) {
                    SyncSeverity.SUCCESS -> Color(0xFF4ADE80)
                    SyncSeverity.WARNING -> Color(0xFFFBBF24)
                    SyncSeverity.ERROR -> Color(0xFFFF6B6B)
                    SyncSeverity.INFO -> Color(0xFF9A9AA0)
                },
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

fun syncErrorLine(error: Throwable): List<SyncMessageLine> =
    listOf(SyncMessageLine(friendlySyncError(error), SyncSeverity.ERROR))

@Composable
fun AccountSyncDialog(
    auth: SupabaseAuth,
    sync: SupabaseProjectSync,
    onDismiss: () -> Unit,
    refreshKey: Int = 0,
    onLoggedOut: () -> Unit = {},
    onSyncWarnings: () -> Unit = {},
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val lifecycle = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var session by remember { mutableStateOf(auth.currentSession()) }
    var busy by remember { mutableStateOf(false) }
    var lines by remember { mutableStateOf<List<SyncMessageLine>>(emptyList()) }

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
        if (session != null && lines.isEmpty()) {
            busy = true
            runCatching { withContext(Dispatchers.IO) { sync.syncNow() } }
                .onSuccess {
                    lines = it.lines
                    if (it.warnings > 0) onSyncWarnings()
                }
                .onFailure { lines = syncErrorLine(it); onSyncWarnings() }
            busy = false
        }
    }

    AlertDialog(
        onDismissRequest = { onDismiss() },
        title = { Text("Account Zeno") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!auth.configured()) {
                    Text(
                        "Accesso Google non configurato in questa versione.",
                        color = Color(0xFFFBBF24),
                    )
                } else if (session == null) {
                    Text("Accedi con lo stesso account Google in Zeno REC e Zeno Start.")
                } else {
                    Text("Accesso attivo${session?.email?.let { ": $it" } ?: ""}")
                                    }
                if (busy) Row { CircularProgressIndicator(); Text("  Sincronizzazione in corso…") }
                SyncMessageLines(lines)
            }
        },
        confirmButton = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (session == null && auth.configured()) {
                    TextButton(enabled = !busy && activity != null, onClick = {
                        runCatching { auth.beginGoogleOAuth(activity!!) }
                            .onFailure { lines = syncErrorLine(it) }
                    }) { Text("Continua con Google") }
                } else if (session != null) {
                    TextButton(enabled = !busy, onClick = {
                        lines = emptyList()
                        busy = true
                        scope.launch {
                            runCatching { withContext(Dispatchers.IO) { sync.syncNow() } }
                                .onSuccess {
                                    lines = it.lines
                                    if (it.warnings > 0) onSyncWarnings()
                                }
                                .onFailure { lines = syncErrorLine(it); onSyncWarnings() }
                            busy = false
                        }
                    }) { Text("Sincronizza ora") }
                    TextButton(enabled = !busy, onClick = {
                        busy = true
                        scope.launch {
                            runCatching { withContext(Dispatchers.IO) { auth.logout() } }
                                .onSuccess {
                                    session = null
                                    lines = listOf(
                                        SyncMessageLine("Account scollegato.", SyncSeverity.SUCCESS),
                                    )
                                    onLoggedOut()
                                }
                                .onFailure { lines = syncErrorLine(it) }
                            busy = false
                        }
                    }) { Text("Esci dall'account") }
                }
                TextButton(onClick = onDismiss) { Text("Chiudi") }
            }
        },
    )
}

/**
 * Mandatory Google gate. Authenticated content is not composed at all without a
 * session, so old/local projects and every app function stay hidden. Local data
 * is never deleted: after login the first sync migrates/claims it, then content opens.
 */
@Composable
fun GoogleAccountGate(
    auth: SupabaseAuth,
    sync: SupabaseProjectSync,
    appName: String,
    refreshKey: Int = 0,
    onSyncWarnings: () -> Unit = {},
    content: @Composable (
        session: SupabaseAuth.Session,
        onLoggedOut: () -> Unit,
        syncLines: List<SyncMessageLine>,
    ) -> Unit,
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val lifecycle = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var session by remember { mutableStateOf(auth.currentSession()) }
    var busy by remember { mutableStateOf(false) }
    var lines by remember { mutableStateOf<List<SyncMessageLine>>(emptyList()) }
    var syncedUserId by remember { mutableStateOf<String?>(null) }
    var syncFailed by remember { mutableStateOf(false) }
    var continueAfterFailure by remember { mutableStateOf(false) }

    fun refreshSession() { session = auth.currentSession() }
    LaunchedEffect(refreshKey) { refreshSession() }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshSession()
        }
        lifecycle.lifecycle.addObserver(observer)
        onDispose { lifecycle.lifecycle.removeObserver(observer) }
    }

    suspend fun runFirstSync(current: SupabaseAuth.Session) {
        busy = true
        syncFailed = false
        continueAfterFailure = false
        runCatching { withContext(Dispatchers.IO) { sync.syncNow() } }
            .onSuccess {
                lines = it.lines
                syncedUserId = current.userId
                if (it.warnings > 0) onSyncWarnings()
            }
            .onFailure {
                lines = syncErrorLine(it)
                syncFailed = true
                onSyncWarnings()
                refreshSession()
            }
        busy = false
    }

    LaunchedEffect(session?.userId, refreshKey) {
        val current = session ?: return@LaunchedEffect
        if (syncedUserId != current.userId) runFirstSync(current)
    }

    val current = session
    if (current == null) {
        Column(
            Modifier.fillMaxSize().padding(28.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(appName, style = MaterialTheme.typography.headlineLarge)
            Text(
                "Accedi con Google per usare $appName. Senza account non puoi aprire progetti o altre funzioni.",
                Modifier.padding(top = 14.dp, bottom = 24.dp),
            )
            if (!auth.configured()) {
                Text(
                    "Accesso Google non configurato in questa versione.",
                    color = Color(0xFFFBBF24),
                )
            } else {
                androidx.compose.material3.Button(
                    enabled = !busy && activity != null,
                    onClick = {
                        lines = emptyList()
                        runCatching { auth.beginGoogleOAuth(activity!!) }
                            .onFailure { lines = syncErrorLine(it) }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Accedi con Google") }
            }
            SyncMessageLines(lines, Modifier.padding(top = 16.dp))
        }
        return
    }

    if (busy || (syncedUserId != current.userId && !continueAfterFailure)) {
        Column(
            Modifier.fillMaxSize().padding(28.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            if (busy || !syncFailed) {
                Row { CircularProgressIndicator(); Text("  Sincronizzo i tuoi progetti…") }
            } else if (syncFailed) {
                Text(
                    "Sincronizzazione non riuscita",
                    color = Color(0xFFFF6B6B),
                    style = MaterialTheme.typography.headlineSmall,
                )
                SyncMessageLines(lines, Modifier.padding(top = 12.dp, bottom = 20.dp))
                androidx.compose.material3.Button(
                    onClick = { scope.launch { runFirstSync(current) } },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Riprova") }
                TextButton(
                    onClick = { continueAfterFailure = true },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Apri i progetti dell'account") }
                // Wrong account in this app is a real cause of "projects do
                // not sync": never trap the user here without a way out.
                TextButton(
                    onClick = {
                        scope.launch {
                            runCatching { withContext(Dispatchers.IO) { auth.logout() } }
                            session = null
                            syncedUserId = null
                            syncFailed = false
                            lines = emptyList()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Esci e usa un altro account Google") }
            }
        }
        return
    }

    content(current, {
        session = null
        syncedUserId = null
        syncFailed = false
        continueAfterFailure = false
        lines = emptyList()
    }, lines)
}
