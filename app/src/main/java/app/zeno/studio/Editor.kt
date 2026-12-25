package app.zeno.studio

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max

private val Bg = Color(0xFF000000)
private val Panel = Color(0xFF1C1C1E)
private val Panel2 = Color(0xFF2C2C2E)
private val Blue = Color(0xFF2E7CF6)
private val Red = Color(0xFFE5484D)
private val Grey = Color(0xFF9A9AA0)
private val Lime = Color(0xFFB7F04A)

val LAYER_NAMES = listOf("Lead", "Doppia", "Sporche")

/**
 * Editor semplice tipo Voloco nel posizionamento: barra Lyrics/Wave in
 * alto, lane al centro, record rosso tondo in basso. Niente cerchi
 * plugin, niente effetti: solo layer, volumi, mute, monitor pulito.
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
    var lyrics by remember(project.id) { mutableStateOf("") }
    var beatName by remember(project.id) { mutableStateOf(project.beatName) }
    var tab by remember { mutableIntStateOf(1) } // 0 Lyrics, 1 Pezzi, 2 Wave
    var pieceSize by remember { mutableStateOf(Logic.PieceSize.QUATTRO_BARRE) }
    var selectedPiece by remember { mutableIntStateOf(0) }
    var pendingPiece by remember { mutableStateOf<Logic.Piece?>(null) }
    var advanceToPiece by remember { mutableIntStateOf(-1) }
    var listenUntilMs by remember { mutableLongStateOf(-1L) }
    var selectedLayer by remember { mutableIntStateOf(0) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf("Carico…") }
    var loaded by remember { mutableStateOf(false) }
    var tick by remember { mutableLongStateOf(0L) }
    var dataTick by remember { mutableIntStateOf(0) }
    var hasUndo by remember { mutableStateOf(false) }
    var showExport by remember { mutableStateOf(false) }
    var showTitleEdit by remember { mutableStateOf(false) }
    var exportTemp by remember { mutableStateOf<File?>(null) }
    var exportProgress by remember { mutableFloatStateOf(-1f) }
    var pendingBack by remember { mutableStateOf(false) }
    // Specchi UI delle impostazioni mix (engine.mix è la fonte audio)
    var beatVol by remember { mutableFloatStateOf(100f) }
    var layerVol by remember { mutableFloatStateOf(100f) }
    var monitorVol by remember { mutableFloatStateOf(80f) }
    var monitorOn by remember { mutableStateOf(true) }
    var countIn by remember { mutableStateOf(true) }
    var saveJob by remember { mutableStateOf<Job?>(null) }
    var savingTake by remember { mutableStateOf(false) }
    var exportRunning by remember { mutableStateOf(false) }
    var pendingRecordAfterPermission by remember { mutableStateOf(false) }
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
        saveJob?.cancel()
        saveJob = appScope.launch {
            delay(500)
            store.saveAsync(project, mixSnapshot)
        }
    }
    fun saveNowAsync() {
        if (!loaded) return
        saveJob?.cancel(); syncProject(); store.saveAsync(project, engine.mix)
    }
    fun requestBack() {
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
            saveNowAsync(); engine.pause(); onBack()
        }
    }
    BackHandler { requestBack() }

    // Caricamento progetto tutto su IO: testo, mix, layer, beat decodificato.
    LaunchedEffect(project.id) {
        busy = "Carico…"; loaded = false
        engine.activeProjectId = project.id
        val error = withContext(Dispatchers.IO) {
            var err = ""
            val full = runCatching { store.load(project.id) }.getOrNull()
            if (full == null) {
                err = "Progetto non trovato"
            } else {
                // Tutto in locale prima: se nel frattempo si apre un altro
                // progetto, questo caricamento non deve toccare il motore.
                val mixLocal = MixSettings()
                store.loadMix(project.id, mixLocal)
                val layersLocal = arrayOfNulls<ShortArray>(Logic.LAYERS)
                val peaksLocal = arrayOfNulls<List<Float>>(Logic.LAYERS)
                for (i in 0 until Logic.LAYERS) {
                    val f = store.layerFile(project.id, i)
                    val data = if (f.isFile) runCatching { Wav.readMono(f) }
                        .getOrDefault(ShortArray(0)).takeIf { it.isNotEmpty() }
                        else null
                    layersLocal[i] = data
                    peaksLocal[i] = data?.let { Logic.peaks(it, 120, stereo = false) }
                }
                var beatLocal: BeatPcm? = null
                val bf = store.beatFile(project.id)
                if (bf.isFile && bf.length() > 0) {
                    runCatching { beatLocal = BeatDecoder.decode(bf, full.beatName) }
                        .onFailure { err = "Beat non leggibile: ${it.message}" }
                }
                if (engine.activeProjectId == project.id) {
                    engine.mix.copyFrom(mixLocal)
                    engine.beat = beatLocal
                    for (i in 0 until Logic.LAYERS) {
                        engine.layers[i] = layersLocal[i]
                        engine.layerPeaks[i] = peaksLocal[i]
                    }
                    engine.seekMs(0)
                    withContext(Dispatchers.Main) {
                        title = full.title; lyrics = full.lyrics
                        beatName = full.beatName
                    }
                }
            }
            err
        }
        if (engine.activeProjectId != project.id) return@LaunchedEffect
        if (error == "Progetto non trovato") {
            message = error; busy = ""; return@LaunchedEffect
        }
        selectedLayer = engine.mix.selectedLayer
        beatVol = engine.mix.beatVol
        layerVol = engine.mix.layerVol[selectedLayer]
        monitorVol = engine.mix.monitorVol
        monitorOn = engine.mix.monitorOn
        countIn = engine.mix.countIn
        pieceSize = Logic.PieceSize.entries
            .getOrElse(engine.mix.pieceSizeOrdinal) { Logic.PieceSize.QUATTRO_BARRE }
        selectedPiece = engine.mix.selectedPiece
        hasUndo = withContext(Dispatchers.IO) { store.hasUndo(project.id, selectedLayer) }
        if (error.isNotBlank()) message = error
        dataTick++; loaded = true; busy = ""
    }

    val activity = context as? android.app.Activity
    LaunchedEffect(engine.recording, tick) {
        if (engine.recording) {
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
            val pieceAtStop = pendingPiece
            val endPos = engine.positionFrames
            savingTake = true
            appScope.launch(Dispatchers.IO) {
                var failure: String? = null
                try {
                    if (samples.isNotEmpty() && layer in 0 until Logic.LAYERS) {
                        // Base dal file se il motore è già passato a un
                        // altro progetto: il take va nel suo progetto vero.
                        val stillActive = engine.activeProjectId == project.id
                        val base = if (stillActive) engine.layers[layer]
                            else runCatching {
                                Wav.readMono(store.layerFile(project.id, layer))
                            }.getOrDefault(ShortArray(0)).takeIf { it.isNotEmpty() }
                        store.stashUndo(project.id, layer, base)
                        val merged = if (pieceAtStop != null) {
                            // Solo dentro il pezzo, dai primi campioni:
                            // l'eccesso è coda di stop, non anticipo.
                            Logic.mergePiece(base, pieceAtStop.startFrame,
                                pieceAtStop.endFrame, samples)
                        } else Logic.mergeTake(base, start, samples)
                        Wav.writeMono(store.layerFile(project.id, layer), merged)
                        if (engine.activeProjectId == project.id) {
                            engine.layers[layer] = merged
                            engine.layerPeaks[layer] =
                                Logic.peaks(merged, 120, stereo = false)
                        }
                    }
                } catch (e: Exception) {
                    failure = e.message
                }
                withContext(Dispatchers.Main) {
                    savingTake = false
                    engine.takeSaving = false
                    if (failure != null) {
                        message = "Take non salvato: $failure"
                    } else if (pieceAtStop != null && samples.isNotEmpty() &&
                        !pendingBack && engine.activeProjectId == project.id) {
                        // Pezzo finito tutto: passa al prossimo da solo.
                        // Stop a mano prima: resta qui per Ascolta/Rifai.
                        if (endPos >= pieceAtStop.endFrame - 4800) {
                            advanceToPiece = pieceAtStop.index + 1
                        } else {
                            message = "Pezzo fermato: Ascolta, Rifai o Pezzo ›"
                        }
                    }
                    if (pendingPiece === pieceAtStop) pendingPiece = null
                    if (layer == selectedLayer) hasUndo = samples.isNotEmpty()
                    dataTick++; tick = System.currentTimeMillis()
                    if (busy == "Salvo il take…") busy = ""
                    if (pendingBack) {
                        pendingBack = false; saveNowAsync(); onBack()
                    }
                }
            }
        }
        engine.onPlaybackEnded = { tick = System.currentTimeMillis() }
        onDispose {
            alive = false
            // La callback resta finché un take è in chiusura (appScope la
            // completa comunque); si stacca solo da fermo.
            if (!engine.recording && !engine.takeSaving) {
                engine.onRecordingStopped = null
            }
            engine.onPlaybackEnded = null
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
                        if (engine.activeProjectId == project.id) {
                            engine.beat = decoded
                        }
                    } finally {
                        tmpBeat.delete()
                    }
                    name
                }
            }.onSuccess { name ->
                if (alive && engine.activeProjectId == project.id) {
                    beatName = name; dataTick++; message = ""; autosave()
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
                    if (alive && engine.activeProjectId == project.id) {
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
    fun export(mp3: Boolean, voiceOnly: Boolean) {
        showExport = false
        if (exportRunning || engine.recording || savingTake) return
        if (voiceOnly && engine.layers.indices.none {
                engine.layers[it] != null && !engine.mix.layerMute[it]
            }) {
            message = "Niente voce da esportare: registra o togli il mute"
            return
        }
        exportRunning = true
        appScope.launch {
            busy = if (mp3) "Preparo MP3…" else "Preparo WAV…"
            exportProgress = 0f
            runCatching {
                withContext(Dispatchers.Default) {
                    val tmp = File(context.cacheDir,
                        (if (voiceOnly) "voce" else "traccia") + "-" +
                            System.nanoTime() + if (mp3) ".mp3" else ".wav")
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
                    val name = Logic.sanitizeFileName(title,
                        (if (voiceOnly) "-voce" else "") + if (mp3) ".mp3" else ".wav")
                    runCatching {
                        if (mp3) exportMp3Launcher.launch(name)
                        else exportWavLauncher.launch(name)
                    }.onFailure {
                        message = "Nessuna app per salvare il file"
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
    val durForPieces = engine.durationMs()
    val pieces = remember(lyrics, pieceSize, durForPieces) {
        val bars = lyrics.lines().count { it.isNotBlank() }
        val total = if (durForPieces > 0) durForPieces * Logic.SAMPLE_RATE / 1000
            else max(8L, bars * 4L) * Logic.SAMPLE_RATE
        Logic.pieces(lyrics, pieceSize, total)
    }
    fun selectPiece(index: Int) {
        if (pieces.isEmpty() || savingTake) return
        selectedPiece = index.coerceIn(0, pieces.lastIndex)
        engine.mix.selectedPiece = selectedPiece
        listenUntilMs = -1L
        autosave()
        if (!engine.recording) {
            engine.pause()
            engine.seekMs(pieces[selectedPiece].startFrame * 1000 / Logic.SAMPLE_RATE)
            tick = System.currentTimeMillis()
        }
    }
    LaunchedEffect(advanceToPiece, pieces.size) {
        if (advanceToPiece >= 0) {
            if (advanceToPiece <= pieces.lastIndex) {
                selectPiece(advanceToPiece)
                message = "Pezzo fatto ✓ Ora: ${pieces[advanceToPiece].title}"
            } else message = "Ultimo pezzo fatto ✓"
            advanceToPiece = -1
        }
    }
    LaunchedEffect(pieces.size) {
        if (selectedPiece > pieces.lastIndex) selectedPiece = max(0, pieces.lastIndex)
    }
    fun toggleRecord() {
        if (!loaded || busy.isNotBlank() || savingTake) return
        if (engine.recording) { engine.stopRecording(); return }
        // Ricontrollato ogni volta: permesso dato dalle impostazioni ok.
        micGranted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!micGranted) {
            pendingRecordAfterPermission = true
            runCatching { micLauncher.launch(Manifest.permission.RECORD_AUDIO) }
            return
        }
        listenUntilMs = -1L
        engine.mix.selectedLayer = selectedLayer
        val piece = if (tab == 1) pieces.getOrNull(selectedPiece) else null
        if (piece != null) {
            engine.pause()
            engine.seekMs(piece.startFrame * 1000 / Logic.SAMPLE_RATE)
            pendingPiece = piece
        }
        val prevCountIn = engine.mix.countIn
        if (piece != null) engine.mix.countIn = true // a pezzi: conto sempre
        val started = engine.startRecording(selectedLayer,
            piece?.endFrame ?: Long.MAX_VALUE)
        engine.mix.countIn = prevCountIn
        if (started) autosave()
        if (!started) {
            pendingPiece = null
            message = engine.lastError.ifBlank { "Microfono non disponibile" }
        } else {
            message = if (monitorOn && !engine.wiredHeadphones())
                "Monitor spento: metti cuffie cablate" else ""
            tick = System.currentTimeMillis()
        }
    }
    LaunchedEffect(micGranted, pendingRecordAfterPermission) {
        if (micGranted && pendingRecordAfterPermission) {
            pendingRecordAfterPermission = false
            toggleRecord()
        }
    }
    fun selectLayer(layer: Int) {
        selectedLayer = layer
        engine.mix.selectedLayer = layer
        layerVol = engine.mix.layerVol[layer]
        appScope.launch(Dispatchers.IO) {
            val undo = store.hasUndo(project.id, layer)
            withContext(Dispatchers.Main) { hasUndo = undo }
        }
        autosave()
    }

    val posMs = engine.positionMs(); val durMs = engine.durationMs()
    val progress = if (durMs > 0) (posMs.toFloat() / durMs).coerceIn(0f, 1f) else 0f
    @Suppress("UNUSED_EXPRESSION") tick
    @Suppress("UNUSED_EXPRESSION") dataTick
    val countLeft = engine.countInLeft()
    LaunchedEffect(tick) {
        if (listenUntilMs > 0 && !engine.recording &&
            engine.positionMs() >= listenUntilMs) {
            engine.pause(); listenUntilMs = -1L
            pieces.getOrNull(selectedPiece)?.let {
                engine.seekMs(it.startFrame * 1000 / Logic.SAMPLE_RATE)
            }
        }
    }

    Box(Modifier.fillMaxSize().background(Bg)) {
        Column(Modifier.fillMaxSize()) {
            // Barra alta: indietro, Lyrics|Wave, Beat/Testo
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text("‹", color = Color.White, fontSize = 30.sp,
                    modifier = Modifier.clickable { requestBack() }.padding(end = 10.dp))
                Row(Modifier.clip(RoundedCornerShape(50)).background(Panel2)) {
                    listOf(0 to "Lyrics", 1 to "Pezzi", 2 to "Wave").forEach { (v, label) ->
                        Text(label, color = if (tab == v) Color.White else Grey,
                            fontSize = 14.sp,
                            modifier = Modifier.clip(RoundedCornerShape(50))
                                .background(if (tab == v) Blue else Color.Transparent)
                                .clickable { if (!engine.recording) tab = v }
                                .padding(horizontal = 14.dp, vertical = 7.dp))
                    }
                }
                Spacer(Modifier.weight(1f))
                SmallBtn("Beat") {
                    if (!engine.recording && loaded) runCatching {
                        beatLauncher.launch(arrayOf("audio/*"))
                    }.onFailure { message = "Nessuna app per scegliere il beat" }
                }
                Spacer(Modifier.width(6.dp))
                SmallBtn("Testo") {
                    if (!engine.recording && loaded) runCatching {
                        textLauncher.launch(arrayOf("text/plain", "text/*"))
                    }.onFailure { message = "Nessuna app per scegliere il testo" }
                }
            }
            Text(title, color = Color.White, fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold, maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 16.dp)
                    .clickable { showTitleEdit = true })
            Text(
                "${fmtMs(posMs)} / ${fmtMs(durMs)}" +
                    (if (beatName.isNotBlank()) " · $beatName" else "") +
                    if (engine.recording) " · ● REC ${LAYER_NAMES[selectedLayer]}" else "",
                color = if (engine.recording) Red else Grey, fontSize = 13.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
            )
            // Layer sempre visibili: il record va su quello scelto
            Row(Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                LAYER_NAMES.forEachIndexed { i, name ->
                    Text(name + if (engine.mix.layerMute[i] == true) " · muto" else "",
                        color = if (selectedLayer == i) Color.Black else Color.White,
                        fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clip(RoundedCornerShape(50))
                            .background(if (selectedLayer == i) Lime else Panel2)
                            .clickable { if (!engine.recording) selectLayer(i) }
                            .padding(horizontal = 14.dp, vertical = 7.dp))
                }
            }

            if (tab == 0) {
                LyricsPane(lyrics, Modifier.fillMaxWidth().weight(1f).padding(12.dp)) {
                    lyrics = it; autosave()
                }
            } else if (tab == 1) {
                PiecesPane(
                    pieces = pieces, selected = selectedPiece,
                    layerData = engine.layers[selectedLayer],
                    layerName = LAYER_NAMES[selectedLayer],
                    dataTick = dataTick, recording = engine.recording,
                    pieceSize = pieceSize,
                    onSize = {
                        if (!engine.recording && !savingTake) {
                            pieceSize = it; selectedPiece = 0
                            engine.mix.pieceSizeOrdinal = it.ordinal
                            engine.mix.selectedPiece = 0
                            autosave()
                        }
                    },
                    onSelect = { selectPiece(it) },
                    onPrev = { selectPiece(selectedPiece - 1) },
                    onNext = { selectPiece(selectedPiece + 1) },
                    onRedo = { if (!engine.recording) toggleRecord() },
                    onListen = {
                        if (!engine.recording) pieces.getOrNull(selectedPiece)?.let { pc ->
                            engine.seekMs(pc.startFrame * 1000 / Logic.SAMPLE_RATE)
                            listenUntilMs = pc.endFrame * 1000 / Logic.SAMPLE_RATE
                            engine.play(); tick = System.currentTimeMillis()
                        }
                    },
                    onRecordStop = { toggleRecord() },
                    modifier = Modifier.fillMaxWidth().weight(1f).padding(horizontal = 12.dp),
                )
            } else {
                Column(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 12.dp)
                    .verticalScroll(rememberScrollState())) {
                    for (layer in 0 until Logic.LAYERS) {
                        LaneRow(
                            name = LAYER_NAMES[layer],
                            peaks = engine.layerPeaks[layer] ?: emptyList(),
                            selected = selectedLayer == layer,
                            muted = engine.mix.layerMute[layer],
                            progress = progress,
                            onSelect = { if (!engine.recording) selectLayer(layer) },
                            onSeek = { if (!engine.recording) engine.seekMs((it * durMs).toLong()) },
                            onMute = {
                                engine.mix.layerMute[layer] = !engine.mix.layerMute[layer]
                                dataTick++; autosave()
                            },
                        )
                    }
                    LaneRow(
                        name = "Beat" + if (beatName.isNotBlank()) " · $beatName" else "",
                        peaks = engine.beat?.peaks ?: emptyList(),
                        selected = false, muted = false, isBeat = true,
                        progress = progress,
                        onSelect = {},
                        onSeek = { if (!engine.recording) engine.seekMs((it * durMs).toLong()) },
                        onMute = {},
                    )
                    Row(Modifier.padding(vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SmallBtn("Elimina take") {
                            if (!engine.recording && !savingTake && busy.isBlank() &&
                                engine.layers[selectedLayer] != null) {
                                val layer = selectedLayer
                                val previous = engine.layers[layer]
                                busy = "Elimino…"
                                appScope.launch(Dispatchers.IO) {
                                    runCatching {
                                        store.stashUndo(project.id, layer, previous)
                                        store.layerFile(project.id, layer).delete()
                                    }
                                    withContext(Dispatchers.Main) {
                                        if (engine.activeProjectId == project.id) {
                                            engine.layers[layer] = null
                                            engine.layerPeaks[layer] = null
                                            hasUndo = true; dataTick++
                                        }
                                        busy = ""
                                    }
                                }
                            }
                        }
                        if (hasUndo) SmallBtn("Annulla take") {
                            if (!engine.recording && !savingTake && busy.isBlank()) {
                                val layer = selectedLayer
                                busy = "Annullo…"
                                appScope.launch(Dispatchers.IO) {
                                    val restored = runCatching {
                                        store.applyUndo(project.id, layer)
                                    }.getOrNull()
                                    withContext(Dispatchers.Main) {
                                        if (engine.activeProjectId == project.id) {
                                            engine.layers[layer] = restored
                                            engine.layerPeaks[layer] = restored?.let {
                                                Logic.peaks(it, 120, stereo = false)
                                            }
                                            hasUndo = false; dataTick++
                                        }
                                        busy = ""
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Mix: solo volumi. Beat, layer scelto, monitor pulito.
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                .clip(RoundedCornerShape(14.dp)).background(Panel).padding(12.dp)) {
                MixSlider("Volume beat", beatVol) {
                    beatVol = it; engine.mix.beatVol = it; autosave()
                }
                MixSlider("Volume ${LAYER_NAMES[selectedLayer]}", layerVol) {
                    layerVol = it; engine.mix.layerVol[selectedLayer] = it; autosave()
                }
                MixSlider("Monitor cuffie", monitorVol) {
                    monitorVol = it; engine.mix.monitorVol = it; autosave()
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
            Text(
                "Monitor voce pulita, latenza stimata ~${lat.estimatedMonitorMs.toInt()} ms" +
                    " · cuffie cablate: ${if (lat.wiredHeadphones) "sì" else "no"}" +
                    " · underrun ${lat.underruns}",
                color = Grey, fontSize = 11.sp,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            if (engine.recording) {
                LinearProgressIndicator(
                    progress = { engine.inputLevel.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    color = if (engine.inputLevel > 0.9f) Red else Lime,
                    trackColor = Panel2,
                )
            }

            // Barra bassa: monitor, conto, record, play, inizio, export
            Row(Modifier.fillMaxWidth().padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("🎧", fontSize = 20.sp,
                        modifier = Modifier.clip(CircleShape)
                            .background(if (monitorOn) Blue else Panel2)
                            .clickable {
                                monitorOn = !monitorOn
                                engine.mix.monitorOn = monitorOn; autosave()
                            }.padding(10.dp))
                    Text(if (monitorOn) "Monitor" else "Muto", color = Grey, fontSize = 10.sp)
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("3·2·1", color = Color.White, fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.clip(CircleShape)
                            .background(if (countIn) Blue else Panel2)
                            .clickable {
                                if (!engine.recording) {
                                    countIn = !countIn
                                    engine.mix.countIn = countIn; autosave()
                                }
                            }.padding(horizontal = 10.dp, vertical = 12.dp))
                    Text("Conto", color = Grey, fontSize = 10.sp)
                }
                Box(
                    Modifier.size(68.dp).clip(CircleShape).background(Red)
                        .border(3.dp, Color.White, CircleShape)
                        .clickable { toggleRecord() },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(if (engine.recording) "■" else "●",
                        color = Color.White, fontSize = 26.sp)
                }
                Text(if (engine.playing && !engine.recording) "❚❚" else "▶",
                    color = Color.White, fontSize = 24.sp,
                    modifier = Modifier.clip(CircleShape).background(Panel2)
                        .clickable {
                            if (!loaded || engine.recording) return@clickable
                            listenUntilMs = -1L
                            if (engine.playing) engine.pause()
                            else if (engine.totalFrames > 0) engine.play()
                            else message = "Metti un beat o registra prima"
                            tick = System.currentTimeMillis()
                        }.padding(horizontal = 16.dp, vertical = 10.dp))
                Text("⏮", color = Color.White, fontSize = 20.sp,
                    modifier = Modifier.clip(CircleShape).background(Panel2)
                        .clickable {
                            if (!engine.recording) {
                                listenUntilMs = -1L
                                engine.pause(); engine.seekMs(0)
                                tick = System.currentTimeMillis()
                            }
                        }.padding(horizontal = 12.dp, vertical = 10.dp))
                Button(
                    onClick = {
                        if (!engine.recording && busy.isBlank()) showExport = true
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Blue),
                ) { Text("Esporta", fontSize = 13.sp) }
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

    if (showExport) {
        AlertDialog(
            onDismissRequest = { showExport = false },
            containerColor = Panel,
            title = { Text("Esporta", color = Color.White) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ExportBtn("Traccia completa MP3") { export(mp3 = true, voiceOnly = false) }
                    ExportBtn("Traccia completa WAV") { export(mp3 = false, voiceOnly = false) }
                    ExportBtn("Solo voce MP3") { export(mp3 = true, voiceOnly = true) }
                    ExportBtn("Solo voce WAV") { export(mp3 = false, voiceOnly = true) }
                }
            },
            confirmButton = {
                TextButton(onClick = { showExport = false }) {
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
    if (uri == null || tmp == null || !tmp.isFile) return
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

@Composable
private fun LyricsPane(lyrics: String, modifier: Modifier, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = lyrics, onValueChange = onChange,
        placeholder = { Text("Importa il testo da ZENO o scrivilo qui", color = Grey) },
        modifier = modifier,
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = Color.White, unfocusedTextColor = Color.White,
            focusedBorderColor = Panel2, unfocusedBorderColor = Panel2,
            focusedContainerColor = Panel, unfocusedContainerColor = Panel,
        ),
        textStyle = LocalTextStyle.current.copy(fontSize = 18.sp, lineHeight = 26.sp),
    )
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
            .clickable { onClick() }.padding(horizontal = 12.dp, vertical = 7.dp))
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
    isBeat: Boolean = false, progress: Float,
    onSelect: () -> Unit, onSeek: (Float) -> Unit, onMute: () -> Unit,
) {
    val currentOnSeek by rememberUpdatedState(onSeek)
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)
        .clip(RoundedCornerShape(12.dp))
        .background(if (selected) Color(0xFF14335F) else Panel)
        .clickable { onSelect() }.padding(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(name, color = Color.White, fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (!isBeat) {
                Text(if (muted) "Muto" else "Mute",
                    color = if (muted) Red else Grey, fontSize = 12.sp,
                    modifier = Modifier.clickable { onMute() }
                        .padding(horizontal = 8.dp, vertical = 4.dp))
            } else {
                Text("beat", color = Grey, fontSize = 11.sp)
            }
        }
        Box(Modifier.fillMaxWidth().height(44.dp)
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    currentOnSeek((offset.x / size.width).coerceIn(0f, 1f))
                }
            }) {
            Canvas(Modifier.fillMaxSize()) {
                val midY = size.height / 2
                if (peaks.isEmpty()) {
                    drawLine(Grey.copy(alpha = 0.4f), Offset(0f, midY),
                        Offset(size.width, midY), 2f)
                } else {
                    val step = size.width / peaks.size
                    peaks.forEachIndexed { i, peak ->
                        val h = max(2f, peak * size.height)
                        drawLine(
                            if (isBeat) Grey else Blue,
                            Offset(i * step + step / 2, midY - h / 2),
                            Offset(i * step + step / 2, midY + h / 2),
                            max(1.5f, step * 0.6f),
                        )
                    }
                }
                val x = progress * size.width
                drawLine(Color.White, Offset(x, 0f), Offset(x, size.height), 2.5f)
            }
        }
    }
}


@Composable
private fun PiecesPane(
    pieces: List<Logic.Piece>, selected: Int, layerData: ShortArray?,
    layerName: String,
    dataTick: Int, recording: Boolean, pieceSize: Logic.PieceSize,
    onSize: (Logic.PieceSize) -> Unit, onSelect: (Int) -> Unit,
    onPrev: () -> Unit, onNext: () -> Unit, onRedo: () -> Unit,
    onListen: () -> Unit,
    onRecordStop: () -> Unit, modifier: Modifier,
) {
    val done = remember(dataTick, layerData, pieces) {
        pieces.map { Logic.rangeHasAudio(layerData, it.startFrame, it.endFrame) }
    }
    Column(modifier) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(vertical = 6.dp)) {
            listOf(Logic.PieceSize.BARRA to "Barra",
                Logic.PieceSize.QUATTRO_BARRE to "4 barre",
                Logic.PieceSize.SEZIONE to "Sezione").forEach { (size, label) ->
                Text(label,
                    color = if (pieceSize == size) Color.Black else Color.White,
                    fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clip(RoundedCornerShape(50))
                        .background(if (pieceSize == size) Lime else Panel2)
                        .clickable { onSize(size) }
                        .padding(horizontal = 14.dp, vertical = 7.dp))
            }
            Spacer(Modifier.weight(1f))
            Text("${done.count { it }}/${pieces.size} fatti · $layerName",
                color = Grey,
                fontSize = 13.sp, modifier = Modifier.padding(top = 7.dp))
        }
        val listState = rememberLazyListState()
        LaunchedEffect(selected, pieces.size) {
            if (selected in pieces.indices) {
                runCatching { listState.animateScrollToItem(selected) }
            }
        }
        LazyColumn(Modifier.weight(1f), state = listState,
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            itemsIndexed(pieces, key = { _, piece -> piece.index }) { i, piece ->
                val isSel = i == selected
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                    .background(if (isSel) Color(0xFF22330F) else Panel)
                    .border(if (isSel) 2.dp else 1.dp,
                        if (isSel) Lime else Panel2, RoundedCornerShape(14.dp))
                    .clickable { if (!recording) onSelect(i) }
                    .padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(piece.title, color = Color.White, fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f))
                        Text(
                            "${fmtMs(piece.startFrame * 1000 / Logic.SAMPLE_RATE)}–" +
                                fmtMs(piece.endFrame * 1000 / Logic.SAMPLE_RATE),
                            color = Grey, fontSize = 12.sp)
                        if (done.getOrElse(i) { false }) {
                            Text("  ✓", color = Lime, fontSize = 16.sp,
                                fontWeight = FontWeight.Bold)
                        }
                    }
                    if (piece.bars.isNotEmpty()) {
                        Text(piece.bars.joinToString("\n"),
                            color = if (isSel) Color.White else Grey,
                            fontSize = if (isSel) 16.sp else 14.sp,
                            lineHeight = if (isSel) 22.sp else 19.sp,
                            // Pezzo scelto: testo intero, si legge tutto.
                            maxLines = if (isSel) 60 else 6,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 4.dp))
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            SmallBtn("‹ Pezzo") { if (!recording) onPrev() }
            SmallBtn("▶ Ascolta") { onListen() }
            SmallBtn("↻ Rifai") { onRedo() }
            SmallBtn("Pezzo ›") { if (!recording) onNext() }
            Spacer(Modifier.weight(1f))
            Button(
                onClick = onRecordStop,
                colors = ButtonDefaults.buttonColors(containerColor = Red),
            ) {
                Text(if (recording) "■ Stop" else "● Registra pezzo",
                    fontSize = 15.sp, fontWeight = FontWeight.Bold)
            }
        }
        Text("Tocca un pezzo, conto 3·2·1, registra solo quello: " +
            "si ferma da solo a fine pezzo e passa al prossimo.",
            color = Grey, fontSize = 12.sp,
            modifier = Modifier.padding(bottom = 4.dp))
    }
}
