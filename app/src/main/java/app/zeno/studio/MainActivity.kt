package app.zeno.studio

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.max
import zeno.cloud.AccountSyncDialog
import zeno.cloud.GoogleAccountGate
import zeno.cloud.SyncMessageLine
import zeno.cloud.SyncMessageLines
import zeno.cloud.syncErrorLine
import zeno.cloud.SupabaseAuth
import zeno.cloud.SupabaseProjectSync
import zeno.cloud.SyncIdentityStore
import zeno.cloud.SyncScheduling
import app.zeno.studio.cloud.RecProjectSyncPort
import app.zeno.studio.cloud.RecSyncWorker
import androidx.compose.foundation.layout.Arrangement

private val Bg = Color(0xFF000000)
private val Panel = Color(0xFF1C1C1E)
private val Blue = Color(0xFFC7CCD4) // argento ZENO
private val Red = Color(0xFFE5484D)
private val Grey = Color(0xFF9A9AA0)

class MainActivity : ComponentActivity() {
    // Import in arrivo (avvio o onNewIntent con app già aperta, es. da ZENO):
    // consumato una sola volta da StudioApp su IO.
    private val importRequest = mutableStateOf<Pair<Int, Intent>?>(null)
    private var importCounter = 0
    private lateinit var accountAuth: SupabaseAuth
    private val authRevision = mutableStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val store = ProjectStore(this)
        accountAuth = SupabaseAuth(applicationContext, "app.zeno.studio://auth-callback")
        SyncScheduling.periodic(this, RecSyncWorker::class.java, "zeno-rec-sync-periodic")
        handleOAuthCallback(intent)
        queueImport(intent)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(
                background = Bg, surface = Panel, primary = Blue,
                onBackground = Color.White,
            )) {
                Surface(Modifier.fillMaxSize(), color = Bg) {
                    StudioApp(store, importRequest, accountAuth, authRevision.value)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleOAuthCallback(intent)
        queueImport(intent)
    }

    private fun handleOAuthCallback(intent: Intent?) {
        val uri = intent?.data ?: return
        if (uri.scheme != "app.zeno.studio" || uri.host != "auth-callback") return
        Thread {
            val result = runCatching { accountAuth.finishOAuth(intent) }
            runOnUiThread {
                authRevision.value++
                result.onSuccess { session ->
                    if (session != null) {
                        SyncScheduling.now(this, RecSyncWorker::class.java, "zeno-rec-sync-now")
                        android.widget.Toast.makeText(this, "Account Zeno collegato", android.widget.Toast.LENGTH_SHORT).show()
                    }
                }.onFailure { error ->
                    android.widget.Toast.makeText(this, "Accesso non riuscito: ${error.message}", android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }.apply { isDaemon = true; name = "zeno-oauth-callback" }.start()
    }

    private fun queueImport(intent: Intent?) {
        if (intent == null) return
        if (intent.data?.scheme == "app.zeno.studio") return
        if (intent.action in listOf(Intent.ACTION_SEND,
                Intent.ACTION_SEND_MULTIPLE, Intent.ACTION_VIEW)) {
            importRequest.value = ++importCounter to Intent(intent)
            // Consumato: una rotazione/ripristino non deve reimportare.
            setIntent(Intent(Intent.ACTION_MAIN))
        }
    }
}

/**
 * Estrae uri/testo/titolo da un intent di condivisione.
 * Ogni estrazione ha un ripiego: se l'API tipizzata (API 33+) o un
 * extra falliscono su un telefono, testo e file si recuperano dagli
 * altri posti dove ZENO li mette (EXTRA_STREAM, ClipData, EXTRA_TEXT).
 * Mai un unico runCatching che, fallendo, perde tutto in silenzio.
 */
fun sharedParts(intent: Intent): Triple<List<Uri>, String?, String?> {
    val uris = mutableListOf<Uri>()
    fun add(uri: Uri?) { if (uri != null && uri !in uris) uris += uri }
    when (intent.action) {
        Intent.ACTION_SEND -> {
            val typed = if (android.os.Build.VERSION.SDK_INT >= 33) runCatching {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            }.getOrNull() else null
            add(typed ?: runCatching {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            }.getOrNull())
        }
        Intent.ACTION_SEND_MULTIPLE -> {
            val typed = if (android.os.Build.VERSION.SDK_INT >= 33) runCatching {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            }.getOrNull() else null
            val list = typed ?: runCatching {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
            }.getOrNull()
            list?.forEach { add(it) }
        }
        Intent.ACTION_VIEW -> add(intent.data)
    }
    add(intent.data)
    runCatching {
        val clip = intent.clipData
        if (clip != null) for (i in 0 until clip.itemCount) {
            add(clip.getItemAt(i).uri)
        }
    }
    // Vince la copia PIU' COMPLETA tra tutti i canali dove ZENO mette
    // il testo: mai la prima trovata se e' tronca o e' solo il titolo.
    val extraText = listOf(
        runCatching { intent.getStringExtra("app.zeno.extra.TESTO") }.getOrNull(),
        runCatching {
            intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        }.getOrNull(),
        runCatching { intent.getStringExtra(Intent.EXTRA_TEXT) }.getOrNull(),
        runCatching {
            @Suppress("DEPRECATION")
            (intent.extras?.get(Intent.EXTRA_TEXT) as? CharSequence)?.toString()
        }.getOrNull(),
    ).filter { !it.isNullOrBlank() }.maxByOrNull { it!!.length }
        // ClipData solo ripiego: un'etichetta clip non deve mai
        // vincere sul testo vero arrivato in EXTRA_TEXT.
        ?: runCatching {
            val clip = intent.clipData
            (0 until (clip?.itemCount ?: 0)).firstNotNullOfOrNull {
                clip?.getItemAt(it)?.text?.toString()?.takeIf { t -> t.isNotBlank() }
            }
        }.getOrNull()
    return Triple(uris, extraText,
        runCatching { intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT)?.toString() }
            .getOrNull())
}

@Composable
fun StudioApp(
    store: ProjectStore,
    importRequest: State<Pair<Int, Intent>?>,
    accountAuth: SupabaseAuth,
    authRevision: Int,
) {
    val context = LocalContext.current
    val cloudSync = remember { SupabaseProjectSync(context, accountAuth, RecProjectSyncPort(context, store), "rec") }
    GoogleAccountGate(
        accountAuth, cloudSync, "Zeno REC", authRevision,
        onSyncWarnings = {
            SyncScheduling.now(context, RecSyncWorker::class.java, "zeno-rec-sync-now", 120)
        },
    ) { _, onLoggedOut, syncLines ->
        StudioAuthenticatedApp(store, importRequest, accountAuth, authRevision, cloudSync, onLoggedOut, syncLines)
    }
}

@Composable
private fun StudioAuthenticatedApp(
    store: ProjectStore,
    importRequest: State<Pair<Int, Intent>?>,
    accountAuth: SupabaseAuth,
    authRevision: Int,
    cloudSync: SupabaseProjectSync,
    onLoggedOut: () -> Unit,
    initialSyncLines: List<SyncMessageLine>,
) {
    val context = LocalContext.current
    var showAccount by remember { mutableStateOf(false) }
    val engine = remember { AudioEngine(context) }
    // Scope a livello app: import/export/salvataggio take sopravvivono
    // all'uscita dall'editor, mai lavoro pesante sul main thread.
    val appScope = rememberCoroutineScope()
    var projects by remember { mutableStateOf<List<StudioProject>>(emptyList()) }
    var openProject by remember { mutableStateOf<StudioProject?>(null) }
    var message by remember { mutableStateOf("") }
    var syncLines by remember { mutableStateOf(initialSyncLines) }
    var creating by remember { mutableStateOf(false) }
    // Ogni apertura/import ricarica l'editor da zero: reimportare lo
    // stesso progetto da ZENO aggiorna testo e beat a schermo, mai
    // la copia vecchia rimasta in memoria.
    var editorSession by remember { mutableStateOf(0) }
    var lastZenoLaunch by remember { mutableStateOf(0L) }
    val importMutex = remember { Mutex() }
    // Aggiornamento automatico richiesto: NON rimuovere (la revisione
    // esterna lo aveva tolto). Controllo avvio + ogni 11 minuti.
    var updating by remember { mutableStateOf(false) }
    var updateProgress by remember { mutableStateOf(-1) }
    val updater = remember { GitHubUpdateChecker(context) }
    var update by remember { mutableStateOf<StudioUpdateInfo?>(null) }
    LaunchedEffect(Unit) {
        while (true) {
            updater.checkForUpdate(onResult = { if (it != null) update = it })
            kotlinx.coroutines.delay(11 * 60 * 1000L)
        }
    }
    androidx.compose.runtime.DisposableEffect(engine) {
        onDispose { engine.dispose() }
    }

    // Schermo spento, chiamata a tutto schermo, cambio app: il take
    // si ferma e si salva subito, mai perso in background.
    val activity = context as? ComponentActivity
    androidx.compose.runtime.DisposableEffect(activity, engine) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) {
                if (engine.recording) {
                    engine.stopRecording(); engine.pause()
                    message = "Registrazione fermata in background: take salvato"
                } else if (engine.playing) {
                    engine.pause()
                }
            }
        }
        activity?.lifecycle?.addObserver(observer)
        onDispose { activity?.lifecycle?.removeObserver(observer) }
    }

    fun refresh() {
        appScope.launch(Dispatchers.IO) {
            val list = runCatching { store.list() }.getOrElse {
                withContext(Dispatchers.Main) {
                    message = "Progetti non caricati: ${it.message}"
                }
                emptyList()
            }
            withContext(Dispatchers.Main) { projects = list }
        }
    }
    LaunchedEffect(Unit) { refresh() }
    LaunchedEffect(authRevision) { refresh() }

    // Sync triggers: before this, nothing uploaded after the login gate
    // unless the user opened Account or restarted the app, and the
    // background worker skipped (as "success") while the app was open.
    // Home mutations and returning from the editor sync in-process now;
    // edits inside the editor queue a debounced background sync.
    var syncRunning by remember { mutableStateOf(false) }
    var lastHomeSyncAt by remember { mutableStateOf(System.currentTimeMillis()) }
    fun queueSync(delaySeconds: Long = 5) {
        SyncScheduling.now(context, RecSyncWorker::class.java, "zeno-rec-sync-now", delaySeconds)
    }
    fun syncHomeNow() {
        if (syncRunning || openProject != null) return
        if (accountAuth.currentSession() == null) return
        syncRunning = true
        lastHomeSyncAt = System.currentTimeMillis()
        appScope.launch {
            val result = runCatching { withContext(Dispatchers.IO) { cloudSync.syncNow() } }
            syncRunning = false
            result.onSuccess {
                syncLines = it.lines
                // Automatic background retry: a partial sync must not wait
                // for the next manual open to finish saving.
                if (it.warnings > 0) queueSync(120)
            }.onFailure {
                syncLines = syncErrorLine(it)
                queueSync(120)
            }
            refresh()
        }
    }
    // Returning to the app (e.g. after editing in Zeno Start) pulls changes.
    val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME &&
                System.currentTimeMillis() - lastHomeSyncAt > 30_000) {
                syncHomeNow()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Progetto automatico da ZENO/condivisione: copia su IO, poi si apre.
    val pendingImport = importRequest.value
    LaunchedEffect(pendingImport?.first) {
        val intent = pendingImport?.second ?: return@LaunchedEffect
        // In coda su appScope: un secondo import non cancella il primo
        // a metà (progetto orfano) e l'ordine di apertura resta quello vero.
        appScope.launch {
            importMutex.withLock {
                val (uris, text, subject) = sharedParts(intent)
                if (uris.isEmpty() && text.isNullOrBlank()) return@withLock
                message = "Importo progetto…"
                runCatching {
                    withContext(Dispatchers.IO) {
                        val sharedSyncId = intent.getStringExtra("app.zeno.extra.SYNC_ID")
                        val sharedUserId = intent.getStringExtra("app.zeno.extra.SYNC_USER_ID")
                        val signedInUser = SupabaseAuth(context, "app.zeno.studio://auth-callback").currentSession()?.userId
                        if (!sharedSyncId.isNullOrBlank() && !sharedUserId.isNullOrBlank()) {
                            check(sharedUserId == signedInUser) {
                                "Zeno Start e Zeno REC devono usare lo stesso account prima di condividere questo progetto."
                            }
                        }
                        val linkedLocalId = if (!sharedSyncId.isNullOrBlank() && sharedUserId != null && sharedUserId == signedInUser) {
                            SyncIdentityStore(context).localIdFor(sharedUserId, sharedSyncId)
                        } else null
                        val alreadyImported = linkedLocalId?.let { store.load(it) }
                        if (alreadyImported != null) {
                            // Same project shared again from Zeno Start: the
                            // shared text/beat are newer than the local copy
                            // whenever sync has not run yet. Merge them in
                            // (voices untouched) instead of opening stale data.
                            val (shareUris, shareText, _) = sharedParts(intent)
                            if (!shareText.isNullOrBlank()) {
                                val candidateRevision = intent.getLongExtra(
                                    "app.zeno.extra.LYRICS_REVISION",
                                    intent.getLongExtra("app.zeno.extra.PROJECT_REVISION", 0L),
                                )
                                alreadyImported.lyrics = Logic.mergeLyricsByRevision(
                                    alreadyImported.lyrics, shareText,
                                    currentRevision = 0L, candidateRevision = candidateRevision,
                                )
                            }
                            val beatUri = shareUris.firstOrNull { uri ->
                                Logic.classifyImport(
                                    store.displayName(uri),
                                    uri.lastPathSegment?.substringAfterLast('/').orEmpty(),
                                    runCatching { context.contentResolver.getType(uri) }
                                        .getOrNull() ?: "",
                                ) == Logic.ImportKind.AUDIO
                            }
                            if (beatUri != null) {
                                store.copyUriTo(beatUri, store.beatFile(alreadyImported.id))
                                store.beatCacheFile(alreadyImported.id).delete()
                                alreadyImported.beatName = store.displayName(beatUri)
                            }
                            val mix = MixSettings(); store.loadMix(alreadyImported.id, mix)
                            store.save(alreadyImported, mix)
                            alreadyImported
                        } else {
                            store.importShared(uris, text, subject).also { imported ->
                                if (!sharedSyncId.isNullOrBlank() && sharedUserId != null && sharedUserId == signedInUser) {
                                    SyncIdentityStore(context).bind(sharedUserId, imported.id, sharedSyncId)
                                }
                            }
                        }
                    }
                }.onSuccess { imported ->
                    // Se stava registrando: chiude e aspetta che il take
                    // sia unito e salvato prima di aprire il nuovo
                    // progetto, così niente take persi o mescolati.
                    if (engine.recording || engine.takeSaving) {
                        engine.stopRecording()
                        withContext(Dispatchers.IO) {
                            val deadline = System.currentTimeMillis() + 30_000
                            while ((engine.recording || engine.takeSaving) &&
                                System.currentTimeMillis() < deadline) {
                                Thread.sleep(80)
                            }
                        }
                    }
                    engine.stopAll(); refresh()
                    val reloaded = withContext(Dispatchers.IO) { store.load(imported.id) }
                    // Si apre la copia col testo piu' completo tra quella
                    // importata e quella riletta da disco: mai placeholder
                    // se una delle due ha il testo vero.
                    editorSession++
                    queueSync()
                    openProject = imported.apply {
                        lyrics = Logic.mergeLyrics(
                            reloaded?.lyrics.orEmpty(), imported.lyrics)
                    }
                    message = ""
                }.onFailure { message = "Import non riuscito: ${it.message}" }
            }
        }
    }

    // Percorso principale: si sceglie DENTRO ZENO, mai dai file del telefono.
    fun chooseFromZeno() {
        val now = System.currentTimeMillis()
        if (now - lastZenoLaunch < 1500) return
        lastZenoLaunch = now
        val intent = Intent("app.zeno.action.SCEGLI_PROGETTO_PER_STUDIO").apply {
            setPackage("app.sedici.rap")
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        runCatching { context.startActivity(intent) }
            .onFailure {
                message = if (it is ActivityNotFoundException)
                    "Apri/aggiorna ZENO: serve la versione con la lista progetti per Zeno REC."
                else "Non riesco ad aprire ZENO: ${it.message}"
            }
    }

    val current = openProject
    Column(Modifier.fillMaxSize()) {
    update?.let { info ->
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
            .clip(RoundedCornerShape(14.dp)).background(Panel).padding(12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (updating) {
                    if (updateProgress in 0..100)
                        "Scarico aggiornamento… $updateProgress%"
                    else "Scarico aggiornamento…"
                } else "Aggiornamento ${info.versionName}",
                color = Color.White, modifier = Modifier.weight(1f))
            TextButton(
                enabled = !updating,
                onClick = {
                    updating = true; updateProgress = -1; message = ""
                    updater.downloadAndInstall(info,
                        onProgress = {
                            updateProgress = it
                            if (it >= 100) updating = false
                        },
                        onError = { error ->
                            updating = false; updateProgress = -1
                            message = error
                        })
                }) {
                Text("Aggiorna", color = Blue, fontWeight = FontWeight.Bold)
            }
            TextButton(onClick = { updater.snooze(info.versionName); update = null }) {
                Text("Dopo", color = Grey)
            }
        }
    }
    if (current == null) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = { showAccount = true }) {
                Text(if (accountAuth.currentSession() == null) "Account · Sync" else "Account · connesso", color = Blue)
            }
        }
        if (showAccount) AccountSyncDialog(accountAuth, cloudSync, onDismiss = { showAccount = false; refresh() }, refreshKey = authRevision, onLoggedOut = { showAccount = false; engine.stopAll(); openProject = null; projects = emptyList(); onLoggedOut() }, onSyncWarnings = { queueSync(120) })
    }
    Box(Modifier.weight(1f)) {
    if (current == null) {
        HomeScreen(
            projects = projects, message = message, syncLines = syncLines,
            versionName = runCatching { updater.currentVersion().first }
                .getOrDefault(""),
            onNew = {
                if (!creating) {
                    creating = true
                    appScope.launch(Dispatchers.IO) {
                        val result = runCatching { store.create() }
                        withContext(Dispatchers.Main) {
                            creating = false
                            result.onSuccess { p ->
                                editorSession++; refresh(); queueSync(); openProject = p
                            }.onFailure {
                                message = "Progetto non creato: " +
                                    store.friendlyIo(it)
                            }
                        }
                    }
                }
            },
            onChooseFromZeno = { chooseFromZeno() },
            onRestoreBackup = { uri ->
                appScope.launch(Dispatchers.IO) {
                    val result = runCatching { store.restoreBackup(uri) }
                    withContext(Dispatchers.Main) {
                        result.onSuccess { p ->
                            message = "Backup ripristinato ✓"
                            editorSession++; refresh(); queueSync(); openProject = p
                        }.onFailure {
                            message = "Backup non ripristinato: " +
                                store.friendlyIo(it)
                        }
                    }
                }
            },
            onCheckUpdate = {
                message = "Controllo aggiornamenti…"
                updater.checkForUpdate(force = true, onResult = { info ->
                    if (info != null) {
                        update = info; message = ""
                    } else {
                        message = "Sei già aggiornato ✓"
                    }
                }, onError = { message = it })
            },
            onDuplicate = { id ->
                appScope.launch(Dispatchers.IO) {
                    val result = runCatching { store.duplicate(id) }
                    withContext(Dispatchers.Main) {
                        if (result.isSuccess) {
                            message = "Progetto duplicato ✓"
                            refresh(); syncHomeNow()
                        } else {
                            message = "Duplicazione non riuscita: " +
                                store.friendlyIo(result.exceptionOrNull()!!)
                        }
                    }
                }
            },
            onOpen = { id ->
                editorSession++
                openProject = projects.firstOrNull { it.id == id }
            },
            onRename = { id, newTitle ->
                appScope.launch(Dispatchers.IO) {
                    val result = runCatching {
                        val full = store.load(id)
                            ?: throw IllegalStateException("Progetto non trovato")
                        full.title = newTitle.trim().take(60)
                            .ifBlank { full.title }
                        val mix = MixSettings(); store.loadMix(id, mix)
                        store.save(full, mix)
                    }
                    withContext(Dispatchers.Main) {
                        message = if (result.isSuccess) "Rinominato ✓"
                            else "Rinomina non riuscita: " +
                                store.friendlyIo(result.exceptionOrNull()!!)
                        refresh(); if (result.isSuccess) syncHomeNow()
                    }
                }
            },
            onDelete = { id ->
                // La lista si aggiorna a eliminazione finita, non prima.
                store.delete(id) {
                    appScope.launch(Dispatchers.Main) {
                        message = "Progetto eliminato ✓"; refresh(); syncHomeNow()
                    }
                }
            },
        )
    } else {
        Column(Modifier.fillMaxSize()) {
            SyncMessageLines(
                syncLines,
                Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            )
            if (message.isNotBlank()) {
                // Anche dentro l'editor: un import fallito da ZENO si vede.
                Text(message,
                    color = when {
                        message.startsWith("Importo") -> Grey
                        message.contains("✓") -> Color(0xFF4ADE80)
                        else -> Red
                    },
                    fontSize = 13.sp,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
            }
            Box(Modifier.weight(1f)) {
                key(current.id, editorSession) {
                    EditorScreen(store, engine, current, appScope, onBack = {
                        engine.stopAll()
                        engine.activeProjectId = null
                        refresh(); openProject = null; syncHomeNow()
                    }, onProjectChanged = { queueSync(30) })
                }
            }
        }
    }
    }
    }
}

@Composable
fun HomeScreen(
    projects: List<StudioProject>, message: String,
    syncLines: List<SyncMessageLine> = emptyList(),
    versionName: String = "",
    onNew: () -> Unit, onChooseFromZeno: () -> Unit,
    onRestoreBackup: (Uri) -> Unit = {},
    onCheckUpdate: () -> Unit = {},
    onOpen: (String) -> Unit, onDelete: (String) -> Unit,
    onDuplicate: (String) -> Unit = {},
    onRename: (String, String) -> Unit = { _, _ -> },
) {
    var renameTarget by remember { mutableStateOf<StudioProject?>(null) }
    val backupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onRestoreBackup(uri)
    }
    val recentProject = projects.maxByOrNull { it.updatedAt }
    val otherProjects = projects.filter { it.id != recentProject?.id }
    // One scroll for the whole home: header/actions/messages must never
    // squeeze "Altri progetti" below the screen or leave it unreachable.
    LazyColumn(
        Modifier.fillMaxSize().navigationBarsPadding(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 32.dp),
    ) {
      item(key = "home-header-actions") {
        Column {
        Spacer(Modifier.height(24.dp))
        Text("Zeno REC", color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold)
        Text("Registra sul beat. Audio e progetti si sincronizzano con il tuo account Zeno.",
            color = Grey, fontSize = 15.sp)
        if (recentProject != null) {
            Spacer(Modifier.height(18.dp))
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                    .background(Panel).clickable { onOpen(recentProject.id) }
                    .padding(16.dp)
            ) {
                Text("PROGETTO RECENTE", color = Grey, fontSize = 11.sp,
                    fontWeight = FontWeight.Bold)
                Text(recentProject.title, color = Color.White, fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold, maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp))
                Text(recentProject.beatName.ifBlank { "Nessun beat" } +
                    if (recentProject.hasLyrics) " · testo ✓" else " · senza testo",
                    color = Grey, fontSize = 13.sp, maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
                Text("Continua ›", color = Blue, fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = 8.dp))
            }
        }
        Spacer(Modifier.height(20.dp))
        Button(onClick = onChooseFromZeno, Modifier.fillMaxWidth().height(54.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Blue, contentColor = Color.Black)) {
            Text("Scegli progetto da ZENO", fontSize = 16.sp)
        }
        Spacer(Modifier.height(10.dp))
        OutlinedButton(onClick = onNew, Modifier.fillMaxWidth().height(54.dp)) {
            Text("Nuovo progetto", color = Color.White, fontSize = 16.sp)
        }
        Spacer(Modifier.height(10.dp))
        OutlinedButton(
            onClick = {
                runCatching {
                    backupLauncher.launch(arrayOf("application/zip"))
                }
            },
            Modifier.fillMaxWidth().height(54.dp)) {
            Text("Ripristina backup progetto", color = Color.White, fontSize = 16.sp)
        }
        Text(
            "Si apre la lista progetti dentro ZENO: scegli lì e torni qui " +
                "con testo e beat automatici.",
            color = Grey, fontSize = 13.sp, modifier = Modifier.padding(top = 12.dp),
        )
        // Sync outcome: green success / amber warning / red error, line by
        // line. The old single-Text heuristic coloured "Fatto: ..." red.
        SyncMessageLines(syncLines, Modifier.padding(top = 10.dp))
        if (message.isNotBlank()) {
            Text(message, color = when {
                    message.startsWith("Importo") || message.startsWith("Controllo") -> Grey
                    message.contains("✓") || message.startsWith("Fatto") ||
                        message.startsWith("Sei già aggiornato") -> Color(0xFF4ADE80)
                    message.startsWith("Riprova") -> Color(0xFFFBBF24)
                    else -> Red
                },
                modifier = Modifier.padding(top = 10.dp))
        }
        Spacer(Modifier.height(18.dp))
        Text(if (recentProject == null) "I tuoi progetti" else "Altri progetti",
            color = Color.White, fontSize = 18.sp,
            fontWeight = FontWeight.SemiBold)
        if (projects.isEmpty()) {
            Text("Nessun progetto: scegli da ZENO o creane uno nuovo.",
                color = Grey, fontSize = 14.sp,
                modifier = Modifier.padding(top = 10.dp))
        } else if (otherProjects.isEmpty()) {
            Text("Il progetto recente è qui sopra, pronto da continuare.",
                color = Grey, fontSize = 14.sp,
                modifier = Modifier.padding(top = 10.dp))
        }
        }
      }
      items(otherProjects, key = { it.id }) { p ->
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
                        Text(p.beatName.ifBlank { "Nessun beat" } +
                            if (p.hasLyrics) " · testo ✓" else " · senza testo",
                            color = Grey, fontSize = 13.sp, maxLines = 1,
                            overflow = TextOverflow.Ellipsis)
                    }
                    TextButton(onClick = { onDuplicate(p.id) }) {
                        Text("⧉", color = Grey, fontSize = 17.sp)
                    }
                    TextButton(onClick = { renameTarget = p }) {
                        Text("✎", color = Grey, fontSize = 17.sp)
                    }
                    if (confirmDelete) {
                        TextButton(onClick = { confirmDelete = false }) {
                            Text("Annulla", color = Grey)
                        }
                        TextButton(onClick = { onDelete(p.id) }) {
                            Text("Elimina", color = Red)
                        }
                    } else {
                        TextButton(onClick = { confirmDelete = true }) {
                            Text("✕", color = Grey, fontSize = 16.sp)
                        }
                    }
                }
      }
      item(key = "home-footer") {
        Row(Modifier.fillMaxWidth().padding(top = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(if (versionName.isNotBlank()) "Versione $versionName"
                else "Progetti salvati solo su questo dispositivo",
                color = Grey, fontSize = 12.sp, modifier = Modifier.weight(1f))
            TextButton(onClick = onCheckUpdate) {
                Text("Controlla aggiornamenti", color = Blue, fontSize = 13.sp)
            }
        }
      }
    }
    renameTarget?.let { target ->
        var draft by remember(target.id) { mutableStateOf(target.title) }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { renameTarget = null },
            containerColor = Panel,
            title = { Text("Rinomina progetto", color = Color.White) },
            text = {
                androidx.compose.material3.OutlinedTextField(
                    value = draft, onValueChange = { draft = it },
                    singleLine = true,
                    colors = androidx.compose.material3
                        .OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                        ))
            },
            confirmButton = {
                TextButton(onClick = {
                    onRename(target.id, draft); renameTarget = null
                }) { Text("Fatto", color = Blue, fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) {
                    Text("Annulla", color = Grey)
                }
            },
        )
    }
}

fun fmtMs(ms: Long): String {
    val s = max(0L, ms) / 1000
    return "%d:%02d".format(s / 60, s % 60)
}
