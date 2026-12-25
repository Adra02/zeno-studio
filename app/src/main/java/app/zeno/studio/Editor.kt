package app.zeno.studio

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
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
private val Pink = Color(0xFFF25C9B)

@Composable
fun EditorScreen(store: ProjectStore, engine: AudioEngine, project: StudioProject, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var title by remember(project.id) { mutableStateOf(project.title) }
    var lyrics by remember(project.id) { mutableStateOf(project.lyrics) }
    var beatName by remember(project.id) { mutableStateOf(project.beatName) }
    var showLyrics by remember { mutableStateOf(true) }
    var selectedLayer by remember { mutableIntStateOf(0) }
    var selectedFx by remember { mutableStateOf("FX") }
    var presetName by remember { mutableStateOf("Naturale forte") }
    var showKey by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf("") }
    var tick by remember { mutableLongStateOf(0L) }
    var hasUndo by remember { mutableStateOf(false) }
    var exportTemp by remember { mutableStateOf<File?>(null) }
    // forza ricomposizione quando cambiano parametri (oggetto mutabile)
    var fxTick by remember { mutableIntStateOf(0) }
    fun save() {
        project.title = title; project.lyrics = lyrics; project.beatName = beatName
        scope.launch(Dispatchers.IO) { runCatching { store.save(project, engine.params) } }
    }
    fun fxChanged() { fxTick++; save() }

    // carica progetto
    LaunchedEffect(project.id) {
        busy = "Carico…"
        withContext(Dispatchers.IO) {
            store.loadParams(project.id, engine.params)
            engine.beat = null
            for (i in 0..3) {
                val f = store.layerFile(project.id, i)
                engine.layers[i] = if (f.isFile) Wav.readMono(f).takeIf { it.isNotEmpty() } else null
            }
            val bf = store.beatFile(project.id)
            if (bf.isFile && bf.length() > 0) {
                runCatching { engine.beat = BeatDecoder.decode(bf, beatName) }
                    .onFailure { message = "Beat non leggibile: ${it.message}" }
            }
            engine.seekMs(0)
        }
        fxTick++; busy = ""
    }
    // tick posizione/livello
    LaunchedEffect(Unit) {
        while (true) { tick = System.currentTimeMillis(); delay(100) }
    }
    DisposableEffect(project.id) {
        engine.onRecordingStopped = { layer, start, samples ->
            scope.launch(Dispatchers.IO) {
                if (samples.isNotEmpty()) {
                    val existing = engine.layers[layer]
                    if (existing != null) {
                        Wav.writeMono(store.layerBackup(project.id, layer), existing)
                        hasUndo = true
                    }
                    val merged = store.mergeTake(existing, start, samples)
                    engine.layers[layer] = merged
                    Wav.writeMono(store.layerFile(project.id, layer), merged)
                }
                tick = System.currentTimeMillis()
            }
        }
        onDispose { engine.onRecordingStopped = null }
    }

    val beatLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            busy = "Importo beat…"
            runCatching {
                withContext(Dispatchers.IO) {
                    val name = store.displayName(uri)
                    store.copyUriTo(uri, store.beatFile(project.id))
                    engine.beat = BeatDecoder.decode(store.beatFile(project.id), name)
                    beatName = name
                }
            }.onSuccess { save(); message = "" }
                .onFailure { message = "Beat non importato: ${it.message}" }
            busy = ""
        }
    }
    val textLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            runCatching { withContext(Dispatchers.IO) { store.readTextUri(uri) } }
                .onSuccess {
                    lyrics = it
                    if (title == "Nuova traccia" || title == "Importato") {
                        title = it.lines().firstOrNull { l -> l.isNotBlank() }?.trim()?.take(60) ?: title
                    }
                    save(); message = ""
                }
                .onFailure { message = "Testo non importato: ${it.message}" }
        }
    }
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("audio/wav")) { uri ->
        val tmp = exportTemp
        if (uri != null && tmp != null && tmp.isFile) scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        tmp.inputStream().use { it.copyTo(out) }
                    } ?: throw IllegalStateException("Destinazione non scrivibile")
                }
            }.onSuccess { message = "Esportato ✓" }
                .onFailure { message = "Export non riuscito: ${it.message}" }
        }
    }
    fun export(voiceOnly: Boolean) {
        scope.launch {
            busy = "Preparo audio…"
            runCatching {
                withContext(Dispatchers.Default) {
                    val mix = engine.renderMix(voiceOnly)
                    val tmp = File(context.cacheDir,
                        if (voiceOnly) "voce.wav" else "traccia.wav")
                    Wav.writeStereo(tmp, mix)
                    tmp
                }
            }.onSuccess { tmp ->
                exportTemp = tmp; busy = ""
                exportLauncher.launch(
                    (title.ifBlank { "traccia" }).replace(Regex("[^A-Za-z0-9 _-]"), "")
                        .trim().ifBlank { "traccia" } + if (voiceOnly) "-voce.wav" else ".wav")
            }.onFailure { busy = ""; message = "Export non riuscito: ${it.message}" }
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
        if (engine.recording) { engine.stopRecording(); return }
        if (!micGranted) { micLauncher.launch(Manifest.permission.RECORD_AUDIO); return }
        if (!engine.startRecording(selectedLayer)) {
            message = engine.lastError.ifBlank { "Microfono non disponibile" }
        } else message = ""
    }

    val posMs = engine.positionMs(); val durMs = engine.durationMs()
    val progress = if (durMs > 0) (posMs.toFloat() / durMs).coerceIn(0f, 1f) else 0f
    @Suppress("UNUSED_EXPRESSION") tick; @Suppress("UNUSED_EXPRESSION") fxTick

    Column(Modifier.fillMaxSize().background(Bg)) {
        // Barra alta tipo Voloco: uscita, Lyrics|Wave, chiave
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text("‹", color = Color.White, fontSize = 30.sp,
                modifier = Modifier.clickable { save(); onBack() }.padding(end = 10.dp))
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
            Text("𝄞 ${NOTE_NAMES[engine.params.keyRoot]} ${engine.params.scale.label}",
                color = Color.White, fontSize = 14.sp,
                modifier = Modifier.clip(RoundedCornerShape(50)).background(Panel2)
                    .clickable { showKey = true }.padding(horizontal = 12.dp, vertical = 7.dp))
        }
        Text(title, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 16.dp))
        Text(
            "Preset: $presetName · ${fmtMs(posMs)} / ${fmtMs(durMs)}" +
                if (engine.recording) " · ● REC ${LAYER_NAMES[selectedLayer]}" else "",
            color = if (engine.recording) Red else Grey, fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
        )
        Row(Modifier.padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Presets.names.forEach { name ->
                Text(name, color = if (presetName == name) Color.Black else Color.White,
                    fontSize = 12.sp,
                    modifier = Modifier.clip(RoundedCornerShape(50))
                        .background(if (presetName == name) Lime else Panel2)
                        .clickable {
                            presetName = name
                            Presets.apply(name, engine.params)
                            fxChanged()
                        }.padding(horizontal = 10.dp, vertical = 6.dp))
            }
        }

        if (showLyrics) {
            // Testo grande scorribile, modificabile
            OutlinedTextField(
                value = lyrics, onValueChange = { lyrics = it; save() },
                placeholder = { Text("Importa il testo da ZENO o scrivilo qui", color = Grey) },
                modifier = Modifier.fillMaxWidth().weight(1f).padding(12.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = Color.White, unfocusedTextColor = Color.White,
                    focusedBorderColor = Panel2, unfocusedBorderColor = Panel2,
                    focusedContainerColor = Panel, unfocusedContainerColor = Panel,
                ),
                textStyle = LocalTextStyle.current.copy(fontSize = 18.sp, lineHeight = 26.sp),
            )
        } else {
            // Timeline lane tipo Voloco
            Column(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 12.dp)
                .verticalScroll(rememberScrollState())) {
                for (layer in 0..3) {
                    LaneRow(
                        name = LAYER_NAMES[layer],
                        peaks = remember(engine.layers[layer]?.size, tick / 2000) {
                            engine.layers[layer]?.let { Wav.peaks(it, 90) } ?: emptyList()
                        },
                        selected = selectedLayer == layer,
                        muted = engine.layerMute[layer],
                        fxOn = engine.layerFxOn[layer],
                        progress = progress,
                        onSelect = { selectedLayer = layer },
                        onSeek = { engine.seekMs((it * durMs).toLong()) },
                        onMute = { engine.layerMute[layer] = !engine.layerMute[layer]; fxTick++ },
                        onFx = { engine.layerFxOn[layer] = !engine.layerFxOn[layer]; fxTick++ },
                    )
                }
                LaneRow(
                    name = "Beat" + if (beatName.isNotBlank()) " · $beatName" else "",
                    peaks = remember(engine.beat?.frames) { engine.beat?.peaks(90) ?: emptyList() },
                    selected = false, muted = false, fxOn = false, isBeat = true,
                    progress = progress,
                    onSelect = {}, onSeek = { engine.seekMs((it * durMs).toLong()) },
                    onMute = {}, onFx = {},
                )
                Row(Modifier.padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Volume layer ${engine.layerVol[selectedLayer].toInt()}",
                        color = Grey, fontSize = 13.sp)
                    Slider(
                        value = engine.layerVol[selectedLayer],
                        onValueChange = { engine.layerVol[selectedLayer] = it; fxTick++ },
                        valueRange = 0f..150f, modifier = Modifier.weight(1f),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SmallBtn("Elimina take") {
                        engine.layers[selectedLayer] = null
                        scope.launch(Dispatchers.IO) {
                            runCatching { store.layerFile(project.id, selectedLayer).delete() }
                        }
                        fxTick++
                    }
                    if (hasUndo) SmallBtn("Annulla take") {
                        scope.launch(Dispatchers.IO) {
                            val bak = store.layerBackup(project.id, selectedLayer)
                            if (bak.isFile) {
                                val restored = Wav.readMono(bak)
                                engine.layers[selectedLayer] = restored.takeIf { it.isNotEmpty() }
                                Wav.writeMono(store.layerFile(project.id, selectedLayer), restored)
                            }
                            hasUndo = false
                        }
                    }
                }
            }
        }

        // Catena effetti 5 cerchi tipo Voloco
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween) {
            listOf("FX", "Comp", "EQ", "Echo", "Reverb").forEach { fx ->
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        Modifier.size(52.dp).clip(CircleShape)
                            .background(if (selectedFx == fx) Blue else Panel2)
                            .border(1.dp, Color.White.copy(alpha = 0.35f), CircleShape)
                            .clickable { selectedFx = fx },
                        contentAlignment = Alignment.Center,
                    ) { Text(fx, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                    Text(fxSubtitle(fx, engine.params), color = Grey, fontSize = 10.sp)
                }
            }
        }
        FxPanel(selectedFx, engine.params) { fxChanged() }

        if (busy.isNotBlank()) Text(busy, color = Lime, fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = 16.dp))
        if (message.isNotBlank()) Text(message, color = Red, fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = 16.dp))
        val lat = remember(fxTick, engine.recording) { engine.latencyInfo() }
        Text(
            "Latenza monitor stimata ~${lat.estimatedMonitorMs.toInt()} ms · buffer burst ${lat.framesPerBurst} · underrun ${lat.underruns}" +
                if (engine.recording && engine.detectedFreq > 0)
                    " · nota ${"%.0f".format(engine.detectedFreq)} Hz (${"%+.1f".format(engine.correctionSemis)} st)" else "",
            color = Grey, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 16.dp),
        )
        if (engine.recording) {
            LinearProgressIndicator(
                progress = { engine.inputLevel.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                color = if (engine.inputLevel > 0.9f) Red else Lime, trackColor = Panel2,
            )
        }

        // Barra bassa: monitor, record, play, beat/testo, export
        Row(Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("🎧", fontSize = 22.sp,
                    modifier = Modifier.clip(CircleShape)
                        .background(if (engine.monitorOn) Blue else Panel2)
                        .clickable { engine.monitorOn = !engine.monitorOn; fxTick++ }
                        .padding(10.dp))
                Text(if (engine.monitorOn) "Monitor on" else "Monitor off",
                    color = Grey, fontSize = 10.sp)
            }
            Box(
                Modifier.size(68.dp).clip(CircleShape).background(Red)
                    .border(3.dp, Color.White, CircleShape)
                    .clickable { toggleRecord() },
                contentAlignment = Alignment.Center,
            ) {
                Text(if (engine.recording) "■" else "●", color = Color.White, fontSize = 26.sp)
            }
            Text(if (engine.playing && !engine.recording) "❚❚" else "▶",
                color = Color.White, fontSize = 26.sp,
                modifier = Modifier.clip(CircleShape).background(Panel2)
                    .clickable {
                        if (engine.playing) engine.pause() else engine.play()
                        fxTick++
                    }.padding(horizontal = 16.dp, vertical = 10.dp))
            Column(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                SmallBtn("Beat") { beatLauncher.launch(arrayOf("audio/*")) }
                SmallBtn("Testo") { textLauncher.launch(arrayOf("text/plain", "text/*")) }
            }
            Column(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Button(onClick = { export(false) },
                    colors = ButtonDefaults.buttonColors(containerColor = Pink)) {
                    Text("Esporta", fontSize = 13.sp)
                }
                SmallBtn("Solo voce") { export(true) }
            }
        }
    }

    if (showKey) {
        AlertDialog(
            onDismissRequest = { showKey = false },
            containerColor = Panel,
            title = { Text("Tonalità e scala", color = Color.White) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("Nota", color = Grey, fontSize = 13.sp)
                    Row(Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        NOTE_NAMES.forEachIndexed { i, n ->
                            Text(n, color = if (engine.params.keyRoot == i) Color.Black else Color.White,
                                modifier = Modifier.clip(RoundedCornerShape(50))
                                    .background(if (engine.params.keyRoot == i) Lime else Panel2)
                                    .clickable { engine.params.keyRoot = i; fxChanged() }
                                    .padding(horizontal = 12.dp, vertical = 8.dp))
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                    Text("Scala", color = Grey, fontSize = 13.sp)
                    Scale.entries.forEach { s ->
                        Text(s.label,
                            color = if (engine.params.scale == s) Color.Black else Color.White,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (engine.params.scale == s) Lime else Panel2)
                                .clickable { engine.params.scale = s; fxChanged() }
                                .padding(12.dp))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showKey = false }) { Text("Fatto", color = Blue) }
            },
        )
    }
}

fun fxSubtitle(fx: String, p: FxParams): String = when (fx) {
    "FX" -> if (p.autotuneOn) "Tune ${p.amount.toInt()}" else "Off"
    "Comp" -> "${p.comp.toInt()}"
    "EQ" -> "${p.eqLow.toInt()}/${p.eqMid.toInt()}/${p.eqHigh.toInt()}"
    "Echo" -> "${p.echoMix.toInt()}"
    else -> "${p.reverbMix.toInt()}"
}

@Composable
fun SmallBtn(label: String, onClick: () -> Unit) {
    Text(label, color = Color.White, fontSize = 13.sp,
        modifier = Modifier.clip(RoundedCornerShape(50)).background(Panel2)
            .clickable { onClick() }.padding(horizontal = 12.dp, vertical = 7.dp))
}

@Composable
fun LaneRow(
    name: String, peaks: List<Float>, selected: Boolean, muted: Boolean,
    fxOn: Boolean, isBeat: Boolean = false, progress: Float,
    onSelect: () -> Unit, onSeek: (Float) -> Unit, onMute: () -> Unit, onFx: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)
        .clip(RoundedCornerShape(12.dp))
        .background(if (selected) Color(0xFF14335F) else Panel)
        .clickable { onSelect() }.padding(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(name, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (!isBeat) {
                Text(if (fxOn) "FX" else "fx", color = if (fxOn) Lime else Grey, fontSize = 12.sp,
                    modifier = Modifier.clickable { onFx() }.padding(horizontal = 8.dp, vertical = 4.dp))
                Text(if (muted) "Muto" else "Mute", color = if (muted) Red else Grey, fontSize = 12.sp,
                    modifier = Modifier.clickable { onMute() }.padding(horizontal = 4.dp, vertical = 4.dp))
            } else {
                Text("intatto", color = Grey, fontSize = 11.sp)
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
                    drawLine(Grey.copy(alpha = 0.4f), Offset(0f, midY), Offset(size.width, midY), 2f)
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
fun FxPanel(fx: String, p: FxParams, onChange: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)
        .clip(RoundedCornerShape(14.dp)).background(Panel).padding(12.dp)) {
        when (fx) {
            "FX" -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Auto-Tune", color = Color.White, fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    Switch(checked = p.autotuneOn,
                        onCheckedChange = { p.autotuneOn = it; onChange() })
                }
                FxSlider("Forza", p.amount, 0f..100f) { p.amount = it; onChange() }
                FxSlider("Velocità aggancio (ms)", p.retuneMs, 1f..200f) { p.retuneMs = it; onChange() }
                FxSlider("Pulizia / gate", p.gate, 0f..100f) { p.gate = it; onChange() }
                FxSlider("Saturazione", p.saturation, 0f..100f) { p.saturation = it; onChange() }
                FxSlider("De-esser", p.deesser, 0f..100f) { p.deesser = it; onChange() }
            }
            "Comp" -> {
                FxSlider("Compressore", p.comp, 0f..100f) { p.comp = it; onChange() }
                FxSlider("Volume voce", p.voiceVol, 0f..150f) { p.voiceVol = it; onChange() }
                FxSlider("Volume beat", p.beatVol, 0f..150f) { p.beatVol = it; onChange() }
            }
            "EQ" -> {
                FxSlider("Bassi (dB)", p.eqLow, -12f..12f) { p.eqLow = it; onChange() }
                FxSlider("Medi (dB)", p.eqMid, -12f..12f) { p.eqMid = it; onChange() }
                FxSlider("Alti (dB)", p.eqHigh, -12f..12f) { p.eqHigh = it; onChange() }
            }
            "Echo" -> {
                FxSlider("Echo", p.echoMix, 0f..100f) { p.echoMix = it; onChange() }
                FxSlider("Tempo echo (ms)", p.echoMs, 60f..900f) { p.echoMs = it; onChange() }
            }
            else -> {
                FxSlider("Riverbero", p.reverbMix, 0f..100f) { p.reverbMix = it; onChange() }
            }
        }
    }
}

@Composable
fun FxSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>,
             onValue: (Float) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = Color.White, fontSize = 13.sp, modifier = Modifier.width(150.dp))
        Slider(value = value.coerceIn(range.start, range.endInclusive), onValueChange = onValue,
            valueRange = range, modifier = Modifier.weight(1f))
        Text("${value.toInt()}", color = Grey, fontSize = 13.sp, modifier = Modifier.width(36.dp))
    }
}
