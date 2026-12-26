package app.zeno.studio

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Logica pura (niente Android): testabile in unit test, leggera sul telefono. */
object Logic {
    const val SAMPLE_RATE = 48000
    const val LAYERS = 8 // massimo voci: Voce 1, Voce 2, ... aggiunte da Alessandro
    const val DEFAULT_VOICES = 2
    fun voiceName(index: Int) = "Voce ${index + 1}"

    /** Tempo preciso m:ss.d per la barra bianca sulla timeline. */
    fun formatPreciseMs(ms: Long): String {
        val t = ms.coerceAtLeast(0L)
        return "%d:%02d.%d".format(t / 60000, (t / 1000) % 60, (t % 1000) / 100)
    }
    enum class ImportKind { TEXT, AUDIO, UNKNOWN }

    private val AUDIO_EXT = listOf(
        ".mp3", ".m4a", ".wav", ".ogg", ".opus", ".flac", ".aac", ".amr",
        ".3gp", ".mp4", ".bin",
    )

    /**
     * Classificazione import da ZENO: il testo vince sempre sull'audio.
     * "testo.txt" (nome, percorso o MIME testuale) non deve mai finire
     * copiato come beat, e un beat audio non deve mai diventare testo.
     */
    fun classifyImport(name: String, pathName: String, type: String): ImportKind {
        val n = name.lowercase(); val p = pathName.lowercase()
        val t = type.lowercase()
        val textName = listOf(n, p).any {
            it.endsWith(".txt") || it.endsWith(".text") || it.endsWith(".md") ||
                it == "testo"
        }
        if (textName || t.startsWith("text/")) return ImportKind.TEXT
        if (t.startsWith("audio/") ||
            AUDIO_EXT.any { n.endsWith(it) || p.endsWith(it) }) {
            return ImportKind.AUDIO
        }
        return ImportKind.UNKNOWN
    }

    fun isTextImport(name: String, pathName: String, type: String): Boolean =
        classifyImport(name, pathName, type) == ImportKind.TEXT

    /**
     * Unisce le due copie del testo da ZENO (EXTRA_TEXT e file testo.txt):
     * vince la piu' completa. Un file vuoto/illeggibile/troncato non deve
     * mai cancellare il testo arrivato con l'intent, e viceversa.
     */
    fun mergeLyrics(current: String, candidate: String): String = when {
        candidate.isBlank() -> current
        current.isBlank() -> candidate
        candidate.length >= current.length -> candidate
        else -> current
    }

    /**
     * Guardia anti-azzeramento: un salvataggio con testo vuoto (progetto
     * aperto dalla lista leggera senza testo, autosave in gara) non deve
     * mai scrivere vuoto sopra un lyrics.txt che contiene il testo vero.
     */
    fun lyricsToSave(newLyrics: String, existingOnDisk: String): String =
        if (newLyrics.isBlank() && existingOnDisk.isNotBlank()) existingOnDisk
        else newLyrics

    /**
     * Decodifica testo importato senza perdere accenti: BOM UTF-16/UTF-8
     * riconosciuti, UTF-8 stretto, ripiego Windows-1252 (testi italiani
     * salvati da editor vecchi) invece di caratteri rotti.
     */
    fun decodeTextBytes(bytes: ByteArray): String {
        if (bytes.size >= 2 &&
            ((bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) ||
             (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()))) {
            return String(bytes, Charsets.UTF_16).trim('\uFEFF')
        }
        val body = if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte())
            bytes.copyOfRange(3, bytes.size) else bytes
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(body)).toString()
        } catch (_: java.nio.charset.CharacterCodingException) {
            String(body, java.nio.charset.Charset.forName("windows-1252"))
        }.trim('\uFEFF')
    }

    /** Testo plausibile da un URI sconosciuto: niente binario spacciato. */
    fun looksLikeText(s: String): Boolean {
        if (s.isBlank()) return false
        val sample = s.take(4096)
        if (sample.any { it == '\u0000' }) return false
        val bad = sample.count {
            it == '\uFFFD' || (it.code < 32 && it != '\n' && it != '\r' && it != '\t')
        }
        return bad * 20 <= sample.length
    }
    fun livePeakIndex(positionFrame: Long, totalFrames: Long, buckets: Int = 120): Int =
        if (buckets <= 0) 0 else ((positionFrame.coerceAtLeast(0) * buckets) /
            max(1L, totalFrames)).toInt().coerceIn(0, buckets - 1)
    const val COUNT_IN_MS = 3000L

    /** Unisce il take nel layer dalla posizione punch-in (sovrascrive da lì). */
    fun mergeTake(existing: ShortArray?, startFrame: Long, take: ShortArray): ShortArray {
        if (take.isEmpty()) return existing ?: ShortArray(0)
        val start = startFrame.coerceAtLeast(0L)
        val end = start + take.size
        require(end <= Int.MAX_VALUE) { "Take troppo lungo" }
        val size = max(existing?.size?.toLong() ?: 0L, end).toInt()
        val out = ShortArray(size)
        if (existing != null) System.arraycopy(existing, 0, out, 0, existing.size)
        System.arraycopy(take, 0, out, start.toInt(), take.size)
        return out
    }

    /**
     * Scadenza conto iniziale. Durante il conto beat e take restano fermi
     * sul punch-in scelto: partono insieme solo a questa scadenza.
     */
    fun countInDeadlineNanos(nowNanos: Long, countIn: Boolean): Long =
        if (countIn) nowNanos + COUNT_IN_MS * 1_000_000L else nowNanos

    /** Secondi di conto ancora da mostrare (3,2,1), 0 alla scadenza. */
    fun countInSecondsLeft(nowNanos: Long, deadlineNanos: Long): Int {
        val left = deadlineNanos - nowNanos
        if (left <= 0L) return 0
        return ((left + 999_999_999L) / 1_000_000_000L).toInt().coerceIn(1, 3)
    }

    /**
     * Campioni microfono da scartare in un blocco letto durante il conto.
     * Il microfono è già caldo per non perdere tempo alla scadenza, ma
     * nessun campione prima della scadenza entra nel take o nel monitor.
     */
    fun countInSkipSamples(read: Int, readEndNanos: Long,
                           deadlineNanos: Long): Int {
        if (read <= 0 || deadlineNanos <= 0L) return 0
        if (readEndNanos <= deadlineNanos) return read
        val blockNanos = read.toLong() * 1_000_000_000L / SAMPLE_RATE
        val readStartNanos = readEndNanos - blockNanos
        if (readStartNanos >= deadlineNanos) return 0
        val beforeDeadline = deadlineNanos - readStartNanos
        val skip = (beforeDeadline * SAMPLE_RATE + 999_999_999L) /
            1_000_000_000L
        return skip.toInt().coerceIn(0, read)
    }

    /**
     * Mix di un blocco: beat (stereo, solo volume) + layer mono (volume/mute).
     * Nessun effetto. Scrive in [out] interleaved stereo, ritorna i frame.
     */
    fun mixBlock(
        out: ShortArray, frames: Int, posFrame: Long,
        beat: ShortArray?, beatVol: Float,
        layers: Array<ShortArray?>, layerVol: FloatArray, layerMute: BooleanArray,
        voiceOnly: Boolean, excludeLayer: Int = -1,
        layerSolo: BooleanArray = BooleanArray(0),
    ) {
        val safeFrames = frames.coerceIn(0, out.size / 2)
        val bg = if (voiceOnly || !beatVol.isFinite()) 0f
            else beatVol.coerceIn(0f, 200f) / 100f
        for (i in 0 until safeFrames) {
            val f = posFrame + i
            var l = 0f; var r = 0f
            if (f >= 0) {
                if (beat != null && bg != 0f && f * 2 + 1 < beat.size) {
                    l += beat[(f * 2).toInt()] * bg
                    r += beat[(f * 2 + 1).toInt()] * bg
                }
                val anySolo = layerSolo.any { it }
                for (layer in layers.indices) {
                    if (layer == excludeLayer) continue
                    if (layer < layerMute.size && layerMute[layer]) continue
                    // Solo attivo: suonano solo le voci in solo.
                    if (anySolo &&
                        !(layer < layerSolo.size && layerSolo[layer])) continue
                    val data = layers[layer] ?: continue
                    if (f < data.size) {
                        val vol = if (layer < layerVol.size && layerVol[layer].isFinite())
                            layerVol[layer].coerceIn(0f, 200f) else 0f
                        val v = data[f.toInt()] * (vol / 100f)
                        l += v; r += v
                    }
                }
            }
            out[i * 2] = l.roundToInt().coerceIn(-32768, 32767).toShort()
            out[i * 2 + 1] = r.roundToInt().coerceIn(-32768, 32767).toShort()
        }
    }

    /** Picchi per la waveform: [buckets] valori 0..1, campionamento a salti. */
    fun peaks(samples: ShortArray, buckets: Int, stereo: Boolean): List<Float> {
        val frames = if (stereo) samples.size / 2 else samples.size
        if (frames == 0 || buckets <= 0) return emptyList()
        val out = FloatArray(buckets)
        val per = max(1, frames / buckets)
        val step = max(1, per / 64)
        for (b in 0 until buckets) {
            var m = 0
            var i = b * per
            val end = min(frames, (b + 1) * per)
            while (i < end) {
                val v = if (stereo) max(abs(samples[i * 2].toInt()), abs(samples[i * 2 + 1].toInt()))
                        else abs(samples[i].toInt())
                if (v > m) m = v
                i += step
            }
            out[b] = m / 32768f
        }
        return out.toList()
    }

    /**
     * Picchi voce sulla durata TOTALE (beat): un pezzo registrato solo
     * in un punto deve coprire solo quel punto della casella, non
     * allargarsi su tutta la waveform. Fuori dal pezzo: zero.
     */
    fun peaksOverTotal(samples: ShortArray, buckets: Int,
                       totalFrames: Long): List<Float> {
        if (buckets <= 0) return emptyList()
        val total = max(totalFrames, samples.size.toLong())
        if (total <= 0L) return List(buckets) { 0f }
        val out = FloatArray(buckets)
        for (b in 0 until buckets) {
            val from = (b.toLong() * total / buckets).toInt()
            val to = (((b + 1).toLong() * total / buckets).toInt())
                .coerceAtMost(samples.size)
            if (from >= to) continue
            val step = max(1, (to - from) / 64)
            var m = 0
            var i = from
            while (i < to) {
                val v = abs(samples[i].toInt()); if (v > m) m = v
                i += step
            }
            out[b] = m / 32768f
        }
        return out.toList()
    }

    /**
     * Picchi solo nella finestra visibile della timeline zoomata:
     * segmenti e waveform restano al punto esatto anche ingrandendo.
     */
    fun peaksWindow(samples: ShortArray, buckets: Int, totalFrames: Long,
                    startFrame: Long, endFrame: Long,
                    stereo: Boolean): List<Float> {
        if (buckets <= 0) return emptyList()
        val total = max(totalFrames, if (stereo) samples.size / 2L
            else samples.size.toLong())
        val from = startFrame.coerceIn(0L, total)
        val to = endFrame.coerceIn(from, total)
        if (to <= from) return List(buckets) { 0f }
        val framesAvail = if (stereo) samples.size / 2 else samples.size
        val out = FloatArray(buckets)
        for (b in 0 until buckets) {
            val bFrom = (from + (to - from) * b / buckets).toInt()
            val bTo = (from + (to - from) * (b + 1) / buckets).toInt()
                .coerceAtMost(framesAvail)
            if (bFrom >= bTo) continue
            val step = max(1, (bTo - bFrom) / 64)
            var m = 0; var i = bFrom
            while (i < bTo) {
                val v = if (stereo) max(abs(samples[i * 2].toInt()),
                    abs(samples[i * 2 + 1].toInt()))
                    else abs(samples[i].toInt())
                if (v > m) m = v
                i += step
            }
            out[b] = m / 32768f
        }
        return out.toList()
    }

    /** Un pezzo registrato: dal punto in cui Alessandro ha iniziato
     *  a quello in cui si è fermato (frame sul beat). */
    data class Segment(val start: Long, val end: Long)

    /**
     * Tratti registrati in un layer: voce vera separata da
     * silenzio. Funziona anche sui take vecchi senza metadati: tocchi
     * il pezzo sbagliato ed elimini solo quello, il resto resta.
     */
    fun findSegments(samples: ShortArray, threshold: Int = 80,
                     gapFrames: Int = SAMPLE_RATE / 2,
                     minFrames: Int = SAMPLE_RATE / 10): List<Segment> {
        if (samples.isEmpty()) return emptyList()
        val out = mutableListOf<Segment>()
        var start = -1; var lastLoud = -1
        for (i in samples.indices) {
            if (abs(samples[i].toInt()) > threshold) {
                if (start < 0) start = i
                lastLoud = i
            } else if (start >= 0 && i - lastLoud > gapFrames) {
                if (lastLoud + 1 - start >= minFrames)
                    out += Segment(start.toLong(), (lastLoud + 1).toLong())
                start = -1; lastLoud = -1
            }
        }
        if (start >= 0 && lastLoud + 1 - start >= minFrames)
            out += Segment(start.toLong(), (lastLoud + 1).toLong())
        return out
    }

    fun segmentAt(segments: List<Segment>, frame: Long): Segment? =
        segments.firstOrNull { frame >= it.start && frame < it.end }

    /** Tocco vicino a un pezzo corto: lo seleziona lo stesso, senza
     * dover centrare il campione esatto con il dito. */
    fun segmentNear(segments: List<Segment>, frame: Long,
                    toleranceFrames: Long): Segment? =
        segmentAt(segments, frame) ?: segments.minByOrNull {
            when {
                frame < it.start -> it.start - frame
                frame >= it.end -> frame - it.end + 1
                else -> 0L
            }
        }?.takeIf {
            val distance = when {
                frame < it.start -> it.start - frame
                frame >= it.end -> frame - it.end + 1
                else -> 0L
            }
            distance <= toleranceFrames.coerceAtLeast(0L)
        }

    /**
     * Elimina SOLO quel pezzo: azzera i suoi campioni, tutto il resto
     * (prima e dopo) resta identico e al suo posto sul beat.
     * Coda di silenzio finale tagliata; tutto vuoto = array vuoto.
     */
    fun deleteSegment(samples: ShortArray, segment: Segment): ShortArray {
        if (samples.isEmpty()) return samples
        val out = samples.copyOf()
        val from = segment.start.coerceIn(0L, out.size.toLong()).toInt()
        val to = segment.end.coerceIn(0L, out.size.toLong()).toInt()
        for (i in from until to) out[i] = 0
        var end = out.size
        while (end > 0 && out[end - 1].toInt() == 0) end--
        return if (end == out.size) out else out.copyOf(end)
    }

    /**
     * Modifica UN pezzo: sposta (shiftFrames), taglia inizio/fine
     * (trimStart/trimEnd frame tolti dai bordi) e volume pezzo
     * (gainPercent 0-200, anti-clipping). Il resto resta al suo posto;
     * il pezzo spostato sovrascrive dove arriva, come un punch-in.
     */
    fun editSegment(samples: ShortArray, segment: Segment,
                    shiftFrames: Long = 0L, trimStart: Long = 0L,
                    trimEnd: Long = 0L, gainPercent: Float = 100f): ShortArray {
        if (samples.isEmpty()) return samples
        val from = segment.start.coerceIn(0L, samples.size.toLong())
        val to = segment.end.coerceIn(from, samples.size.toLong())
        val keepFrom = (from + trimStart.coerceAtLeast(0L)).coerceAtMost(to)
        val keepTo = (to - trimEnd.coerceAtLeast(0L)).coerceAtLeast(keepFrom)
        val piece = samples.copyOfRange(keepFrom.toInt(), keepTo.toInt())
        val gain = gainPercent.coerceIn(0f, 200f) / 100f
        if (gain != 1f) for (i in piece.indices)
            piece[i] = (piece[i] * gain).toInt()
                .coerceIn(-32768, 32767).toShort()
        var out = deleteSegment(samples, Segment(from, to))
        val dest = (keepFrom + shiftFrames).coerceAtLeast(0L)
        if (piece.isNotEmpty()) {
            val needed = dest + piece.size
            if (needed > out.size) out = out.copyOf(needed.toInt())
            piece.copyInto(out, dest.toInt())
        }
        var end = out.size
        while (end > 0 && out[end - 1].toInt() == 0) end--
        return if (end == out.size) out else out.copyOf(end)
    }

    /**
     * Picchi voce per lo schermo: una voce registrata piano dal microfono
     * del telefono deve comunque vedersi. Solo display, audio intatto.
     */
    fun displayPeaks(peaks: List<Float>): List<Float> {
        val peak = peaks.maxOrNull() ?: return peaks
        if (!peak.isFinite() || peak <= 0f) return peaks
        // Voce piano dal microfono telefono (picco ~300): deve vedersi
        // piena nella waveform. Solo display, audio intatto.
        val gain = min(200f, 0.95f / peak)
        if (gain <= 1f) return peaks
        return peaks.map { (it * gain).coerceIn(0f, 1f) }
    }

    /** Picco assoluto di un take, per distinguere vuoto da silenzioso. */
    fun takePeak(samples: ShortArray): Int {
        var peak = 0
        for (sample in samples) {
            val value = abs(sample.toInt())
            if (value > peak) peak = value
        }
        return peak
    }

    private fun isHeader(line: String): Boolean {
        val t = line.trim()
        if (t.startsWith("[") && t.endsWith("]") && t.length > 2) return true
        return t.endsWith(":") && t.length <= 30 &&
            t.dropLast(1).trim().split(Regex("\\s+")).size <= 3 &&
            !t.contains(',') && !t.contains('.')
    }

    /** Titolo dal testo: prima riga vera, saltando le intestazioni. */
    fun deriveTitle(lyrics: String): String? =
        lyrics.lines().map { it.trim().trim('\uFEFF') }
            .firstOrNull { it.isNotBlank() && !isHeader(it) }
            ?.take(60)?.takeIf { it.isNotBlank() }

    fun sanitizeFileName(title: String, suffix: String): String {
        val base = title.replace(Regex("[^\\p{L}\\p{N} _-]"), "").trim()
            .replace(Regex("\\s+"), " ").take(60).trim().ifBlank { "traccia" }
        return base + suffix
    }

    /** Header WAV PCM16 (44 byte), dataBytes noto a fine scrittura. */
    fun wavHeader(dataBytes: Int, channels: Int, sampleRate: Int = SAMPLE_RATE): ByteArray {
        require(dataBytes >= 0 && channels in 1..2 && sampleRate > 0) {
            "Header WAV non valido"
        }
        val h = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray(Charsets.US_ASCII)); h.putInt(36 + dataBytes)
        h.put("WAVE".toByteArray(Charsets.US_ASCII))
        h.put("fmt ".toByteArray(Charsets.US_ASCII)); h.putInt(16)
        h.putShort(1); h.putShort(channels.toShort())
        h.putInt(sampleRate); h.putInt(sampleRate * channels * 2)
        h.putShort((channels * 2).toShort()); h.putShort(16)
        h.put("data".toByteArray(Charsets.US_ASCII)); h.putInt(dataBytes)
        return h.array()
    }
}

/** Impostazioni mix salvate nel progetto: solo volumi/mute/monitor/conto. */
data class MixSettings(
    var beatVol: Float = 100f,
    val layerVol: FloatArray = FloatArray(Logic.LAYERS) { 100f },
    val layerMute: BooleanArray = BooleanArray(Logic.LAYERS),
    // Lucchetto per voce: bloccata non si tocca/elimina/sposta,
    // zoom timeline resta libero in sicurezza.
    val layerLock: BooleanArray = BooleanArray(Logic.LAYERS),
    val layerSolo: BooleanArray = BooleanArray(Logic.LAYERS),
    var beatMute: Boolean = false,
    var monitorOn: Boolean = true,
    var monitorVol: Float = 100f,
    var countIn: Boolean = true,
    var selectedLayer: Int = 0,
    var voiceCount: Int = Logic.DEFAULT_VOICES,
) {
    fun copyFrom(o: MixSettings) {
        beatVol = o.beatVol; monitorOn = o.monitorOn; monitorVol = o.monitorVol
        countIn = o.countIn; selectedLayer = o.selectedLayer
        voiceCount = o.voiceCount
        o.layerVol.copyInto(layerVol); o.layerMute.copyInto(layerMute)
        o.layerLock.copyInto(layerLock); o.layerSolo.copyInto(layerSolo)
        beatMute = o.beatMute
        sanitize()
    }

    /** Valori corrotti (NaN/infiniti/negativi da meta rovinati) mai in audio. */
    fun sanitize() {
        fun vol(v: Float, def: Float) =
            if (v.isFinite()) v.coerceIn(0f, 150f) else def
        beatVol = vol(beatVol, 100f)
        monitorVol = vol(monitorVol, 80f)
        for (i in layerVol.indices) layerVol[i] = vol(layerVol[i], 100f)
        selectedLayer = selectedLayer.coerceIn(0, Logic.LAYERS - 1)
        voiceCount = voiceCount.coerceIn(Logic.DEFAULT_VOICES, Logic.LAYERS)
        selectedLayer = selectedLayer.coerceIn(0, voiceCount - 1)
    }
}
