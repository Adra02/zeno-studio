package app.zeno.studio

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import java.io.File
import kotlin.math.max

private val Bg = Color(0xFF000000)
private val Panel = Color(0xFF1C1C1E)
private val Panel2 = Color(0xFF2C2C2E)
private val Blue = Color(0xFF2E7CF6)
private val Red = Color(0xFFE5484D)
private val Grey = Color(0xFF9A9AA0)
private val Lime = Color(0xFFB7F04A)

val LAYER_NAMES = listOf("Voce 1 · Lead", "Voce 2 · Doppia", "Voce 3 · Sporche", "Voce 4 · Armonia")

class MainActivity : ComponentActivity() {
    private var initialProjectId: String? = null
    private var importError: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val store = ProjectStore(this)
        runCatching { handleImportIntent(store, intent) }
            .onFailure { importError = "Import non riuscito: ${it.message}" }
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(
                background = Bg, surface = Panel, primary = Blue, onBackground = Color.White,
            )) {
                Surface(Modifier.fillMaxSize(), color = Bg) {
                    StudioApp(store, initialProjectId, importError)
                }
            }
        }
    }

    private fun handleImportIntent(store: ProjectStore, intent: Intent?) {
        if (intent == null) return
        val uris = mutableListOf<Uri>()
        when (intent.action) {
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                (intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))?.let { uris += it }
                intent.getStringExtra(Intent.EXTRA_TEXT)?.let { text ->
                    if (text.isNotBlank()) {
                        val p = store.create(text.lines().first().take(60))
                        p.lyrics = text; store.save(p, FxParams())
                        initialProjectId = p.id; return
                    }
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris += it }
            }
            Intent.ACTION_VIEW -> intent.data?.let { uris += it }
            else -> return
        }
        if (uris.isEmpty()) return
        val zip = uris.firstOrNull {
            store.displayName(it).lowercase().endsWith(".zip") ||
                (contentResolver.getType(it) ?: "").contains("zip")
        }
        if (zip != null) { initialProjectId = store.importZip(zip).id; return }
        val p = store.create("Importato")
        for (uri in uris) {
            val name = store.displayName(uri)
            val type = contentResolver.getType(uri) ?: ""
            when {
                name.lowercase().endsWith(".txt") || type.startsWith("text/") -> {
                    p.lyrics = store.readTextUri(uri)
                    p.title = p.lyrics.lines().firstOrNull { it.isNotBlank() }?.trim()?.take(60) ?: p.title
                }
                store.isAudioName(name) || type.startsWith("audio/") -> {
                    store.copyUriTo(uri, store.beatFile(p.id)); p.beatName = name
                }
            }
        }
        store.save(p, FxParams())
        initialProjectId = p.id
    }
}

@Composable
fun StudioApp(store: ProjectStore, initialProjectId: String?, importError: String) {
    val context = LocalContext.current
    val engine = remember { AudioEngine(context) }
    var projects by remember { mutableStateOf(store.list()) }
    var openId by remember { mutableStateOf(initialProjectId) }
    var message by remember { mutableStateOf(importError) }
    val scope = rememberCoroutineScope()

    fun refresh() { projects = store.list() }

    val zipLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            message = "Importo progetto…"
            runCatching { withContext(Dispatchers.IO) { store.importZip(uri) } }
                .onSuccess { refresh(); openId = it.id; message = "" }
                .onFailure { message = "Import non riuscito: ${it.message}" }
        }
    }

    val current = openId?.let { id -> projects.firstOrNull { it.id == id } ?: store.load(id) }
    if (current == null) {
        HomeScreen(
            projects = projects, message = message,
            onNew = { val p = store.create(); refresh(); openId = p.id },
            onImportZip = { zipLauncher.launch(arrayOf("application/zip", "application/octet-stream")) },
            onOpen = { openId = it },
            onDelete = { store.delete(it); refresh() },
        )
    } else {
        EditorScreen(store, engine, current, onBack = {
            engine.stopAll(); refresh(); openId = null
        })
    }
}

@Composable
fun HomeScreen(
    projects: List<StudioProject>, message: String,
    onNew: () -> Unit, onImportZip: () -> Unit,
    onOpen: (String) -> Unit, onDelete: (String) -> Unit,
) {
    Column(Modifier.fillMaxSize().padding(20.dp)) {
        Spacer(Modifier.height(24.dp))
        Text("Studio", color = Color.White, fontSize = 34.sp, fontWeight = FontWeight.Bold)
        Text("Registra sul beat. Tutto manuale.", color = Grey, fontSize = 15.sp)
        Spacer(Modifier.height(20.dp))
        Button(onClick = onImportZip, Modifier.fillMaxWidth().height(54.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Blue)) {
            Text("Importa progetto ZENO (zip testo + beat)", fontSize = 16.sp)
        }
        Spacer(Modifier.height(10.dp))
        OutlinedButton(onClick = onNew, Modifier.fillMaxWidth().height(54.dp)) {
            Text("Nuovo progetto", color = Color.White, fontSize = 16.sp)
        }
        Text(
            "ZENO tiene i progetti privati: Android non lascia leggerli da un'altra app. " +
                "Importa lo zip, oppure dentro il progetto metti testo e beat separati.",
            color = Grey, fontSize = 13.sp, modifier = Modifier.padding(top = 12.dp),
        )
        if (message.isNotBlank()) Text(message, color = Red, modifier = Modifier.padding(top = 10.dp))
        Spacer(Modifier.height(18.dp))
        Text("I tuoi progetti", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
        LazyColumn(Modifier.weight(1f)) {
            items(projects, key = { it.id }) { p ->
                var confirmDelete by remember(p.id) { mutableStateOf(false) }
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 6.dp)
                        .clip(RoundedCornerShape(14.dp)).background(Panel)
                        .clickable { onOpen(p.id) }.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(p.title, color = Color.White, fontSize = 17.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            listOfNotNull(
                                p.beatName.takeIf { it.isNotBlank() },
                                p.lyrics.lines().drop(1).firstOrNull { it.isNotBlank() },
                            ).joinToString(" · ").ifBlank { "Vuoto" },
                            color = Grey, fontSize = 13.sp, maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (confirmDelete) {
                        TextButton(onClick = { onDelete(p.id) }) { Text("Elimina", color = Red) }
                    } else {
                        TextButton(onClick = { confirmDelete = true }) { Text("✕", color = Grey) }
                    }
                }
            }
        }
    }
}

fun fmtMs(ms: Long): String {
    val s = max(0L, ms) / 1000
    return "%d:%02d".format(s / 60, s % 60)
}
