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
    var showLyrics by remember { mutableStateOf(true) }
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

    fun syncProject() {
        project.title = title; project.lyrics = lyrics; project.beatName = beatName
    }
    fun autosave() {
        syncProject()
        saveJob?.cancel()
        saveJob = appScope.launch {
            delay(500)
            store.saveAsync(project, engine.mix)
        }
    }
    fun saveNowAsync() {
        saveJob?.cancel(); syncProject(); store.saveAsync(project, engine.mix)
    }
    fun requestBack() {
        if (engine.recording) {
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
        val error = withContext(Dispatchers.IO) {
            var err = ""
            val full = store.load(project.id)
            if (full != null) {
                withContext(Dispatchers.Main) {
                    title = full.title; lyrics = full.lyrics; beatName = full.beatName
                }
            }
            store.loadMix(project.id, engine.mix)
            engine.beat = null
            for (i in 0 until Logic.LAYERS) {
                val f = store.layerFile(project.id, i)
                val data = if (f.isFile) Wav.readMono(f).takeIf { it.isNotEmpty() } else null
                engine.layers[i] = data
                engine.layerPeaks[i] = data?.let { Logic.peaks(it, 120, stereo = false) }
            }
            val bf = store.beatFile(project.id)
            if (bf.isFile && bf.length() > 0) {
                runCatching { engine.beat = BeatDecoder.decode(bf, beatName) }
                    .onFailure { err = "Beat non leggibile: ${it.message}" }
            }
            engine.seekMs(0)
            err
        }
        selectedLayer = engine.mix.selectedLayer
        beatVol = engine.mix.beatVol
        layerVol = engine.mix.layerVol[selectedLayer]
        monitorVol = engine.mix.monitorVol
        monitorOn = engine.mix.monitorOn
        countIn = engine.mix.countIn
        hasUndo = withContext(Dispatchers.IO) { store.hasUndo(project.id, selectedLayer) }
        if (error.isNotBlank()) message = error
        dataTick++; loaded = true; busy = ""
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
        engine.onRecordingStopped = { layer, start, samples ->
            appScope.launch(Dispatchers.IO) {
                if (samples.isNotEmpty()) {
                    store.stashUndo(project.id, layer, engine.layers[layer])
                    val merged = Logic.mergeTake(engine.layers[layer], start, samples)
                    engine.layers[layer] = merged
                    engine.layerPeaks[layer] = Logic.peaks(merged, 120, stereo = false)
                    Wav.writeMono(store.layerFile(project.id, layer), merged)
                }
                withContext(Dispatchers.Main) {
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
            // La callback resta finché un take è in chiusura (appScope la
            // completa comunque); si stacca solo da fermo.
            if (!engine.recording) engine.onRecordingStopped = null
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
                    store.copyUriTo(uri, store.beatFile(project.id))
                    engine.beat = BeatDecoder.decode(store.beatFile(project.id), name)
                    name
                }
            }.onSuccess { name ->
                beatName = name; dataTick++; message = ""; autosave()
            }.onFailure { message = "Beat non importato: ${it.message}" }
            busy = ""
        }
    }
    val textLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) appScope.launch {
            runCatching { withContext(Dispatchers.IO) { store.readTextUri(uri) } }
                .onSuccess {
                    lyrics = it
                    if (title == "Nuova traccia" || title == "Importato") {
                        title = it.lines().firstOrNull { l -> l.isNotBlank() }
                            ?.trim()?.take(60) ?: title
                    }
                    autosave(); message = ""
                }
                .onFailure { message = "Testo non importato: ${it.message}" }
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
        appScope.launch {
            busy = if (mp3) "Preparo MP3…" else "Preparo WAV…"
            exportProgress = 0f
            runCatching {
                withContext(Dispatchers.Default) {
                    val tmp = File(context.cacheDir,
                        (if (voiceOnly) "voce" else "traccia") +
                            if (mp3) ".mp3" else ".wav")
                    engine.exportTo(tmp, mp3, voiceOnly) { p ->
                        exportProgress = p
                    }
                    tmp
                }
            }.onSuccess { tmp ->
                exportTemp = tmp; busy = ""; exportProgress = -1f
                val name = Logic.sanitizeFileName(title,
                    (if (voiceOnly) "-voce" else "") + if (mp3) ".mp3" else ".wav")
                if (mp3) exportMp3Launcher.launch(name) else exportWavLauncher.launch(name)
            }.onFailure {
                busy = ""; exportProgress = -1f
                message = "Export non riuscito: ${it.message}"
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
        if (!granted) message = "Serve il permesso microfono per registrare"
    }
    fun toggleRecord() {
        if (!loaded || busy.isNotBlank()) return
        if (engine.recording) { engine.stopRecording(); return }
        if (!micGranted) { micLauncher.launch(Manifest.permission.RECORD_AUDIO); return }
        engine.mix.selectedLayer = selectedLayer
        if (!engine.startRecording(selectedLayer)) {
            message = engine.lastError.ifBlank { "Microfono non disponibile" }
        } else {
            message = if (monitorOn && !engine.wiredHeadphones())
                "Monitor spento: metti cuffie cablate" else ""
            tick = System.currentTimeMillis()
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

    Box(Modifier.fillMaxSize().background(Bg)) {
        Column(Modifier.fillMaxSize()) {
            // Barra alta: indietro, Lyrics|Wave, Beat/Testo
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text("‹", color = Color.White, fontSize = 30.sp,
                    modifier = Modifier.clickable { requestBack() }.padding(end = 10.dp))
                Row(Modifier.clip(RoundedCornerShape(50)).background(Panel2)) {
                    listOf(true to "Lyrics", false to "Wave").forEach { (v, label) ->
                        Text(label, color = if (showLyrics == v) Color.White else Grey,
                            fontSize = 14.sp,
                            modifier = Modifier.clip(RoundedCornerShape(50))
                                .background(if (showLyrics == v) Blue else Color.Transparent)
                                .clickable { showLyrics = v }
                                .padding(horizontal = 16.dp, vertical = 7.dp))
                    }
                }
                Spacer(Modifier.weight(1f))
                SmallBtn("Beat") { if (!engine.recording) beatLauncher.launch(arrayOf("audio/*")) }
                Spacer(Modifier.width(6.dp))
                SmallBtn("Testo") {
                    if (!engine.recording) textLauncher.launch(arrayOf("text/plain", "text/*"))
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
                    Text(name + if (engine.mix.layerMute[i]) " · muto" else "",
                        color = if (selectedLayer == i) Color.Black else Color.White,
                        fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clip(RoundedCornerShape(50))
                            .background(if (selectedLayer == i) Lime else Panel2)
                            .clickable { if (!engine.recording) selectLayer(i) }
                            .padding(horizontal = 14.dp, vertical = 7.dp))
                }
            }

            if (showLyrics) {
                LyricsPane(lyrics, Modifier.fillMaxWidth().weight(1f).padding(12.dp)) {
                    lyrics = it; autosave()
                }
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
                            if (!engine.recording && engine.layers[selectedLayer] != null) {
                                val layer = selectedLayer
                                val previous = engine.layers[layer]
                                engine.layers[layer] = null
                                engine.layerPeaks[layer] = null
                                dataTick++
                                appScope.launch(Dispatchers.IO) {
                                    store.stashUndo(project.id, layer, previous)
                                    store.layerFile(project.id, layer).delete()
                                    withContext(Dispatchers.Main) { hasUndo = true }
                                }
                            }
                        }
                        if (hasUndo) SmallBtn("Annulla take") {
                            if (!engine.recording) {
                                val layer = selectedLayer
                                appScope.launch(Dispatchers.IO) {
                                    val restored = store.applyUndo(project.id, layer)
                                    engine.layers[layer] = restored
                                    engine.layerPeaks[layer] = restored?.let {
                                        Logic.peaks(it, 120, stereo = false)
                                    }
                                    withContext(Dispatchers.Main) {
                                        hasUndo = false; dataTick++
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
            if (message.isNotBlank()) Text(message, color = Red, fontSize = 13.sp,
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
                            if (engine.playing) engine.pause()
                            else if (engine.totalFrames > 0) engine.play()
                            else message = "Metti un beat o registra prima"
                            tick = System.currentTimeMillis()
                        }.padding(horizontal = 16.dp, vertical = 10.dp))
                Text("⏮", color = Color.White, fontSize = 20.sp,
                    modifier = Modifier.clip(CircleShape).background(Panel2)
                        .clickable {
                            if (!engine.recording) {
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
        }.onSuccess { onDone("Esportato ✓") }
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
                    onSeek((offset.x / size.width).coerceIn(0f, 1f))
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
