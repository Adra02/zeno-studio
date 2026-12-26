package app.zeno.studio

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt

private val Bg = Color(0xFF000000)
private val Panel = Color(0xFF1C1C1E)
private val Panel2 = Color(0xFF2C2C2E)
private val Blue = Color(0xFFC7CCD4) // argento ZENO
private val Red = Color(0xFFE5484D)
private val Grey = Color(0xFF9A9AA0)
private val Lime = Color(0xFFB7F04A)

// Voci numerate, fino al massimo previsto dal progetto.

/**
 * Editor semplice tipo Voloco nel posizionamento: barra Lyrics/Wave in
 * alto, lane al centro, record rosso tondo in basso. Niente cerchi
 * effetti: solo layer, volumi, mute, solo, monitor pulito.
 * Lavoro pesante sempre su IO/Default via [appScope] (sopravvive
 * all'uscita dalla schermata: un take non si perde andando indietro).
 */
@Composable
fun EditorScreen(
    store: ProjectStore, engine: AudioEngine, project: StudioProject,
    appScope: CoroutineScope, onBack: () -> Unit,
) {
    val context = LocalContext.current
    var title by remember(project.id) { mutableStateOf(project.title) }
    var lyrics by remember(project.id) { mutableStateOf(project.lyrics) }
    var beatName by remember(project.id) { mutableStateOf(project.beatName) }
    var tab by remember(project.id) { mutableIntStateOf(0) } // apre sul Testo: si vede subito
    var lastPunchMs by remember { mutableLongStateOf(-1L) }
    var selectedLayer by remember { mutableIntStateOf(0) }
    var voiceCount by remember { mutableIntStateOf(Logic.DEFAULT_VOICES) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf("Carico…") }
    var loaded by remember { mutableStateOf(false) }
    var tick by remember { mutableLongStateOf(0L) }
    var dataTick by remember { mutableIntStateOf(0) }
    var hasUndo by remember { mutableStateOf(false) }
    var hasRedo by remember { mutableStateOf(false) }
    var showExport by remember { mutableStateOf(false) }
    var showCopyAllConfirm by remember { mutableStateOf(false) }
    var showBeatInfoEdit by remember { mutableStateOf(false) }
    var beatBpm by remember { mutableIntStateOf(0) }
    var beatKey by remember { mutableStateOf("") }
    var exportName by remember { mutableStateOf("") }
    var analyzingBeat by remember { mutableStateOf(false) }
    var showTitleEdit by remember { mutableStateOf(false) }
    var exportTemp by remember { mutableStateOf<File?>(null) }
    var exportProgress by remember { mutableFloatStateOf(-1f) }
    var pendingBack by remember { mutableStateOf(false) }
    var beatError by remember { mutableStateOf("") }
    var leaving by remember { mutableStateOf(false) }
    // Specchi UI delle impostazioni mix (engine.mix è la fonte audio)
    var beatVol by remember { mutableFloatStateOf(100f) }
    var layerVol by remember { mutableFloatStateOf(100f) }
    var monitorVol by remember { mutableFloatStateOf(100f) }
    var monitorOn by remember { mutableStateOf(true) }
    var countIn by remember { mutableStateOf(true) }
    var saveJob by remember { mutableStateOf<Job?>(null) }
    var savingTake by remember { mutableStateOf(false) }
    var exportRunning by remember { mutableStateOf(false) }
    var pendingRecordAfterPermission by remember { mutableStateOf(false) }
    // Pezzo toccato sulla timeline da eliminare (solo quello).
    var pendingDeleteSegment by remember {
        mutableStateOf<Triple<Int, Long, Long>?>(null)
    }
    // Tagli espliciti persistenti: i campioni non vengono alterati per
    // rappresentare clip diverse. Undo/redo li salva insieme al take.
    var layerCuts by remember(project.id) {
        mutableStateOf(List(Logic.LAYERS) { emptyList<Long>() })
    }
    var pendingSegmentFrame by remember { mutableLongStateOf(-1L) }
    // Zoom timeline: finestra visibile (inizio + ampiezza in frazioni
    // della traccia). Pulsanti e pinch; segmenti al punto esatto.
    var zoom by remember { mutableFloatStateOf(1f) }
    var windowStart by remember { mutableFloatStateOf(0f) }
    var lyricsExpanded by remember { mutableStateOf(false) }
    var volumesOpen by remember { mutableStateOf(false) } // chiuso: spazio alle voci
    var expandedLayer by remember { mutableIntStateOf(-1) }
    // Feedback record immediato al dito: la UI cambia subito, motore
    // e salvataggio seguono in background senza attesa percepita.
    var recordUiOverride by remember { mutableStateOf<Boolean?>(null) }
    var recordCancelRequested by remember { mutableStateOf(false) }
    val takeSaveMutex = remember { Mutex() }
    var alive by remember { mutableStateOf(true) }

    fun syncProject() {
        project.title = title; project.lyrics = lyrics; project.beatName = beatName
    }
    fun autosave() {
        if (!loaded) return // mai salvare sopra un progetto non ancora caricato
        syncProject()
        // Snapshot subito: tra 500 ms l'editor potrebbe essere un altro
        // progetto, il mix salvato deve restare quello di questo.
        val mixSnapshot = MixSettings().apply { copyFrom(engine.mix) }
        val projectSnapshot = StudioProject(
            project.id, project.title, project.lyrics, project.beatName)
        saveJob?.cancel()
        saveJob = appScope.launch {
            delay(500)
            store.saveAsync(projectSnapshot, mixSnapshot) { ok, error ->
                if (!ok && alive) appScope.launch(Dispatchers.Main) {
                    message = "Salvataggio non riuscito: $error"
                }
            }
        }
    }
    fun saveNowAsync() {
        if (!loaded) return
        saveJob?.cancel(); syncProject()
        store.saveAsync(project, engine.mix) { ok, error ->
            if (!ok && alive) appScope.launch(Dispatchers.Main) {
                message = "Salvataggio non riuscito: $error"
            }
        }
    }
    fun analyzeBeat(force: Boolean = false) {
        val beat = engine.beat ?: return
        if (analyzingBeat || (!force && beatBpm > 0 && beatKey.isNotBlank())) return
        analyzingBeat = true
        appScope.launch(Dispatchers.Default) {
            val result = runCatching { Logic.analyzeBeat(beat.samples) }
            withContext(Dispatchers.Main) {
                analyzingBeat = false
                if (engine.activeProjectId != project.id) return@withContext
                result.onSuccess { info ->
                    if (info.bpm > 0) beatBpm = info.bpm
                    if (info.key.isNotBlank()) beatKey = info.key
                    engine.mix.beatBpm = beatBpm
                    engine.mix.beatKey = beatKey
                    autosave()
                    if (force) message =
                        if (beatBpm > 0) "Beat: $beatBpm BPM · $beatKey ✓"
                        else "BPM/tonalità non riconosciuti: correggili a mano"
                }.onFailure {
                    if (force) message = "Analisi beat non riuscita: ${it.message}"
                }
            }
        }
    }
    // Indietro vero: prima il salvataggio finisce (stessa coda degli
    // autosave), poi si esce. Se fallisce resti qui con l'errore chiaro.
    fun finishBack() {
        if (leaving) return
        leaving = true; busy = "Salvo…"
        saveJob?.cancel(); syncProject()
        val snapshot = StudioProject(
            project.id, project.title, project.lyrics, project.beatName)
        val mixSnapshot = MixSettings().apply { copyFrom(engine.mix) }
        store.saveAsync(snapshot, mixSnapshot) { ok, error ->
            appScope.launch(Dispatchers.Main) {
                if (ok) {
                    onBack()
                } else {
                    leaving = false; busy = ""
                    message = "Non esco: salvataggio non riuscito: $error"
                }
            }
        }
    }
    fun requestBack() {
        if (leaving) return
        if (!loaded && !engine.recording) {
            // Uscita durante il caricamento: niente salvataggio, il testo
            // su disco resta intatto.
            engine.pause(); onBack()
        } else if (engine.recording) {
            // Prima chiude e salva il take, poi esce: niente take persi.
            pendingBack = true
            busy = "Salvo il take…"
            engine.stopRecording()
        } else {
            engine.pause(); finishBack()
        }
    }
    BackHandler { requestBack() }

    // Caricamento progetto tutto su IO: testo, mix, layer, beat decodificato.
    LaunchedEffect(project.id) {
        busy = "Carico…"; loaded = false
        engine.activeProjectId = project.id
        var loadedCuts = List(Logic.LAYERS) { emptyList<Long>() }
        val error = withContext(Dispatchers.IO) {
            var err = ""
            var recovered = false
            val full = runCatching { store.load(project.id) }.getOrNull()
            if (full == null) {
                err = "Progetto non trovato"
            } else {
                // Testo subito: mai aspettare decodifica beat/layer.
                if (engine.activeProjectId == project.id) {
                    withContext(Dispatchers.Main) {
                        title = full.title
                        if (full.lyrics.isNotBlank() || lyrics.isBlank()) lyrics = full.lyrics
                        beatName = full.beatName
                    }
                }
                // Tutto in locale prima: se nel frattempo si apre un altro
                // progetto, questo caricamento non deve toccare il motore.
                val mixLocal = MixSettings()
                store.loadMix(project.id, mixLocal)
                // Beat PRIMA di tutto (cache PCM): play/record immediati
                // appena apri il progetto, layer dopo.
                var beatLocal: BeatPcm? = null
                val bf0 = store.beatFile(project.id)
                if (bf0.isFile && bf0.length() > 0) {
                    runCatching {
                        beatLocal = BeatDecoder.decodeCached(
                            bf0, full.beatName, store.beatCacheFile(project.id))
                    }.onFailure { err = "Beat non leggibile: ${it.message}" }
                    if (engine.activeProjectId == project.id && beatLocal != null) {
                        engine.beat = beatLocal
                        engine.warmUp()
                    }
                }
                val layersLocal = arrayOfNulls<ShortArray>(Logic.LAYERS)
                val peaksLocal = arrayOfNulls<List<Float>>(Logic.LAYERS)
                val cutsLocal = Array(Logic.LAYERS) { emptyList<Long>() }
                for (i in 0 until Logic.LAYERS) {
                    cutsLocal[i] = store.readCuts(project.id, i)
                    val f = store.layerFile(project.id, i)
                    var data = if (f.isFile) runCatching { Wav.readMono(f) }
                        .getOrDefault(ShortArray(0)).takeIf { it.isNotEmpty() }
                        else null
                    if (f.isFile && f.length() > 44 && data == null) {
                        err = "${Logic.voiceName(i)} non leggibile: " +
                            "file voce rovinato"
                    }
                    // Take recuperato: l'app era morta registrando
                    // (chiamata/crash), il checkpoint torna al suo punto.
                    val checkpoint = runCatching {
                        store.readCheckpoint(project.id, i)
                    }.getOrNull()
                    if (checkpoint != null) {
                        val merged = Logic.mergeTake(
                            data, checkpoint.first, checkpoint.second)
                        runCatching {
                            Wav.writeMono(f, merged)
                            store.clearCheckpoint(project.id, i)
                            data = merged; recovered = true
                        }.onFailure {
                            err = "Take recuperato non salvato: ${it.message}"
                        }
                    }
                    layersLocal[i] = data
                    peaksLocal[i] = data?.let {
                        Logic.peaksOverTotal(it, 120, maxOf(
                            beatLocal?.frames?.toLong() ?: 0L, it.size.toLong()))
                    }
                }
                if (engine.activeProjectId == project.id) {
                    engine.mix.copyFrom(mixLocal)
                    engine.beat = beatLocal
                    for (i in 0 until Logic.LAYERS) {
                        engine.layers[i] = layersLocal[i]
                        engine.layerPeaks[i] = peaksLocal[i]
                    }
                    loadedCuts = cutsLocal.toList()
                    engine.seekMs(0)
                    withContext(Dispatchers.Main) {
                        title = full.title
                        if (full.lyrics.isNotBlank() || lyrics.isBlank()) lyrics = full.lyrics
                        beatName = full.beatName
                    }
                }
            }
            if (recovered && err.isBlank()) {
                err = "Take recuperato dopo la chiusura ✓ È al suo punto"
            }
            err
        }
        if (engine.activeProjectId != project.id) return@LaunchedEffect
        if (error == "Progetto non trovato") {
            message = error; busy = ""; return@LaunchedEffect
        }
        layerCuts = loadedCuts
        voiceCount = engine.mix.voiceCount
        selectedLayer = engine.mix.selectedLayer.coerceIn(0, voiceCount - 1)
        beatVol = engine.mix.beatVol
        layerVol = engine.mix.layerVol[selectedLayer]
        monitorVol = engine.mix.monitorVol
        monitorOn = engine.mix.monitorOn
        countIn = engine.mix.countIn
        beatBpm = engine.mix.beatBpm
        beatKey = engine.mix.beatKey
        exportName = engine.mix.exportName
        hasUndo = withContext(Dispatchers.IO) { store.hasUndo(project.id, selectedLayer) }
        hasRedo = withContext(Dispatchers.IO) { store.hasRedo(project.id, selectedLayer) }
        beatError = if (error.startsWith("Beat non leggibile")) error else ""
        if (error.isNotBlank()) message = error
        dataTick++; loaded = true; busy = ""
        // Testo in memoria ma non (ancora) su disco: si risalva subito,
        // cosi' alla riapertura non ricompare il placeholder vuoto.
        if (lyrics.isNotBlank()) saveNowAsync()
        if (engine.beat != null) analyzeBeat()
    }

    val activity = context as? android.app.Activity
    LaunchedEffect(engine.recording, engine.playing, tick) {
        if (engine.recording || engine.playing) {
            activity?.window?.addFlags(
                android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activity?.window?.clearFlags(
                android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            activity?.window?.clearFlags(
                android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // Tick UI solo mentre suona/registra: da fermo zero ricomposizioni.
    LaunchedEffect(engine.playing, engine.recording) {
        while (engine.playing || engine.recording) {
            tick = System.currentTimeMillis()
            delay(120)
        }
        tick = System.currentTimeMillis()
    }

    DisposableEffect(project.id) {
        alive = true
        engine.onRecordingStopped = { layer, start, samples ->
            // Pezzo catturato ORA: un nuovo record non deve cambiare
            // dove va a finire questo take mentre si salva su IO.
            savingTake = true
            appScope.launch(Dispatchers.IO) { takeSaveMutex.withLock {
                var failure: String? = null
                var silentTake = false
                var cancelled = false
                var takeSaved = false
                try {
                    if (samples.isEmpty()) {
                        if (engine.lastError.isBlank()) {
                            // Fermato durante il conto: annullato da te,
                            // non un errore microfono.
                            cancelled = true
                        } else {
                            failure = engine.lastError
                        }
                    } else if (layer !in 0 until Logic.LAYERS) {
                        failure = "Voce non valida: take non salvato"
                    } else if (Logic.takePeak(samples) == 0) {
                        // Silenzio totale: NON sovrascrivere la voce
                        // buona che c'era sotto il punch-in.
                        silentTake = true
                    } else {
                        // Base dal file se il motore è già passato a un
                        // altro progetto: il take va nel suo progetto vero.
                        val stillActive = engine.activeProjectId == project.id
                        val base = if (stillActive) engine.layers[layer]
                            else runCatching {
                                Wav.readMono(store.layerFile(project.id, layer))
                            }.getOrDefault(ShortArray(0)).takeIf { it.isNotEmpty() }
                        // L'annulla è secondario: un suo errore non deve
                        // mai impedire il salvataggio del take vero.
                        store.stashUndo(project.id, layer, base)
                        val merged = Logic.mergeTake(base, start, samples)
                        val layerFile = store.layerFile(project.id, layer)
                        Wav.writeMono(layerFile, merged)
                        // Verifica leggera: lunghezza file esatta, niente
                        // rilettura intera del layer a ogni take.
                        check(layerFile.length() == 44L + merged.size * 2L) {
                            "file voce incompleto"
                        }
                        takeSaved = true
                        if (engine.activeProjectId == project.id) {
                            engine.layers[layer] = merged
                            engine.layerPeaks[layer] = engine.layerPeaksFor(layer)
                        }
                    }
                } catch (e: Exception) {
                    failure = e.message
                }
                // Checkpoint consumato in ogni esito: mai resurrezioni.
                store.clearCheckpointAsync(project.id, layer)
                withContext(Dispatchers.Main) {
                    savingTake = engine.pendingTakeSaves > 1
                    if (engine.pendingTakeSaves > 0) engine.pendingTakeSaves--
                    if (failure != null) {
                        message = "Take non salvato: $failure"
                    } else if (cancelled) {
                        message = "Registrazione annullata"
                    } else if (silentTake) {
                        message = "Microfono silenzioso: take scartato, " +
                            "la voce di prima è intatta. Controlla permesso " +
                            "e che le cuffie non rubino il microfono"
                    } else if (takeSaved) {
                        message = engine.lastError.ifBlank {
                            "Take salvato ✓ Muovi la timeline e continua da dove vuoi"
                        }
                    }
                    if (layer == selectedLayer && takeSaved) {
                        hasUndo = true
                        hasRedo = false
                    }
                    dataTick++; tick = System.currentTimeMillis()
                    if (busy == "Salvo il take…") busy = ""
                    if (pendingBack) {
                        pendingBack = false; finishBack()
                    }
                }
            } }
        }
        engine.onCheckpoint = { layer, start, samples ->
            store.checkpointAsync(project.id, layer, start, samples)
        }
        engine.onError = { error ->
            appScope.launch(Dispatchers.Main) {
                if (alive) message = error
            }
        }
        engine.onPlaybackEnded = { tick = System.currentTimeMillis() }
        onDispose {
            alive = false
            // La callback resta finché un take è in chiusura (appScope la
            // completa comunque); si stacca solo da fermo.
            if (!engine.recording && !engine.takeSaving) {
                engine.onRecordingStopped = null
                engine.onCheckpoint = null
            }
            engine.onPlaybackEnded = null
            engine.onError = null
        }
    }

    val beatLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) appScope.launch {
            busy = "Importo beat…"
            runCatching {
                withContext(Dispatchers.IO) {
                    val name = store.displayName(uri)
                    // Decodifica su temporaneo: se il file è rovinato il
                    // beat vecchio resta intatto, niente progetto rotto.
                    val tmpBeat = File(store.dir(project.id),
                        "beat-import." + System.nanoTime() + ".bin")
                    try {
                        store.copyUriTo(uri, tmpBeat)
                        val decoded = BeatDecoder.decode(tmpBeat, name)
                        val dest = store.beatFile(project.id)
                        if (!tmpBeat.renameTo(dest)) {
                            tmpBeat.copyTo(dest, overwrite = true); tmpBeat.delete()
                        }
                        store.beatCacheFile(project.id).delete()
                        if (engine.activeProjectId == project.id) {
                            engine.beat = decoded
                            // Nuova durata totale: i pezzi voce restano
                            // al loro punto, waveform ricalcolata.
                            engine.refreshAllLayerPeaks()
                        }
                    } finally {
                        tmpBeat.delete()
                    }
                    name
                }
            }.onSuccess { name ->
                if (alive && engine.activeProjectId == project.id) {
                    beatName = name; beatError = ""; dataTick++
                    beatBpm = 0; beatKey = ""
                    engine.mix.beatBpm = 0; engine.mix.beatKey = ""
                    message = "Beat pronto ✓ Calcolo BPM e tonalità…"
                    autosave(); analyzeBeat(force = true)
                }
            }.onFailure {
                if (alive) message = "Beat non importato: ${it.message}"
            }
            busy = ""
        }
    }
    val textLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) appScope.launch {
            runCatching { withContext(Dispatchers.IO) { store.readTextUri(uri) } }
                .onSuccess {
                    if (it.isBlank()) {
                        if (alive) message =
                            "Testo vuoto: non importato, quello di prima resta"
                    } else if (alive && engine.activeProjectId == project.id) {
                        lyrics = it
                        if (title == "Nuova traccia" || title == "Importato") {
                            title = Logic.deriveTitle(it) ?: title
                        }
                        autosave(); message = ""
                    }
                }
                .onFailure {
                    if (alive) message = "Testo non importato: ${it.message}"
                }
        }
    }
    val exportWavLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("audio/wav")) { uri ->
        copyExportTo(context, appScope, uri, exportTemp,
            onDone = { message = it })
    }
    val exportMp3Launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("audio/mpeg")) { uri ->
        copyExportTo(context, appScope, uri, exportTemp,
            onDone = { message = it })
    }
    val backupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) appScope.launch {
            busy = "Creo backup…"
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    syncProject()
                    store.save(project, engine.mix)
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        store.writeBackup(project.id, out)
                    } ?: throw IllegalStateException("Destinazione non scrivibile")
                }
            }
            busy = ""
            message = if (result.isSuccess)
                "Backup progetto salvato ✓ Testo, beat e voci dentro"
            else "Backup non riuscito: ${result.exceptionOrNull()?.message}"
        }
    }
    val flStudioLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) appScope.launch {
            busy = "Creo ZIP per FL Studio…"
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    syncProject()
                    store.save(project, engine.mix)
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        engine.exportFlStudioZip(out, title, lyrics, beatName,
                            beatBpm, beatKey, voiceCount)
                    } ?: throw IllegalStateException("Destinazione non scrivibile")
                }
            }
            busy = ""
            message = if (result.isSuccess)
                "Progetto FL Studio salvato ✓ Beat, voci, testo, BPM e tonalità dentro"
            else "Export FL Studio non riuscito: ${result.exceptionOrNull()?.message}"
        }
    }
    fun export(mp3: Boolean, voiceOnly: Boolean, share: Boolean = false) {
        showExport = false
        if (exportRunning || engine.recording || savingTake) return
        val anySolo = engine.mix.layerSolo.any { it }
        if (voiceOnly && engine.layers.indices.none {
                engine.layers[it] != null && !engine.mix.layerMute[it] &&
                    (!anySolo || engine.mix.layerSolo[it])
            }) {
            message = "Niente voce da esportare: registra, togli mute o solo"
            return
        }
        val needed = if (mp3) engine.totalFrames / Logic.SAMPLE_RATE * 24_000
            else engine.totalFrames * 4
        if (store.freeBytes() < needed + 16L * 1024 * 1024) {
            message = "Memoria del telefono piena: libera spazio per esportare"
            return
        }
        exportTemp?.delete(); exportTemp = null
        exportRunning = true
        appScope.launch {
            busy = if (mp3) "Preparo MP3…" else "Preparo WAV…"
            exportProgress = 0f
            runCatching {
                withContext(Dispatchers.Default) {
                    val mixdownDir = File(context.cacheDir, "mixdowns")
                    check(mixdownDir.isDirectory || mixdownDir.mkdirs()) {
                        "Cartella export non disponibile"
                    }
                    val chosen = exportName.trim().ifBlank { title }
                    val tmp = File(mixdownDir,
                        Logic.sanitizeFileName(chosen,
                            (if (voiceOnly) "-voce" else "") +
                                if (mp3) ".mp3" else ".wav"))
                    try {
                        engine.exportTo(tmp, mp3, voiceOnly) { p ->
                            exportProgress = p
                        }
                    } catch (e: Exception) {
                        tmp.delete(); throw e
                    }
                    tmp
                }
            }.onSuccess { tmp ->
                exportRunning = false; busy = ""; exportProgress = -1f
                if (!alive || engine.activeProjectId != project.id) {
                    tmp.delete() // uscito durante l'export: niente picker a sorpresa
                } else {
                    exportTemp = tmp
                    if (share) {
                        runCatching {
                            val uri = FileProvider.getUriForFile(
                                context, "${context.packageName}.share", tmp)
                            val send = Intent(Intent.ACTION_SEND).apply {
                                type = if (mp3) "audio/mpeg" else "audio/wav"
                                putExtra(Intent.EXTRA_STREAM, uri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            context.startActivity(Intent.createChooser(send, "Condividi mixdown"))
                        }.onSuccess { message = "Pronto da condividere ✓" }
                            .onFailure { message = "Condivisione non riuscita: ${it.message}" }
                    } else {
                        val name = Logic.sanitizeFileName(
                            exportName.trim().ifBlank { title },
                            (if (voiceOnly) "-voce" else "") + if (mp3) ".mp3" else ".wav")
                        runCatching {
                            if (mp3) exportMp3Launcher.launch(name)
                            else exportWavLauncher.launch(name)
                        }.onFailure {
                            message = "Nessuna destinazione per salvare il file: ${it.message}"
                        }
                    }
                }
            }.onFailure {
                exportRunning = false; busy = ""; exportProgress = -1f
                if (alive) message = "Export non riuscito: ${it.message}"
            }
        }
    }

    var micGranted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(
            context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
    }
    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()) { granted ->
        micGranted = granted
        if (!granted) {
            pendingRecordAfterPermission = false
            message = "Serve il permesso microfono per registrare"
        }
    }
    fun toggleRecord() {
        if (leaving) return
        if (!loaded) { message = "Carico il progetto, un attimo"; return }
        if (busy.isNotBlank() && !engine.recording &&
            recordUiOverride != true) {
            message = busy; return
        }
        if (engine.recording || recordUiOverride == true) {
            if (!engine.recording) recordCancelRequested = true
            recordUiOverride = false
            tick = System.currentTimeMillis()
            engine.stopRecording(); return
        }
        // Ricontrollato ogni volta: permesso dato dalle impostazioni ok.
        micGranted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!micGranted) {
            pendingRecordAfterPermission = true
            runCatching { micLauncher.launch(Manifest.permission.RECORD_AUDIO) }
            return
        }
        if (engine.mix.layerLock.getOrElse(selectedLayer) { false }) {
            message = "${Logic.voiceName(selectedLayer)} bloccata 🔒 Sbloccala per registrare"
            return
        }
        if (beatName.isNotBlank() && engine.beat == null) {
            message = beatError.ifBlank {
                "Beat non disponibile: reimportalo col pulsante Beat"
            }
            return
        }
        engine.mix.selectedLayer = selectedLayer
        lastPunchMs = engine.positionMs()
        val layerToRecord = selectedLayer
        recordCancelRequested = false
        recordUiOverride = true
        message = if (countIn) "Conto…" else "Registro…"
        tick = System.currentTimeMillis()
        // Creazione microfono/focus fuori dal main thread: il tasto
        // risponde al dito, niente freeze start/stop.
        appScope.launch(Dispatchers.IO) {
            if (recordCancelRequested) {
                withContext(Dispatchers.Main) {
                    recordUiOverride = null; message = "Registrazione annullata"
                }
                return@launch
            }
            val started = engine.startRecording(layerToRecord)
            if (started && recordCancelRequested) engine.stopRecording()
            withContext(Dispatchers.Main) {
                if (!started) {
                    recordUiOverride = null
                    message = engine.lastError.ifBlank {
                        "Microfono non disponibile"
                    }
                } else {
                    autosave()
                    message = when {
                        beatName.isBlank() ->
                            "Nessun beat: registro solo la voce"
                        monitorOn && !engine.wiredHeadphones() ->
                            "Monitor spento: metti cuffie cablate"
                        else -> ""
                    }
                }
                tick = System.currentTimeMillis()
            }
        }
    }
    LaunchedEffect(micGranted, pendingRecordAfterPermission) {
        if (micGranted && pendingRecordAfterPermission) {
            pendingRecordAfterPermission = false
            toggleRecord()
        }
    }
    fun selectLayer(layer: Int) {
        if (layer !in 0 until voiceCount) return
        if (engine.mix.layerLock.getOrElse(layer) { false }) {
            message = "${Logic.voiceName(layer)} bloccata 🔒"
            return
        }
        selectedLayer = layer
        engine.mix.selectedLayer = layer
        layerVol = engine.mix.layerVol[layer]
        appScope.launch(Dispatchers.IO) {
            val undo = store.hasUndo(project.id, layer)
            val redo = store.hasRedo(project.id, layer)
            withContext(Dispatchers.Main) {
                hasUndo = undo; hasRedo = redo
            }
        }
        autosave()
    }

    // Lucchetto su ogni voce: bloccata non si tocca, non si elimina,
    // non si registra sopra. Zoom timeline resta libero e sicuro.
    fun toggleLayerLock(layer: Int) {
        if (!loaded || savingTake) return
        if (engine.recording && engine.recordingLayer == layer) {
            message = "Ferma la registrazione prima di bloccare"
            return
        }
        val nowLocked = !engine.mix.layerLock.getOrElse(layer) { false }
        engine.mix.layerLock[layer] = nowLocked
        if (nowLocked && selectedLayer == layer) {
            val free = (0 until voiceCount).firstOrNull {
                !engine.mix.layerLock.getOrElse(it) { false }
            }
            if (free != null) {
                selectedLayer = free
                engine.mix.selectedLayer = free
                layerVol = engine.mix.layerVol[free]
            }
        }
        dataTick++; tick = System.currentTimeMillis()
        message = if (nowLocked) "${Logic.voiceName(layer)} bloccata 🔒 Zoom sicuro"
            else "${Logic.voiceName(layer)} sbloccata 🔓"
        autosave()
    }

    // Tocchi un pezzo registrato: chiede di eliminare SOLO quello.
    // Tocchi fuori dai pezzi: ti sposti lì come sempre.
    fun tapVoiceLane(layer: Int, fraction: Float,
                     segments: List<Logic.Segment> = emptyList()) {
        if (engine.recording || recordUiOverride == true || !loaded) return
        if (engine.mix.layerLock.getOrElse(layer) { false }) {
            message = "${Logic.voiceName(layer)} bloccata 🔒 Sbloccala per toccarla"
            return
        }
        selectLayer(layer)
        val dur = engine.durationMs()
        val frame = (fraction * dur * Logic.SAMPLE_RATE / 1000).toLong()
        // Tocco facile sul pezzo anche zoom-out: segmentNear sceglie il
        // più vicino; fuori da 1 s resta seek normale.
        val tolerance = Logic.SAMPLE_RATE.toLong()
        val segment = Logic.segmentNear(segments, frame, tolerance)
        if (segment != null) {
            pendingDeleteSegment = Triple(layer, segment.start, segment.end)
            pendingSegmentFrame = frame
            engine.seekMs((frame * 1000L / Logic.SAMPLE_RATE).coerceIn(0L, dur))
            tick = System.currentTimeMillis()
        } else {
            pendingDeleteSegment = null
            pendingSegmentFrame = -1L
            engine.seekMs((fraction * dur).toLong())
            tick = System.currentTimeMillis()
        }
    }
    fun splitPendingSegmentAtPlayhead() {
        val (layer, start, end) = pendingDeleteSegment ?: return
        val at = pendingSegmentFrame
        if (engine.recording || recordUiOverride == true || savingTake || busy.isNotBlank()) {
            message = "Ferma prima la registrazione o l’elaborazione"
            return
        }
        if (at <= start || at >= end) {
            message = "Sposta la linea bianca all’interno del clip per dividerlo"
            return
        }
        if (engine.mix.layerLock.getOrElse(layer) { false }) {
            message = "${Logic.voiceName(layer)} bloccata 🔒"
            return
        }
        if (layerCuts[layer].size >= 2000) {
            message = "Limite di divisioni raggiunto per questa voce"
            return
        }
        busy = "Divido clip…"
        appScope.launch(Dispatchers.IO) { takeSaveMutex.withLock {
            val result = runCatching {
                val previous = engine.layers[layer]
                    ?: throw IllegalStateException("Voce non disponibile")
                store.stashUndo(project.id, layer, previous)
                val cuts = (store.readCuts(project.id, layer) + at)
                    .asSequence().filter { it > 0L && it < previous.size }
                    .distinct().sorted().take(2000).toList()
                store.writeCuts(project.id, layer, cuts)
                cuts
            }
            withContext(Dispatchers.Main) {
                if (result.isSuccess && engine.activeProjectId == project.id) {
                    layerCuts = layerCuts.toMutableList().also { it[layer] = result.getOrThrow() }
                    hasUndo = store.hasUndo(project.id, layer)
                    hasRedo = store.hasRedo(project.id, layer)
                    dataTick++
                    message = "Clip diviso ✓"
                    pendingDeleteSegment = null
                    pendingSegmentFrame = -1L
                } else if (result.isFailure) {
                    message = "Divisione non riuscita: ${result.exceptionOrNull()?.message}"
                }
                busy = ""
            }
        } }
    }
    // Modifica il pezzo toccato: sposta/taglia/volume/elimina.
    // Annulla take ripristina com'era (backup prima di ogni modifica).
    fun applySegmentEdit(delete: Boolean = false, shiftMs: Long = 0L,
                         trimStartMs: Long = 0L, trimEndMs: Long = 0L,
                         gainPercent: Float = 100f,
                         duplicateShiftMs: Long? = null) {
        val (layer, start, end) = pendingDeleteSegment ?: return
        pendingDeleteSegment = null
        if (engine.recording || recordUiOverride == true) return
        if (engine.mix.layerLock.getOrElse(layer) { false }) {
            message = "${Logic.voiceName(layer)} bloccata 🔒 Pezzo protetto"
            return
        }
        busy = when {
            duplicateShiftMs != null -> "Duplico clip…"
            delete -> "Elimino pezzo…"
            else -> "Modifico pezzo…"
        }
        appScope.launch(Dispatchers.IO) { takeSaveMutex.withLock {
            val previous = engine.layers[layer]
            if (previous == null) {
                withContext(Dispatchers.Main) {
                    busy = ""; message = "Pezzo già eliminato"
                }
                return@withLock
            }
            var failure: String? = null
            val originalCuts = store.readCuts(project.id, layer)
            var cutsAfter = originalCuts
            val updated = try {
                // Calcola e valida prima in memoria: uno spostamento verso
                // una zona occupata non deve consumare il precedente Undo.
                val changed = when {
                    duplicateShiftMs != null -> Logic.duplicateSegment(
                        previous, Logic.Segment(start, end),
                        duplicateShiftMs * Logic.SAMPLE_RATE / 1000)
                    delete -> Logic.deleteSegment(previous, Logic.Segment(start, end))
                    else -> Logic.editSegment(previous, Logic.Segment(start, end),
                        shiftFrames = shiftMs * Logic.SAMPLE_RATE / 1000,
                        trimStart = trimStartMs * Logic.SAMPLE_RATE / 1000,
                        trimEnd = trimEndMs * Logic.SAMPLE_RATE / 1000,
                        gainPercent = gainPercent)
                }
                // Aggiorna i confini logici assieme alla forma d'onda:
                // sposta i marker esterni con il clip, elimina quelli del
                // clip cancellato e delimita esplicitamente le copie.
                cutsAfter = when {
                    delete -> cutsAfter.filterNot { it in start..end }
                    duplicateShiftMs != null -> {
                        val srcStart = start.coerceIn(0L, previous.size.toLong())
                        val srcEnd = end.coerceIn(srcStart, previous.size.toLong())
                        val dest = (srcStart + duplicateShiftMs * Logic.SAMPLE_RATE / 1000)
                            .coerceAtLeast(0L)
                        val copiedEnd = dest + (srcEnd - srcStart)
                        (cutsAfter + dest + copiedEnd).filter { it > 0L && it < changed.size }
                            .distinct().sorted().take(2000)
                    }
                    else -> {
                        val from = start.coerceIn(0L, previous.size.toLong())
                        val to = end.coerceIn(from, previous.size.toLong())
                        val keepFrom = (from + trimStartMs.coerceAtLeast(0L)
                            * Logic.SAMPLE_RATE / 1000).coerceAtMost(to)
                        val keepTo = (to - trimEndMs.coerceAtLeast(0L)
                            * Logic.SAMPLE_RATE / 1000).coerceAtLeast(keepFrom)
                        val dest = (keepFrom + shiftMs * Logic.SAMPLE_RATE / 1000)
                            .coerceAtLeast(0L)
                        val destEnd = dest + (keepTo - keepFrom)
                        buildList<Long> {
                            addAll(cutsAfter.filterNot { it == start || it == end || it in (start + 1) until end })
                            if (start in cutsAfter) add(dest)
                            if (end in cutsAfter) add(destEnd)
                        }.filter { it > 0L && it < changed.size }
                            .distinct().sorted().take(2000)
                    }
                }
                // Punto di ripristino creato solo dopo la validazione logica
                // e immediatamente prima del commit su disco.
                store.stashUndo(project.id, layer, previous)
                if (changed.isEmpty()) {
                    val audioFile = store.layerFile(project.id, layer)
                    check(!audioFile.exists() || audioFile.delete()) {
                        "File voce non eliminato"
                    }
                } else {
                    Wav.writeMono(store.layerFile(project.id, layer), changed)
                }
                // Commit dei marker solo dopo la scrittura audio riuscita.
                store.writeCuts(project.id, layer, cutsAfter)
                changed.takeIf { it.isNotEmpty() }
            } catch (e: Exception) {
                failure = e.message ?: "errore di scrittura"
                // La coppia WAV + confini è una transazione logica: prova a
                // riportare entrambi allo snapshot se uno dei due commit fallisce.
                runCatching { Wav.writeMono(store.layerFile(project.id, layer), previous) }
                runCatching { store.writeCuts(project.id, layer, originalCuts) }
                    .onFailure { failure = "$failure; ripristino metadati non riuscito: ${it.message}" }
                previous
            }
            store.clearCheckpointAsync(project.id, layer)
            val undoAvailable = store.hasUndo(project.id, layer)
            val redoAvailable = store.hasRedo(project.id, layer)
            withContext(Dispatchers.Main) {
                if (engine.activeProjectId == project.id) {
                    engine.layers[layer] = updated
                    engine.layerPeaks[layer] = engine.layerPeaksFor(layer)
                    hasUndo = undoAvailable; hasRedo = redoAvailable
                    layerCuts = layerCuts.toMutableList().also { it[layer] = cutsAfter }
                    dataTick++; tick = System.currentTimeMillis()
                }
                busy = ""
                message = when {
                    failure != null -> "Pezzo non modificato: $failure"
                    duplicateShiftMs != null -> "Pezzo duplicato ✓"
                    delete -> "Pezzo eliminato ✓ Il resto è rimasto"
                    else -> "Pezzo modificato ✓"
                }
            }
        } }
    }
    // Duplica il pezzo di Voce 1 su Voce 2 allo stesso punto
    // (e viceversa): doppia/sporche senza ricantarlo. Annullabile.
    fun duplicatePendingSegmentToOtherVoice() {
        val (layer, start, end) = pendingDeleteSegment ?: return
        if (layer !in 0..1) return
        val target = if (layer == 0) 1 else 0
        pendingDeleteSegment = null
        if (engine.recording || recordUiOverride == true) return
        if (engine.mix.layerLock.getOrElse(layer) { false } ||
            engine.mix.layerLock.getOrElse(target) { false }) {
            message = "Voce bloccata 🔒 Sbloccala per duplicare"
            return
        }
        busy = "Duplico su ${Logic.voiceName(target)}…"
        appScope.launch(Dispatchers.IO) { takeSaveMutex.withLock {
            val source = engine.layers[layer]
            val previousTarget = engine.layers[target]
            val originalCuts = store.readCuts(project.id, target)
            var failure: String? = null
            var cutsAfter = originalCuts
            val updated = try {
                if (source == null) throw IllegalStateException("Pezzo già eliminato")
                val changed = Logic.copySegmentToLayer(
                    previousTarget ?: ShortArray(0), source,
                    Logic.Segment(start, end))
                cutsAfter = (originalCuts + start + end)
                    .filter { it > 0L && it < changed.size }
                    .distinct().sorted().take(2000)
                store.stashUndo(project.id, target, previousTarget)
                Wav.writeMono(store.layerFile(project.id, target), changed)
                store.writeCuts(project.id, target, cutsAfter)
                changed
            } catch (e: Exception) {
                failure = e.message ?: "errore di scrittura"
                runCatching {
                    if (previousTarget == null) store.layerFile(project.id, target).delete()
                    else Wav.writeMono(store.layerFile(project.id, target), previousTarget)
                }
                runCatching { store.writeCuts(project.id, target, originalCuts) }
                previousTarget
            }
            store.clearCheckpointAsync(project.id, target)
            withContext(Dispatchers.Main) {
                if (engine.activeProjectId == project.id) {
                    engine.layers[target] = updated
                    engine.layerPeaks[target] = engine.layerPeaksFor(target)
                    layerCuts = layerCuts.toMutableList().also { it[target] = cutsAfter }
                    if (failure == null) {
                        if (voiceCount < 2) {
                            voiceCount = 2; engine.mix.voiceCount = 2
                        }
                        selectedLayer = target
                        engine.mix.selectedLayer = target
                        layerVol = engine.mix.layerVol[target]
                        hasUndo = true; hasRedo = false
                        autosave()
                    }
                    dataTick++; tick = System.currentTimeMillis()
                }
                busy = ""
                message = if (failure != null) "Pezzo non duplicato: $failure"
                    else "Pezzo duplicato su ${Logic.voiceName(target)} ✓ Annulla take lo toglie"
            }
        } }
    }
    // Copia tutta Voce 1 su Voce 2 allo stesso punto: doppia completa.
    // Se Voce 2 ha già audio, l'UI chiede conferma prima; annullabile.
    fun copyAllVoice1ToVoice2() {
        showCopyAllConfirm = false
        if (!loaded || engine.recording || recordUiOverride == true ||
            savingTake || busy.isNotBlank()) {
            message = "Ferma/salva la registrazione prima di copiare"
            return
        }
        if (engine.mix.layerLock.getOrElse(0) { false } ||
            engine.mix.layerLock.getOrElse(1) { false }) {
            message = "Voce bloccata 🔒 Sbloccala per copiare"
            return
        }
        busy = "Copio Voce 1 su Voce 2…"
        appScope.launch(Dispatchers.IO) { takeSaveMutex.withLock {
            val previousTarget = engine.layers[1]
            val originalCuts = store.readCuts(project.id, 1)
            var failure: String? = null
            var cutsAfter = originalCuts
            val updated = try {
                val changed = Logic.copyWholeLayer(engine.layers[0])
                cutsAfter = store.readCuts(project.id, 0)
                    .filter { it > 0L && it < changed.size }
                    .distinct().sorted().take(2000)
                store.stashUndo(project.id, 1, previousTarget)
                Wav.writeMono(store.layerFile(project.id, 1), changed)
                store.writeCuts(project.id, 1, cutsAfter)
                changed
            } catch (e: Exception) {
                failure = e.message ?: "errore di scrittura"
                runCatching {
                    if (previousTarget == null) store.layerFile(project.id, 1).delete()
                    else Wav.writeMono(store.layerFile(project.id, 1), previousTarget)
                }
                runCatching { store.writeCuts(project.id, 1, originalCuts) }
                previousTarget
            }
            store.clearCheckpointAsync(project.id, 1)
            withContext(Dispatchers.Main) {
                if (engine.activeProjectId == project.id) {
                    engine.layers[1] = updated
                    engine.layerPeaks[1] = engine.layerPeaksFor(1)
                    layerCuts = layerCuts.toMutableList().also { it[1] = cutsAfter }
                    if (failure == null) {
                        if (voiceCount < 2) {
                            voiceCount = 2; engine.mix.voiceCount = 2
                        }
                        selectedLayer = 1; engine.mix.selectedLayer = 1
                        layerVol = engine.mix.layerVol[1]
                        hasUndo = true; hasRedo = false; autosave()
                    }
                    dataTick++; tick = System.currentTimeMillis()
                }
                busy = ""
                message = if (failure != null) "Copia non riuscita: $failure"
                    else "Voce 1 copiata tutta su Voce 2 ✓ Annulla take la toglie"
            }
        } }
    }
    fun deletePendingSegment() = applySegmentEdit(delete = true)

    fun applyZoom(factor: Float, focusLocal: Float = 0.5f) {
        val span = 1f / zoom
        val focusGlobal = windowStart + focusLocal.coerceIn(0f, 1f) * span
        zoom = (zoom * factor).coerceIn(1f, 10f)
        val newSpan = 1f / zoom
        windowStart = (focusGlobal - focusLocal.coerceIn(0f, 1f) * newSpan)
            .coerceIn(0f, 1f - newSpan)
    }
    fun scrollTimeline(deltaFraction: Float) {
        if (!deltaFraction.isFinite()) return
        val span = 1f / zoom
        // Trascinare a sinistra mostra il contenuto successivo; il
        // playhead resta fermo e può essere spostato dal righello.
        windowStart = (windowStart - deltaFraction * span)
            .coerceIn(0f, 1f - span)
    }
    val posMs = engine.positionMs(); val durMs = engine.durationMs()
    val spanFrac = 1f / zoom
    // In play/record la finestra segue la linea bianca da sola.
    LaunchedEffect(posMs, engine.playing, engine.recording) {
        if ((engine.playing || engine.recording) && durMs > 0) {
            val prog = posMs.toFloat() / durMs
            if (prog < windowStart || prog > windowStart + spanFrac) {
                windowStart = (prog - spanFrac * 0.1f)
                    .coerceIn(0f, 1f - spanFrac)
            }
        }
    }
    val progress = if (durMs > 0) (posMs.toFloat() / durMs).coerceIn(0f, 1f) else 0f
    @Suppress("UNUSED_EXPRESSION") tick
    @Suppress("UNUSED_EXPRESSION") dataTick
    val countLeft = engine.countInLeft()
    val effectiveRecording = recordUiOverride ?: engine.recording
    LaunchedEffect(tick, engine.recording, recordUiOverride) {
        if (recordUiOverride != null &&
            recordUiOverride == engine.recording) recordUiOverride = null
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(Bg)) {
        // Orizzontale/schermo basso: via pannello volumi e riga tecnica,
        // la barra record resta sempre visibile e raggiungibile.
        val compact = maxHeight < 520.dp
        Column(Modifier.fillMaxSize()) {
            // Barra alta: indietro, Lyrics|Wave, Beat/Testo
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text("‹", color = Color.White, fontSize = 30.sp,
                    modifier = Modifier
                        .semantics {
                            contentDescription = "Indietro"; role = Role.Button
                        }
                        .clickable { requestBack() }
                        .padding(horizontal = 14.dp, vertical = 8.dp))
                Row(Modifier.clip(RoundedCornerShape(50)).background(Panel2)) {
                    listOf(0 to "Testo", 1 to "Timeline").forEach { (v, label) ->
                        Text(label, color = if (tab == v) Color.Black else Grey,
                            fontSize = 14.sp,
                            modifier = Modifier.clip(RoundedCornerShape(50))
                                .background(if (tab == v) Blue else Color.Transparent)
                                .clickable { tab = v }
                                .padding(horizontal = 16.dp, vertical = 11.dp))
                    }
                }
                Spacer(Modifier.weight(1f))
                SmallBtn("Beat") {
                    if (!engine.recording && loaded) runCatching {
                        beatLauncher.launch(
                            arrayOf("audio/*", "application/octet-stream"))
                    }.onFailure { message = "Nessuna app per scegliere il beat" }
                }
                Spacer(Modifier.width(6.dp))
                SmallBtn("Testo") {
                    if (!engine.recording && loaded) runCatching {
                        textLauncher.launch(arrayOf("text/plain", "text/*"))
                    }.onFailure { message = "Nessuna app per scegliere il testo" }
                }
            }
            if (lyricsExpanded && tab == 0) {
                LyricsPane(lyrics,
                    Modifier.fillMaxWidth().weight(1f).padding(12.dp),
                    expanded = true,
                    onToggleExpanded = { lyricsExpanded = false })
            } else {
            Text(title, color = Color.White, fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold, maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 16.dp)
                    .clickable { showTitleEdit = true })
            Text(
                "${fmtMs(posMs)} / ${fmtMs(durMs)}" +
                    (if (beatName.isNotBlank()) " · $beatName" else "") +
                    (if (beatBpm > 0) " · $beatBpm BPM" else "") +
                    (if (beatKey.isNotBlank()) " · $beatKey" else "") +
                    (if (analyzingBeat) " · calcolo BPM/tonalità…" else "") +
                    if (engine.recording)
                        " · ● REC ${Logic.voiceName(engine.recordingLayer.coerceAtLeast(0))}"
                    else "",
                color = if (engine.recording) Red else Grey, fontSize = 13.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp)
                    .clickable { if (engine.beat != null) showBeatInfoEdit = true },
            )
            // Voci solo in Timeline: in Testo niente Voce 1/Voce 2/
            // +Aggiungi voce, tutto lo spazio al testo.
            if (tab == 1) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (i in 0 until voiceCount) {
                    Text(Logic.voiceName(i) +
                        (if (engine.mix.layerLock.getOrElse(i) { false }) " 🔒" else "") +
                        if (engine.mix.layerMute.getOrElse(i) { false }) " · muto" else "",
                        color = if (selectedLayer == i) Color.Black else Color.White,
                        fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clip(RoundedCornerShape(50))
                            .background(if (selectedLayer == i) Lime else Panel2)
                            .clickable { if (!engine.recording) selectLayer(i) }
                            .padding(horizontal = 16.dp, vertical = 11.dp))
                }
                if (voiceCount < Logic.LAYERS) {
                    Text("+ Aggiungi voce", color = Lime, fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clip(RoundedCornerShape(50))
                            .background(Panel2)
                            .clickable {
                                if (!engine.recording && loaded) {
                                    voiceCount++
                                    engine.mix.voiceCount = voiceCount
                                    selectLayer(voiceCount - 1)
                                }
                            }.padding(horizontal = 16.dp, vertical = 11.dp))
                }
                if (voiceCount > Logic.DEFAULT_VOICES) {
                    Text("− Voce vuota", color = Grey, fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clip(RoundedCornerShape(50))
                            .background(Panel2)
                            .clickable {
                                if (!engine.recording && loaded) {
                                    val last = voiceCount - 1
                                    when {
                                        engine.layers[last] != null ->
                                            message = "${Logic.voiceName(last)} " +
                                                "ha una registrazione: non la tolgo"
                                        engine.mix.layerLock.getOrElse(last) { false } ->
                                            message = "${Logic.voiceName(last)} bloccata 🔒"
                                        else -> {
                                            voiceCount--
                                            engine.mix.voiceCount = voiceCount
                                            engine.mix.layerSolo[last] = false
                                            engine.mix.layerMute[last] = false
                                            if (selectedLayer >= voiceCount) {
                                                selectedLayer = voiceCount - 1
                                                engine.mix.selectedLayer = selectedLayer
                                                layerVol =
                                                    engine.mix.layerVol[selectedLayer]
                                            }
                                            dataTick++; autosave()
                                            message = "Voce vuota tolta ✓"
                                        }
                                    }
                                }
                            }.padding(horizontal = 16.dp, vertical = 11.dp))
                }
            }
            // Niente striscia voce duplicata in alto: la timeline sta
            // direttamente sulle lane Voce 1/Voce 2/Beat, piu spazio
            // vero per testo e voci.
            if (tab == 0) {
                LyricsPane(lyrics,
                    Modifier.fillMaxWidth().weight(1f).padding(12.dp),
                    expanded = false,
                    onToggleExpanded = { lyricsExpanded = true })
                Text("Timeline sulle voci: tocca Timeline. ⛶ testo grande.",
                    color = Grey, fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
            } else {
                Column(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 12.dp).verticalScroll(rememberScrollState())) {
                    Text("Trascina per muoverti. 🔒 blocca una voce: zoom sicuro senza toccarla o eliminarla.",
                        color = Grey, fontSize = 12.sp,
                        modifier = Modifier.padding(vertical = 4.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(bottom = 4.dp)) {
                        SmallBtn("⏮ Inizio") {
                            if (!engine.recording) { engine.pause(); engine.seekMs(0); tick = System.currentTimeMillis() }
                        }
                        SmallBtn("−5 s") {
                            if (!engine.recording) { engine.pause(); engine.seekMs(max(0L, posMs - 5000)); tick = System.currentTimeMillis() }
                        }
                        SmallBtn("+5 s") {
                            if (!engine.recording) { engine.pause(); engine.seekMs(minOf(durMs, posMs + 5000)); tick = System.currentTimeMillis() }
                        }
                        if (lastPunchMs >= 0) SmallBtn("↻ Rifai da lì") {
                            if (!engine.recording && !savingTake) {
                                engine.pause(); engine.seekMs(lastPunchMs)
                                tick = System.currentTimeMillis(); toggleRecord()
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(bottom = 4.dp)) {
                        SmallBtn("− Zoom") { applyZoom(0.5f) }
                        Text("${"%.1f".format(zoom)}x", color = Color.White,
                            fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        SmallBtn("+ Zoom") { applyZoom(2f) }
                        Text("Trascina per scorrere · pizzica per zoom",
                            color = Grey, fontSize = 11.sp)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(bottom = 4.dp)) {
                        SmallBtn("Copia tutta Voce 1 → Voce 2") {
                            val source = engine.layers[0]
                            val target = engine.layers[1]
                            when {
                                engine.recording || savingTake || busy.isNotBlank() ->
                                    message = "Ferma/salva la registrazione prima di copiare"
                                source == null || Logic.takePeak(source) == 0 ->
                                    message = "Voce 1 vuota: registra prima di copiarla"
                                engine.mix.layerLock.getOrElse(0) { false } ||
                                    engine.mix.layerLock.getOrElse(1) { false } ->
                                    message = "Voce bloccata 🔒 Sbloccala per copiare"
                                target != null && Logic.takePeak(target) > 0 ->
                                    showCopyAllConfirm = true
                                else -> copyAllVoice1ToVoice2()
                            }
                        }
                        Text("doppia completa", color = Grey, fontSize = 11.sp)
                    }
                    val totalFramesTl = durMs * Logic.SAMPLE_RATE / 1000
                    val winFrom = (windowStart * totalFramesTl).toLong()
                    val winTo = ((windowStart + spanFrac) * totalFramesTl).toLong()
                    for (layer in 0 until voiceCount) {
                        if (expandedLayer >= 0 && layer != expandedLayer) continue
                        val layerData = engine.layers[layer]
                        // In cache: niente scan dell'intero layer a ogni
                        // ricomposizione (tick, slider, zoom) = niente lag.
                        val laneSegments = remember(layerData, layerCuts[layer]) {
                            layerData?.let { Logic.findSegments(it, hardCuts = layerCuts[layer]) }
                                ?: emptyList()
                        }
                        val savedLanePeaks = remember(layerData, winFrom, winTo) {
                            Logic.displayPeaks(layerData?.let {
                                Logic.peaksWindow(it, 160, totalFramesTl,
                                    winFrom, winTo, stereo = false)
                            } ?: List(160) { 0f })
                        }
                        // Waveform live direttamente sulla lane in REC:
                        // niente striscia duplicata sopra.
                        val lanePeaks = if (engine.recording &&
                            engine.recordingLayer == layer) {
                            val live = engine.livePeaks.toList()
                            Logic.displayPeaks(List(160) { i ->
                                val global = windowStart +
                                    (i + 0.5f) / 160f * spanFrac
                                val liveIdx = (global * live.size).toInt()
                                    .coerceIn(0, max(0, live.size - 1))
                                maxOf(savedLanePeaks.getOrElse(i) { 0f },
                                    live.getOrElse(liveIdx) { 0f })
                            })
                        } else savedLanePeaks
                        LaneRow(
                            name = Logic.voiceName(layer),
                            peaks = lanePeaks,
                            selected = selectedLayer == layer,
                            muted = engine.mix.layerMute[layer],
                            solo = engine.mix.layerSolo.getOrElse(layer) { false },
                            locked = engine.mix.layerLock.getOrElse(layer) { false },
                            progress = progress,
                            windowStart = windowStart, windowSpan = spanFrac,
                            durationMs = durMs, posMs = posMs,
                            expanded = expandedLayer == layer,
                            onExpand = {
                                expandedLayer =
                                    if (expandedLayer == layer) -1 else layer
                                if (expandedLayer >= 0) selectLayer(layer)
                            },
                            segments = laneSegments,
                            onSelect = { if (!engine.recording) selectLayer(layer) },
                            onTap = { tapVoiceLane(layer,
                                windowStart + it * spanFrac, laneSegments) },
                            onSeek = { if (!engine.recording) {
                                engine.seekMs(((windowStart + it * spanFrac) * durMs).toLong())
                                tick = System.currentTimeMillis() } },
                            onZoom = { factor, focus -> applyZoom(factor, focus) },
                            onScroll = { delta -> scrollTimeline(delta) },
                            onMute = {
                                if (engine.mix.layerLock.getOrElse(layer) { false }) {
                                    message = "${Logic.voiceName(layer)} bloccata 🔒"
                                } else {
                                    engine.mix.layerMute[layer] = !engine.mix.layerMute[layer]
                                    dataTick++; autosave()
                                }
                            },
                            onLock = { toggleLayerLock(layer) },
                            onSolo = {
                                // Solo = ascolto, non modifica: anche
                                // su voce bloccata, in sicurezza.
                                engine.mix.layerSolo[layer] =
                                    !engine.mix.layerSolo[layer]
                                dataTick++; autosave()
                            },
                        )
                    }
                    val beatPeaks = remember(engine.beat, winFrom, winTo) {
                        engine.beat?.let {
                            Logic.peaksWindow(it.samples, 160, totalFramesTl,
                                winFrom, winTo, stereo = true)
                        } ?: emptyList()
                    }
                    LaneRow(
                        name = "Beat" + if (beatName.isNotBlank()) " · $beatName" else "",
                        peaks = beatPeaks,
                        selected = false, muted = engine.mix.beatMute,
                        isBeat = true,
                        progress = progress,
                        windowStart = windowStart, windowSpan = spanFrac,
                        durationMs = durMs, posMs = posMs,
                        onSelect = {},
                        onSeek = { if (!engine.recording) {
                            engine.seekMs(((windowStart + it * spanFrac) * durMs).toLong())
                            tick = System.currentTimeMillis() } },
                        onZoom = { factor, focus -> applyZoom(factor, focus) },
                        onScroll = { delta -> scrollTimeline(delta) },
                        onMute = {
                            engine.mix.beatMute = !engine.mix.beatMute
                            dataTick++; autosave()
                        },
                    )
                    if (expandedLayer >= 0) {
                        Text("${Logic.voiceName(expandedLayer)} espansa: " +
                            "trascina la barra bianca, zoom, tocca un " +
                            "pezzo per eliminarlo, blocca/sblocca, solo/mute.",
                            color = Grey, fontSize = 12.sp,
                            modifier = Modifier.padding(vertical = 4.dp))
                        MixSlider("Volume ${Logic.voiceName(expandedLayer)}",
                            layerVol) {
                            if (!engine.mix.layerLock
                                    .getOrElse(expandedLayer) { false }) {
                                layerVol = it
                                engine.mix.layerVol[expandedLayer] = it
                                autosave()
                            }
                        }
                        MixSlider("Pan ${Logic.voiceName(expandedLayer)} · L / R",
                            (engine.mix.layerPan[expandedLayer] + 1f) * 50f) {
                            if (!engine.mix.layerLock.getOrElse(expandedLayer) { false }) {
                                engine.mix.layerPan[expandedLayer] = (it / 50f - 1f)
                                    .coerceIn(-1f, 1f)
                                autosave()
                            }
                        }
                    }
                    Row(Modifier.padding(vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SmallBtn("Elimina take") {
                            if (engine.layers[selectedLayer] == null &&
                                !engine.recording) {
                                message = "${Logic.voiceName(selectedLayer)} " +
                                    "è vuota: niente da eliminare"
                            } else if (engine.mix.layerLock.getOrElse(selectedLayer) { false }) {
                                message = "${Logic.voiceName(selectedLayer)} bloccata 🔒"
                            } else if (!engine.recording && !savingTake && busy.isBlank() &&
                                engine.layers[selectedLayer] != null) {
                                val layer = selectedLayer
                                val previous = engine.layers[layer]
                                busy = "Elimino…"
                                appScope.launch(Dispatchers.IO) {
                                    val result = runCatching {
                                        store.stashUndo(project.id, layer, previous)
                                        check(store.layerFile(project.id, layer)
                                            .delete() ||
                                            !store.layerFile(project.id, layer).exists()) {
                                            "file voce non eliminato"
                                        }
                                        store.clearCheckpointAsync(project.id, layer)
                                        store.writeCuts(project.id, layer, emptyList())
                                    }
                                    withContext(Dispatchers.Main) {
                                        if (result.isSuccess &&
                                            engine.activeProjectId == project.id) {
                                            engine.layers[layer] = null
                                            engine.layerPeaks[layer] = null
                                            layerCuts = layerCuts.toMutableList().also { it[layer] = emptyList() }
                                            hasUndo = true; hasRedo = false; dataTick++
                                            message = "Take eliminato ✓ " +
                                                "Annulla take lo ripristina"
                                        } else if (result.isFailure) {
                                            message = "Take non eliminato: " +
                                                "${result.exceptionOrNull()?.message}"
                                        }
                                        busy = ""
                                    }
                                }
                            }
                        }
                        if (hasUndo) SmallBtn("Annulla take") {
                            if (engine.mix.layerLock.getOrElse(selectedLayer) { false }) {
                                message = "${Logic.voiceName(selectedLayer)} bloccata 🔒"
                            } else if (!engine.recording && !savingTake && busy.isBlank()) {
                                val layer = selectedLayer
                                busy = "Annullo…"
                                appScope.launch(Dispatchers.IO) {
                                    val result = runCatching { store.applyUndo(project.id, layer) }
                                    val cuts = withContext(Dispatchers.IO) { store.readCuts(project.id, layer) }
                                    withContext(Dispatchers.Main) {
                                        if (result.isSuccess &&
                                            engine.activeProjectId == project.id) {
                                            engine.layers[layer] = result.getOrNull()
                                            engine.layerPeaks[layer] =
                                                engine.layerPeaksFor(layer)
                                            layerCuts = layerCuts.toMutableList().also { it[layer] = cuts }
                                            hasUndo = store.hasUndo(project.id, layer)
                                            hasRedo = store.hasRedo(project.id, layer)
                                            dataTick++
                                            message = "Take ripristinato ✓"
                                        } else if (result.isFailure) {
                                            message = "Annulla non riuscito: " +
                                                "${result.exceptionOrNull()?.message}"
                                        }
                                        busy = ""
                                    }
                                }
                            }
                        }
                        if (hasRedo) SmallBtn("Ripeti take") {
                            if (engine.mix.layerLock.getOrElse(selectedLayer) { false }) {
                                message = "${Logic.voiceName(selectedLayer)} bloccata 🔒"
                            } else if (!engine.recording && !savingTake && busy.isBlank()) {
                                val layer = selectedLayer
                                busy = "Ripristino…"
                                appScope.launch(Dispatchers.IO) {
                                    val result = runCatching { store.applyRedo(project.id, layer) }
                                    val cuts = withContext(Dispatchers.IO) { store.readCuts(project.id, layer) }
                                    val undo = withContext(Dispatchers.IO) { store.hasUndo(project.id, layer) }
                                    val redo = withContext(Dispatchers.IO) { store.hasRedo(project.id, layer) }
                                    withContext(Dispatchers.Main) {
                                        if (result.isSuccess && engine.activeProjectId == project.id) {
                                            engine.layers[layer] = result.getOrNull()
                                            engine.layerPeaks[layer] = engine.layerPeaksFor(layer)
                                            layerCuts = layerCuts.toMutableList().also { it[layer] = cuts }
                                            hasUndo = undo; hasRedo = redo; dataTick++
                                            message = "Modifica ripristinata ✓"
                                        } else if (result.isFailure) {
                                            message = "Ripristino non riuscito: ${result.exceptionOrNull()?.message}"
                                        }
                                        busy = ""
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Mix: solo controlli essenziali, senza effetti vocali.
            if (tab == 1) Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
                .clip(RoundedCornerShape(14.dp)).background(Panel).padding(horizontal = 12.dp, vertical = 6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Volumi beat · voce · monitor", color = Color.White,
                        fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f))
                    Text(if (volumesOpen) "Chiudi ▾" else "Apri ▸",
                        color = Color.Black, fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.clip(RoundedCornerShape(50))
                            .background(Blue)
                            .semantics {
                                contentDescription = if (volumesOpen)
                                    "Chiudi volumi" else "Apri volumi"
                                role = Role.Button
                            }
                            .clickable { volumesOpen = !volumesOpen }
                            .padding(horizontal = 16.dp, vertical = 10.dp))
                }
                if (volumesOpen) {
                MixSlider("Volume beat", beatVol) {
                    beatVol = it; engine.mix.beatVol = it; autosave()
                }
                MixSlider("Volume ${Logic.voiceName(selectedLayer)}" +
                    if (engine.mix.layerLock.getOrElse(selectedLayer) { false })
                        " 🔒" else "", layerVol) {
                    if (!engine.mix.layerLock.getOrElse(selectedLayer) { false }) {
                        layerVol = it; engine.mix.layerVol[selectedLayer] = it; autosave()
                    }
                }
                MixSlider("Monitor cuffie", monitorVol) {
                    monitorVol = it; engine.mix.monitorVol = it; autosave()
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Compensazione registrazione: ${engine.mix.recordOffsetMs} ms " +
                            "(positivo = anticipa la take)",
                        color = Grey, fontSize = 12.sp,
                        modifier = Modifier.weight(1f))
                    if (engine.mix.recordOffsetMs != 0) {
                        TextButton(onClick = {
                            engine.mix.recordOffsetMs = 0; autosave(); dataTick++
                        }) { Text("Azzera", color = Blue, fontSize = 12.sp) }
                    }
                }
                Slider(
                    value = (engine.mix.recordOffsetMs + 300) / 4f,
                    onValueChange = { value ->
                        engine.mix.recordOffsetMs = (value * 4f - 300f)
                            .roundToInt().coerceIn(-300, 300)
                        autosave()
                    },
                    valueRange = 0f..150f,
                    modifier = Modifier.fillMaxWidth(),
                )
                }
            }

            if (busy.isNotBlank()) Text(busy, color = Lime, fontSize = 13.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
            if (exportProgress >= 0f) {
                LinearProgressIndicator(
                    progress = { exportProgress.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    color = Lime, trackColor = Panel2,
                )
            }
            if (savingTake && busy.isBlank()) Text("Salvo il take…", color = Lime,
                fontSize = 13.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
            if (message.isNotBlank()) Text(message,
                color = if (message.contains("✓") ||
                    message.startsWith("Esportato")) Lime else Red,
                fontSize = 13.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
            val lat = remember(dataTick, engine.recording) { engine.latencyInfo() }
            if (!compact && tab == 1) Text(
                "Latenza monitor stimata ~${lat.estimatedMonitorMs.toInt()} ms (stima buffer)" +
                    " · cuffie cablate: ${if (lat.wiredHeadphones) "sì" else "no"}" +
                    " · underrun ${lat.underruns}",
                color = Grey, fontSize = 11.sp,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            // Niente barra livello rossa: la voce si vede nella
            // waveform della sua lane Timeline, anche in diretta.
            }

            // Barra bassa: monitor, conto, record, play, inizio, export
            Row(Modifier.fillMaxWidth().padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("🎧", color = if (monitorOn) Color.Black else Color.White, fontSize = 20.sp,
                        modifier = Modifier.clip(CircleShape)
                            .background(if (monitorOn) Blue else Panel2)
                            .semantics {
                                contentDescription =
                                    if (monitorOn) "Monitor voce acceso"
                                    else "Monitor voce spento"
                                role = Role.Button
                            }
                            .clickable {
                                monitorOn = !monitorOn
                                engine.mix.monitorOn = monitorOn; autosave()
                                if (monitorOn && !engine.wiredHeadphones()) {
                                    message = "Monitor pronto: metti cuffie " +
                                        "cablate per sentirti"
                                }
                            }.padding(14.dp))
                    Text(if (monitorOn) "Voce ON" else "Voce OFF", color = Grey, fontSize = 10.sp)
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("3·2·1", color = if (countIn) Color.Black else Color.White, fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.clip(CircleShape)
                            .background(if (countIn) Blue else Panel2)
                            .semantics {
                                contentDescription =
                                    if (countIn) "Conto iniziale acceso"
                                    else "Conto iniziale spento"
                                role = Role.Button
                            }
                            .clickable {
                                if (!engine.recording) {
                                    countIn = !countIn
                                    engine.mix.countIn = countIn; autosave()
                                }
                            }.padding(horizontal = 14.dp, vertical = 15.dp))
                    Text("Conto", color = Grey, fontSize = 10.sp)
                }
                Box(
                    Modifier.size(72.dp).clip(CircleShape).background(Red)
                        .border(3.dp, Color.White, CircleShape)
                        .semantics {
                            contentDescription =
                                if (effectiveRecording) "Ferma registrazione"
                                else "Registra"
                            role = Role.Button
                        }
                        .pointerInput(Unit) {
                            detectTapGestures(onPress = {
                                toggleRecord(); tryAwaitRelease()
                            })
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(if (effectiveRecording) "■" else "●",
                        color = Color.White, fontSize = 26.sp)
                }
                Text(if (engine.playing && !engine.recording) "❚❚" else "▶",
                    color = Color.White, fontSize = 24.sp,
                    modifier = Modifier.clip(CircleShape).background(Panel2)
                        .semantics {
                            contentDescription =
                                if (engine.playing && !engine.recording) "Pausa"
                                else "Play"
                            role = Role.Button
                        }
                        .clickable {
                            when {
                                leaving -> Unit
                                !loaded ->
                                    message = "Carico il progetto, un attimo"
                                engine.recording ->
                                    message = "Stai registrando: ferma prima"
                                engine.playing -> engine.pause()
                                engine.totalFrames > 0 -> engine.play()
                                else ->
                                    message = "Metti un beat o registra prima"
                            }
                            tick = System.currentTimeMillis()
                        }.padding(horizontal = 20.dp, vertical = 14.dp))
                Text("⏮", color = Color.White, fontSize = 20.sp,
                    modifier = Modifier.clip(CircleShape).background(Panel2)
                        .semantics {
                            contentDescription = "Torna all'inizio"
                            role = Role.Button
                        }
                        .clickable {
                            if (!engine.recording) {
                                engine.pause(); engine.seekMs(0)
                                tick = System.currentTimeMillis()
                            }
                        }.padding(horizontal = 16.dp, vertical = 14.dp))
                Button(
                    modifier = Modifier.height(52.dp).width(84.dp),
                    onClick = {
                        when {
                            engine.recording ->
                                message = "Ferma la registrazione per esportare"
                            busy.isNotBlank() -> message = busy
                            engine.totalFrames <= 0 ->
                                message = "Progetto vuoto: metti un beat " +
                                    "o registra prima"
                            else -> showExport = true
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Blue, contentColor = Color.Black),
                ) { Text("Esporta", fontSize = 12.sp, maxLines = 1, softWrap = false) }
            }
        }

        if (countLeft > 0) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)),
                contentAlignment = Alignment.Center) {
                Text("$countLeft", color = Color.White, fontSize = 110.sp,
                    fontWeight = FontWeight.Bold)
            }
        }
    }

    pendingDeleteSegment?.let { (layer, start, end) ->
        // Menu pezzo: semplice e intuitivo. Sposta, taglia inizio/fine,
        // volume pezzo, elimina, annulla. Applica salva (annullabile).
        var shiftMs by remember(layer, start, end) { mutableLongStateOf(0L) }
        var trimStartMs by remember(layer, start, end) { mutableLongStateOf(0L) }
        var trimEndMs by remember(layer, start, end) { mutableLongStateOf(0L) }
        var pieceVol by remember(layer, start, end) { mutableFloatStateOf(100f) }
        val durMsPiece = (end - start) * 1000 / Logic.SAMPLE_RATE
        AlertDialog(
            onDismissRequest = { pendingDeleteSegment = null },
            containerColor = Panel,
            title = { Text("Modifica clip", color = Color.White) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "${Logic.voiceName(layer)} · " +
                            "${fmtMs(start * 1000 / Logic.SAMPLE_RATE)} – " +
                            "${fmtMs(end * 1000 / Logic.SAMPLE_RATE)}",
                        color = Grey,
                    )
                    Text("Sposta: ${if (shiftMs >= 0) "+" else ""}${shiftMs} ms",
                        color = Color.White, fontWeight = FontWeight.Bold)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(-1000L to "-1s", -100L to "-0,1s",
                            100L to "+0,1s", 1000L to "+1s").forEach { (d, label) ->
                            SmallBtn(label) { shiftMs += d }
                        }
                    }
                    Text("Taglia inizio: ${trimStartMs} ms · fine: ${trimEndMs} ms",
                        color = Color.White, fontWeight = FontWeight.Bold)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SmallBtn("Inizio +0,1s") {
                            trimStartMs = (trimStartMs + 100)
                                .coerceAtMost((durMsPiece - trimEndMs - 100)
                                    .coerceAtLeast(0L)) }
                        SmallBtn("Inizio -0,1s") {
                            trimStartMs = (trimStartMs - 100).coerceAtLeast(0L) }
                        SmallBtn("Fine +0,1s") {
                            trimEndMs = (trimEndMs + 100)
                                .coerceAtMost((durMsPiece - trimStartMs - 100)
                                    .coerceAtLeast(0L)) }
                        SmallBtn("Fine -0,1s") {
                            trimEndMs = (trimEndMs - 100).coerceAtLeast(0L) }
                    }
                    MixSlider("Volume pezzo", pieceVol) { pieceVol = it }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SmallBtn("Dividi qui") { splitPendingSegmentAtPlayhead() }
                        SmallBtn("▶ Vai al pezzo") {
                            pendingDeleteSegment = null
                            engine.pause()
                            engine.seekMs(start * 1000 / Logic.SAMPLE_RATE)
                            tick = System.currentTimeMillis()
                        }
                    }
                    if (layer in 0..1) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SmallBtn("Duplica su ${Logic.voiceName(if (layer == 0) 1 else 0)}") {
                            duplicatePendingSegmentToOtherVoice()
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SmallBtn("Duplica dopo") {
                            // Dopo la fine del pezzo: +1 s fisso si
                            // sovrapporrebbe a ogni clip più lungo di 1 s.
                            applySegmentEdit(
                                duplicateShiftMs = durMsPiece + 100L)
                        }
                        SmallBtn("🗑 Elimina") { deletePendingSegment() }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    applySegmentEdit(shiftMs = shiftMs,
                        trimStartMs = trimStartMs, trimEndMs = trimEndMs,
                        gainPercent = pieceVol)
                }) {
                    Text("Applica", color = Blue, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteSegment = null }) {
                    Text("Annulla", color = Grey)
                }
            },
        )
    }
    if (showCopyAllConfirm) {
        AlertDialog(
            onDismissRequest = { showCopyAllConfirm = false },
            containerColor = Panel,
            title = { Text("Sostituire Voce 2?", color = Color.White) },
            text = {
                Text("Voce 2 ha già una registrazione. Copiando tutta " +
                    "Voce 1 la sostituisci; Annulla take può ripristinarla.",
                    color = Grey)
            },
            confirmButton = {
                TextButton(onClick = { copyAllVoice1ToVoice2() }) {
                    Text("Copia tutta", color = Blue,
                        fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showCopyAllConfirm = false }) {
                    Text("Annulla", color = Grey)
                }
            },
        )
    }
    if (showExport) {
        AlertDialog(
            onDismissRequest = { showExport = false },
            containerColor = Panel,
            title = { Text("Esporta", color = Color.White) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = exportName,
                        onValueChange = {
                            exportName = it.take(80)
                            engine.mix.exportName = exportName
                            autosave()
                        },
                        label = { Text("Nome export", color = Grey) },
                        placeholder = { Text(title, color = Grey) },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    ExportBtn("Salva traccia MP3") { export(mp3 = true, voiceOnly = false) }
                    ExportBtn("Salva traccia WAV") { export(mp3 = false, voiceOnly = false) }
                    ExportBtn("Salva solo voce MP3") { export(mp3 = true, voiceOnly = true) }
                    ExportBtn("Salva solo voce WAV") { export(mp3 = false, voiceOnly = true) }
                    ExportBtn("Condividi traccia MP3") { export(mp3 = true, voiceOnly = false, share = true) }
                    ExportBtn("Condividi traccia WAV") { export(mp3 = false, voiceOnly = false, share = true) }
                    ExportBtn("Esporta per FL Studio ZIP") {
                        showExport = false
                        if (engine.recording || savingTake) {
                            message = "Ferma/salva la registrazione prima dell'export"
                        } else if (engine.totalFrames <= 0) {
                            message = "Niente da esportare: metti un beat o registra"
                        } else runCatching {
                            flStudioLauncher.launch(Logic.sanitizeFileName(
                                exportName.trim().ifBlank { title },
                                "-FL-Studio.zip"))
                        }.onFailure {
                            message = "Nessuna destinazione per lo ZIP: ${it.message}"
                        }
                    }
                    ExportBtn("Backup progetto ZIP") {
                        showExport = false
                        if (engine.recording || savingTake) {
                            message = "Ferma/salva la registrazione prima del backup"
                        } else runCatching {
                            backupLauncher.launch(
                                Logic.sanitizeFileName(title, "-backup.zip"))
                        }.onFailure {
                            message = "Nessuna destinazione per il backup: ${it.message}"
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showExport = false }) {
                    Text("Annulla", color = Grey)
                }
            },
        )
    }
    if (showBeatInfoEdit) {
        var bpmDraft by remember(beatBpm) {
            mutableStateOf(if (beatBpm > 0) beatBpm.toString() else "")
        }
        var keyDraft by remember(beatKey) { mutableStateOf(beatKey) }
        AlertDialog(
            onDismissRequest = { showBeatInfoEdit = false },
            containerColor = Panel,
            title = { Text("BPM e tonalità beat", color = Color.White) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Stima automatica: correggila se sai i valori veri.",
                        color = Grey, fontSize = 13.sp)
                    OutlinedTextField(value = bpmDraft,
                        onValueChange = { bpmDraft = it.filter { c -> c.isDigit() }.take(3) },
                        label = { Text("BPM", color = Grey) }, singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White))
                    OutlinedTextField(value = keyDraft,
                        onValueChange = { keyDraft = it.take(40) },
                        label = { Text("Tonalità", color = Grey) },
                        placeholder = { Text("Es. Mi bemolle minore", color = Grey) },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White))
                    ExportBtn("Ricalcola dal beat") {
                        showBeatInfoEdit = false
                        beatBpm = 0; beatKey = ""
                        analyzeBeat(force = true)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    beatBpm = bpmDraft.toIntOrNull()?.takeIf { it in 40..240 } ?: 0
                    beatKey = keyDraft.trim()
                    engine.mix.beatBpm = beatBpm
                    engine.mix.beatKey = beatKey
                    showBeatInfoEdit = false; autosave()
                }) { Text("Fatto", color = Blue, fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { showBeatInfoEdit = false }) {
                    Text("Annulla", color = Grey)
                }
            },
        )
    }
    if (showTitleEdit) {
        var draft by remember(title) { mutableStateOf(title) }
        AlertDialog(
            onDismissRequest = { showTitleEdit = false },
            containerColor = Panel,
            title = { Text("Titolo", color = Color.White) },
            text = {
                OutlinedTextField(value = draft, onValueChange = { draft = it },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White, unfocusedTextColor = Color.White,
                    ))
            },
            confirmButton = {
                TextButton(onClick = {
                    title = draft.trim().ifBlank { title }
                    showTitleEdit = false; autosave()
                }) { Text("Fatto", color = Blue) }
            },
            dismissButton = {
                TextButton(onClick = { showTitleEdit = false }) {
                    Text("Annulla", color = Grey)
                }
            },
        )
    }
}

private fun copyExportTo(
    context: android.content.Context, scope: CoroutineScope,
    uri: android.net.Uri?, tmp: File?, onDone: (String) -> Unit,
) {
    if (uri == null) { tmp?.delete(); return }
    if (tmp == null || !tmp.isFile) return
    scope.launch {
        runCatching {
            withContext(Dispatchers.IO) {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    tmp.inputStream().buffered().use { it.copyTo(out) }
                } ?: throw IllegalStateException("Destinazione non scrivibile")
            }
        }.onSuccess { tmp.delete(); onDone("Esportato ✓") }
            .onFailure { onDone("Export non riuscito: ${it.message}") }
    }
}



/** Minutaggio preciso sopra ogni voce/beat: tacche + tempo esatto
 *  sulla barra bianca. Trascina la barra bianca col dito (o tocca il
 *  righello) per scegliere il punto preciso; segue lo zoom. */
@Composable
private fun TimeRuler(posMs: Long, durationMs: Long,
                      windowStart: Float, windowSpan: Float,
                      onSeek: ((Float) -> Unit)?) {
    val density = LocalDensity.current.density
    val currentOnSeek by rememberUpdatedState(onSeek)
    Box(Modifier.fillMaxWidth().height(28.dp)
        .semantics { contentDescription =
            "Tempo ${Logic.formatPreciseMs(posMs)}: trascina la barra bianca" }
        .pointerInput(Unit) {
            detectTapGestures { offset ->
                currentOnSeek?.invoke(
                    (offset.x / size.width).coerceIn(0f, 1f))
            }
        }
        .pointerInput(Unit) {
            detectDragGestures(
                onDragStart = { offset ->
                    currentOnSeek?.invoke(
                        (offset.x / size.width).coerceIn(0f, 1f))
                },
                onDrag = { change, _ ->
                    change.consume()
                    currentOnSeek?.invoke(
                        (change.position.x / size.width).coerceIn(0f, 1f))
                },
            )
        }) {
        Canvas(Modifier.fillMaxSize()) {
            if (durationMs <= 0) return@Canvas
            val winMs = durationMs * windowSpan
            val stepMs = when {
                winMs <= 8_000 -> 1_000L
                winMs <= 30_000 -> 5_000L
                winMs <= 120_000 -> 10_000L
                else -> 30_000L
            }
            val startMs = (durationMs * windowStart).toLong()
            val paint = android.graphics.Paint().apply {
                color = android.graphics.Color.rgb(210, 210, 215)
                textSize = 11f * density; isAntiAlias = true
            }
            var t = (startMs / stepMs) * stepMs
            while (t <= startMs + winMs) {
                val frac = (t - startMs).toFloat() / winMs
                if (frac in 0f..1f) {
                    val x = frac * size.width
                    drawLine(Grey.copy(alpha = 0.7f), Offset(x, 0f),
                        Offset(x, 9f), 1.5f)
                    drawContext.canvas.nativeCanvas.drawText(
                        fmtMs(t),
                        (x + 3f).coerceAtMost(size.width - 44f * density),
                        size.height - 3f, paint)
                }
                t += stepMs
            }
            // Barra bianca + tempo preciso (decimi) ben visibile.
            val px = ((posMs.toFloat() / durationMs) - windowStart) / windowSpan
            if (px in 0f..1f) {
                val x = px * size.width
                drawLine(Color.White, Offset(x, 0f),
                    Offset(x, size.height), 3f)
                val label = Logic.formatPreciseMs(posMs)
                val bold = android.graphics.Paint().apply {
                    color = android.graphics.Color.BLACK
                    textSize = 12f * density; isAntiAlias = true
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                }
                val tw = bold.measureText(label)
                val lx = (x - tw / 2 - 5f * density)
                    .coerceIn(0f, max(0f, size.width - tw - 10f * density))
                drawRect(Color.White, Offset(lx, 10f * density),
                    androidx.compose.ui.geometry.Size(
                        tw + 10f * density, 16f * density))
                drawContext.canvas.nativeCanvas.drawText(
                    label, lx + 5f * density, 22f * density, bold)
            }
        }
    }
}

@Composable
private fun LyricsPane(lyrics: String, modifier: Modifier,
                       expanded: Boolean = false,
                       onToggleExpanded: (() -> Unit)? = null) {
    // Testo ZENO grande, scorribile, non modificabile. Con ⛶ copre
    // tutta la pagina restante sotto, restano solo i tasti in basso.
    Column(modifier.clip(RoundedCornerShape(12.dp)).background(Panel)
        .border(1.dp, Panel2, RoundedCornerShape(12.dp))) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 10.dp,
            top = 8.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text("Testo", color = Color.White, fontSize = 15.sp,
                fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            Text(if (expanded) "✓ Riduci" else "⛶ Espandi",
                color = Color.Black, fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.clip(RoundedCornerShape(50))
                    .background(Blue)
                    .semantics {
                        contentDescription = if (expanded)
                            "Riduci testo" else "Espandi testo a tutta pagina"
                        role = Role.Button
                    }
                    .clickable { onToggleExpanded?.invoke() }
                    .padding(horizontal = 16.dp, vertical = 11.dp))
        }
        Text(
            text = lyrics.ifBlank {
                "Scegli un progetto da ZENO: il testo comparirà qui."
            },
            color = if (lyrics.isBlank()) Grey else Color.White,
            fontSize = if (expanded) 23.sp else 20.sp,
            lineHeight = if (expanded) 34.sp else 30.sp,
            modifier = Modifier.fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 10.dp),
        )
    }
}

@Composable
private fun ExportBtn(label: String, onClick: () -> Unit) {
    Text(label, color = Color.White, fontSize = 15.sp,
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
            .background(Panel2).clickable { onClick() }.padding(14.dp))
}

@Composable
fun SmallBtn(label: String, onClick: () -> Unit) {
    Text(label, color = Color.White, fontSize = 13.sp,
        modifier = Modifier.clip(RoundedCornerShape(50)).background(Panel2)
            .clickable { onClick() }.padding(horizontal = 15.dp, vertical = 11.dp))
}

@Composable
private fun MixSlider(label: String, value: Float, onValue: (Float) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = Color.White, fontSize = 13.sp,
            modifier = Modifier.width(150.dp), maxLines = 1,
            overflow = TextOverflow.Ellipsis)
        Slider(value = value.coerceIn(0f, 150f), onValueChange = onValue,
            valueRange = 0f..150f, modifier = Modifier.weight(1f))
        Text("${value.toInt()}", color = Grey, fontSize = 13.sp,
            modifier = Modifier.width(36.dp))
    }
}

@Composable
fun LaneRow(
    name: String, peaks: List<Float>, selected: Boolean, muted: Boolean,
    solo: Boolean = false,
    locked: Boolean = false,
    isBeat: Boolean = false, progress: Float,
    onSelect: () -> Unit, onSeek: (Float) -> Unit, onMute: () -> Unit,
    onTap: ((Float) -> Unit)? = null,
    windowStart: Float = 0f, windowSpan: Float = 1f,
    durationMs: Long = 0L, posMs: Long = 0L,
    expanded: Boolean = false,
    onExpand: (() -> Unit)? = null,
    segments: List<Logic.Segment> = emptyList(),
    onZoom: ((Float, Float) -> Unit)? = null,
    onScroll: ((Float) -> Unit)? = null,
    onLock: (() -> Unit)? = null,
    onSolo: (() -> Unit)? = null,
) {
    val density = LocalDensity.current.density
    val currentOnSeek by rememberUpdatedState(onSeek)
    val currentOnTap by rememberUpdatedState(onTap)
    val currentOnZoom by rememberUpdatedState(onZoom)
    val currentOnScroll by rememberUpdatedState(onScroll)
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)
        .clip(RoundedCornerShape(12.dp))
        .background(if (locked) Color(0xFF1B2410)
            else if (selected) Color(0xFF2A2E33) else Panel)
        .clickable { onSelect() }.padding(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(name, color = Color.White, fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (!isBeat) {
                Text(if (locked) "🔒" else "🔓 Blocca",
                    color = if (locked) Lime else Grey, fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clip(RoundedCornerShape(50))
                        .background(Panel2)
                        .clickable { onLock?.invoke() }
                        .padding(horizontal = 12.dp, vertical = 9.dp))
                Text(if (solo) "Solo ✓" else "Solo",
                    color = if (solo) Lime else Grey, fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clip(RoundedCornerShape(50))
                        .background(Panel2)
                        .clickable { onSolo?.invoke() }
                        .padding(horizontal = 12.dp, vertical = 9.dp))
                Text(if (muted) "Muto" else "Mute",
                    color = if (muted) Red else Grey, fontSize = 12.sp,
                    modifier = Modifier.clickable { onMute() }
                        .padding(horizontal = 12.dp, vertical = 9.dp))
            } else {
                Text(if (muted) "Muto" else "Mute",
                    color = if (muted) Red else Grey, fontSize = 12.sp,
                    modifier = Modifier.clickable { onMute() }
                        .padding(horizontal = 12.dp, vertical = 9.dp))
            }
            if (!isBeat) Text(if (expanded) "✓ Riduci" else "⛶ Espandi",
                color = Color.Black, fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.clip(RoundedCornerShape(50))
                    .background(Lime)
                    .semantics {
                        contentDescription = if (expanded)
                            "Riduci $name" else "Espandi $name"
                        role = Role.Button
                    }
                    .clickable { onExpand?.invoke() }
                    .padding(horizontal = 12.dp, vertical = 9.dp))
        }
        // Minutaggio preciso sopra la casella, barra bianca muovibile.
        TimeRuler(posMs, durationMs, windowStart, windowSpan) { f ->
            currentOnSeek(f)
        }
        Box(Modifier.fillMaxWidth().height(if (expanded) 210.dp else 84.dp)
            .pointerInput(Unit) {
                // Un solo recognizer evita che tap e trasformazione si
                // consumino a vicenda gli eventi: tap = selezione/seek,
                // trascinamento orizzontale = scroll, due dita = zoom.
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    var horizontalTravel = 0f
                    var dragged = false
                    var multiTouch = false
                    do {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.size >= 2) {
                            multiTouch = true
                            val zoomChange = event.calculateZoom()
                            val centroid = event.calculateCentroid(useCurrent = true)
                            val pan = event.calculatePan()
                            if (zoomChange > 1.005f || zoomChange < 0.995f) {
                                currentOnZoom?.invoke(zoomChange,
                                    (centroid.x / size.width).coerceIn(0f, 1f))
                            }
                            if (kotlin.math.abs(pan.x) > 0.5f) {
                                currentOnScroll?.invoke(pan.x / size.width)
                            }
                            event.changes.forEach { it.consume() }
                        } else if (pressed.size == 1 && !multiTouch) {
                            val change = pressed.first()
                            val delta = change.position - change.previousPosition
                            horizontalTravel += delta.x
                            if (!dragged &&
                                kotlin.math.abs(horizontalTravel) > viewConfiguration.touchSlop) {
                                dragged = true
                            }
                            if (dragged) {
                                currentOnScroll?.invoke(delta.x / size.width)
                                change.consume()
                            }
                        }
                    } while (event.changes.any { it.pressed })
                    if (!dragged && !multiTouch) {
                        val f = (down.position.x / size.width).coerceIn(0f, 1f)
                        val tap = currentOnTap
                        if (tap != null) tap(f) else currentOnSeek(f)
                    }
                }
            }) {
            Canvas(Modifier.fillMaxSize()) {
                val midY = size.height / 2
                // Segmenti registrati evidenziati al loro punto esatto.
                if (durationMs > 0) {
                    val totalF = durationMs * Logic.SAMPLE_RATE / 1000f
                    val paint = android.graphics.Paint().apply {
                        color = android.graphics.Color.rgb(183, 240, 74)
                        textSize = 10f * density
                        isAntiAlias = true
                    }
                    segments.forEach { seg ->
                        val a = ((seg.start / totalF) - windowStart) /
                            windowSpan
                        val b = ((seg.end / totalF) - windowStart) /
                            windowSpan
                        if (b > 0f && a < 1f) {
                            val x0 = a.coerceIn(0f, 1f) * size.width
                            val x1 = b.coerceIn(0f, 1f) * size.width
                            drawRect(Lime.copy(alpha = 0.14f),
                                Offset(x0, 0f),
                                androidx.compose.ui.geometry.Size(
                                    max(2f, x1 - x0), size.height))
                            drawLine(Lime, Offset(x0, 0f),
                                Offset(x0, size.height), 2f)
                            drawLine(Lime, Offset(x1, 0f),
                                Offset(x1, size.height), 2f)
                            drawContext.canvas.nativeCanvas.drawText(
                                fmtMs(seg.start * 1000 / Logic.SAMPLE_RATE),
                                (x0 + 3f).coerceAtMost(size.width - 42f * density),
                                14f * density, paint)
                        }
                    }
                }
                if (peaks.isEmpty() || peaks.all { it <= 0f }) {
                    drawLine(Grey.copy(alpha = 0.4f), Offset(0f, midY),
                        Offset(size.width, midY), 2f)
                } else {
                    val step = size.width / peaks.size
                    peaks.forEachIndexed { i, peak ->
                        val h = max(2f, peak.coerceIn(0f, 1f) * size.height)
                        drawLine(
                            if (isBeat) Grey else Lime,
                            Offset(i * step + step / 2, midY - h / 2),
                            Offset(i * step + step / 2, midY + h / 2),
                            max(1.5f, step * 0.6f),
                        )
                    }
                }
                val px = (progress - windowStart) / windowSpan
                if (px in 0f..1f) {
                    val x = px * size.width
                    drawLine(Color.White, Offset(x, 0f),
                        Offset(x, size.height), 3.5f)
                }
            }
        }
    }
}
