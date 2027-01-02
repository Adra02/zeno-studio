package app.zeno.studio

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.exp
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.roundToInt

/** Logica pura (niente Android): testabile in unit test, leggera sul telefono. */
object Logic {
    const val SAMPLE_RATE = 48000
    const val LAYERS = 8 // massimo voci registrabili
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
    /**
     * Guardia anti-azzeramento: il testo in Studio è solo lettura, quindi
     * un autosave vuoto/in gara non deve mai cancellare lyrics.txt vero.
     */
    fun lyricsToSave(newLyrics: String, existingOnDisk: String): String =
        if (newLyrics.isBlank() && existingOnDisk.isNotBlank()) existingOnDisk
        else newLyrics

    fun mergeLyrics(current: String, candidate: String): String = when {
        candidate.isBlank() -> current
        current.isBlank() -> candidate
        // Conservatore: senza revisione esplicita non sostituire una copia
        // più vecchia soltanto perché il nuovo payload è più corto/lungo.
        else -> current
    }

    /**
     * Le copie condivise usano la revisione, mai la lunghezza: una revisione
     * nuova più corta deve sostituire una bozza vecchia più lunga.
     */
    fun mergeLyricsByRevision(
        current: String,
        candidate: String,
        currentRevision: Long,
        candidateRevision: Long,
    ): String {
        if (candidate.isBlank()) return current
        if (current.isBlank()) return candidate
        if (candidateRevision > currentRevision) return candidate
        if (candidateRevision == currentRevision) return current
        return current
    }

    /** JSON/server nullable non deve mai diventare la stringa letterale "null". */
    fun cleanServerNullableText(value: String?): String =
        value?.takeUnless { it.isBlank() || it.equals("null", ignoreCase = true) }
            ?.trim().orEmpty()

    /** Compensazione offline a partire dal punch-in, sempre in frame coerenti. */
    fun compensatedRecordingStartFrame(punchFrame: Long, offsetMs: Int): Long =
        (punchFrame - offsetMs.toLong() * SAMPLE_RATE / 1000L).coerceAtLeast(0L)

    fun latencyOffsetFromWireLatency(wireLatencyMs: Int): Int =
        wireLatencyMs.coerceIn(-300, 300)

    fun shouldConfirmReplacement(hasExistingWork: Boolean, hasIncomingWork: Boolean): Boolean =
        hasExistingWork && hasIncomingWork

    /** Touch timeline: distinguere un tap da uno scroll usando lo slop Android. */
    fun isTimelineTap(horizontalTravelPx: Float, touchSlopPx: Float): Boolean =
        kotlin.math.abs(horizontalTravelPx) <= touchSlopPx

    /** Selezione clip: tolleranza breve, mai 1s sulla linea iniziale. */
    fun segmentSelectionToleranceFrames(): Long = SAMPLE_RATE / 5L

    /** Segmentation hysteresis: enter threshold + exit threshold and minimum silence. */
    fun findSegmentsHysteresis(
        samples: ShortArray,
        enterThreshold: Int,
        exitThreshold: Int = enterThreshold / 2,
        minSilenceFrames: Int = SAMPLE_RATE / 10,
        minSegmentFrames: Int = SAMPLE_RATE / 10,
    ): List<Segment> {
        if (samples.isEmpty()) return emptyList()
        val enter = enterThreshold.coerceAtLeast(1)
        val exit = exitThreshold.coerceIn(0, enter)
        val segments = mutableListOf<Segment>()
        var start = -1
        var lastLoud = -1
        var lastPeak = false
        for (i in samples.indices) {
            val loud = abs(samples[i].toInt())
            val active = if (start < 0) loud >= enter
                else if (lastPeak) loud >= exit else loud >= enter
            lastPeak = active
            if (active) {
                if (start < 0) start = i
                lastLoud = i
            } else if (start >= 0 && i - lastLoud >= minSilenceFrames) {
                if (lastLoud + 1 - start >= minSegmentFrames)
                    segments += Segment(start.toLong(), (lastLoud + 1).toLong())
                start = -1; lastLoud = -1
            }
        }
        if (start >= 0 && lastLoud + 1 - start >= minSegmentFrames)
            segments += Segment(start.toLong(), (lastLoud + 1).toLong())
        return segments
    }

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
        val end = try { Math.addExact(start, take.size.toLong()) }
            catch (_: ArithmeticException) {
                throw IllegalArgumentException("Take troppo lungo")
            }
        require(end <= Int.MAX_VALUE.toLong()) { "Take troppo lungo" }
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
        layerPan: FloatArray = FloatArray(0),
        outOffsetFrames: Int = 0,
    ) {
        val offset = outOffsetFrames.coerceIn(0, out.size / 2)
        val safeFrames = frames.coerceIn(0, out.size / 2 - offset)
        val bg = if (voiceOnly || !beatVol.isFinite()) 0f
            else beatVol.coerceIn(0f, 200f) / 100f
        val anySolo = layerSolo.any { it }
        for (i in 0 until safeFrames) {
            val f = posFrame + i
            var l = 0f; var r = 0f
            if (f >= 0) {
                if (beat != null && bg != 0f && f * 2 + 1 < beat.size) {
                    l += beat[(f * 2).toInt()] * bg
                    r += beat[(f * 2 + 1).toInt()] * bg
                }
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
                        val pan = layerPan.getOrNull(layer)
                            ?.takeIf { it.isFinite() }?.coerceIn(-1f, 1f) ?: 0f
                        // Pan lineare semplice: centro invariato, estremi L/R.
                        val left = if (pan > 0f) 1f - pan else 1f
                        val right = if (pan < 0f) 1f + pan else 1f
                        val v = data[f.toInt()] * (vol / 100f)
                        l += v * left; r += v * right
                    }
                }
            }
            out[(offset + i) * 2] = protectedMixSample(l)
            out[(offset + i) * 2 + 1] = protectedMixSample(r)
        }
    }

    /**
     * Soft-knee di sicurezza sul bus stereo: sotto -0,77 dBFS il segnale
     * resta identico; sopra la soglia la curva comprime progressivamente
     * e si avvicina al full-scale senza il taglio duro del vecchio clamp.
     * È protezione del mix/export, non un effetto applicato ai file voce.
     */
    private fun protectedMixSample(value: Float): Short {
        if (!value.isFinite()) return 0
        val magnitude = abs(value)
        val threshold = 30_000f
        val headroom = 32_767f - threshold
        val limited = if (magnitude <= threshold) magnitude else
            threshold + headroom * (1f - exp(-(magnitude - threshold) / headroom))
        val signed = if (value < 0f) -limited else limited
        return signed.roundToInt().coerceIn(-32767, 32767).toShort()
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

    /** Un segmento registrato: dal punto di punch-in
     *  a quello in cui si è fermato (frame sul beat). */
    data class Segment(val start: Long, val end: Long)

    /**
     * Tratti registrati in un layer: voce vera separata da
     * silenzio. Funziona anche sui take vecchi senza metadati: tocchi
     * il pezzo sbagliato ed elimini solo quello, il resto resta.
     */
    fun findSegments(samples: ShortArray, threshold: Int = 80,
                     gapFrames: Int = SAMPLE_RATE / 2,
                     minFrames: Int = SAMPLE_RATE / 10,
                     hardCuts: List<Long> = emptyList()): List<Segment> {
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
        if (hardCuts.isEmpty() || out.isEmpty()) return out
        // I tagli espliciti sono metadati di clip persistenti: dividono
        // la selezione senza inserire silenzio o alterare i campioni.
        val cuts = hardCuts.asSequence().filter { it > 0L && it < samples.size }
            .distinct().sorted().toList()
        if (cuts.isEmpty()) return out
        return buildList {
            for (segment in out) {
                var partStart = segment.start
                for (cut in cuts) {
                    if (cut > partStart && cut < segment.end) {
                        add(Segment(partStart, cut))
                        partStart = cut
                    }
                }
                add(Segment(partStart, segment.end))
            }
        }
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
        val safeGain = if (gainPercent.isFinite()) gainPercent.coerceIn(0f, 200f) else 100f
        val gain = safeGain / 100f
        if (gain != 1f) for (i in piece.indices)
            piece[i] = protectedMixSample(piece[i] * gain)
        var out = deleteSegment(samples, Segment(from, to))
        val rawDest = try { Math.addExact(keepFrom, shiftFrames) }
            catch (_: ArithmeticException) {
                throw IllegalArgumentException("Spostamento fuori dai limiti")
            }
        val dest = rawDest.coerceAtLeast(0L)
        if (piece.isNotEmpty()) {
            val needed = try { Math.addExact(dest, piece.size.toLong()) }
                catch (_: ArithmeticException) {
                    throw IllegalArgumentException("Pezzo troppo lungo")
                }
            require(needed <= Int.MAX_VALUE.toLong()) { "Pezzo troppo lungo" }
            val end = needed.toInt()
            val start = dest.toInt()
            // Una forma d'onda piatta non può contenere due clip sovrapposte:
            // rifiuta lo spostamento invece di cancellare un'altra take.
            for (i in start until min(end, out.size)) {
                if ((i < from.toInt() || i >= to.toInt()) && out[i].toInt() != 0) {
                    throw IllegalArgumentException("Posizione occupata: sposta il pezzo in un punto vuoto")
                }
            }
            if (needed > out.size) out = out.copyOf(end)
            piece.copyInto(out, start)
        }
        var end = out.size
        while (end > 0 && out[end - 1].toInt() == 0) end--
        return if (end == out.size) out else out.copyOf(end)
    }

    /** Duplica un segmento senza rimuovere l'originale; destinazione clampata a zero. */
    fun duplicateSegment(samples: ShortArray, segment: Segment,
                         shiftFrames: Long): ShortArray {
        if (samples.isEmpty()) return samples
        val from = segment.start.coerceIn(0L, samples.size.toLong())
        val to = segment.end.coerceIn(from, samples.size.toLong())
        if (to <= from) return samples
        val copy = samples.copyOfRange(from.toInt(), to.toInt())
        val rawDest = try { Math.addExact(from, shiftFrames) }
            catch (_: ArithmeticException) {
                throw IllegalArgumentException("Destinazione duplicazione fuori dai limiti")
            }
        val dest = rawDest.coerceAtLeast(0L)
        require(dest != from) { "Scegli una posizione diversa dall'originale" }
        val end = try { Math.addExact(dest, copy.size.toLong()) }
            catch (_: ArithmeticException) {
                throw IllegalArgumentException("Duplicazione troppo lunga")
            }
        require(end <= Int.MAX_VALUE.toLong()) { "Duplicazione troppo lunga" }
        require(end <= from || dest >= to) {
            "La copia si sovrappone all'originale: scegli un punto più lontano"
        }
        val out = if (end > samples.size) samples.copyOf(end.toInt())
            else samples.copyOf()
        for (i in dest.toInt() until min(end.toInt(), out.size)) {
            require(out[i].toInt() == 0) {
                "Posizione occupata: duplica il pezzo in un punto vuoto"
            }
        }
        copy.copyInto(out, dest.toInt())
        return out
    }


    /** Copia un pezzo su un'altra voce allo stesso punto esatto. */
    fun copySegmentToLayer(destination: ShortArray, source: ShortArray,
                           segment: Segment): ShortArray {
        val from = segment.start.coerceIn(0L, source.size.toLong())
        val to = segment.end.coerceIn(from, source.size.toLong())
        require(to > from) { "Pezzo vuoto" }
        require(to <= Int.MAX_VALUE.toLong()) { "Pezzo troppo lungo" }
        val out = if (to > destination.size) destination.copyOf(to.toInt())
            else destination.copyOf()
        for (i in from.toInt() until min(to.toInt(), destination.size)) {
            require(destination[i].toInt() == 0) {
                "Punto già occupato sull'altra voce: libera quel pezzo prima"
            }
        }
        source.copyInto(out, from.toInt(), from.toInt(), to.toInt())
        return out
    }

    /** Copia completa e indipendente di una voce (doppia intera). */
    fun copyWholeLayer(source: ShortArray?): ShortArray {
        require(source != null && source.isNotEmpty() && takePeak(source) > 0) {
            "Voce 1 vuota: registra prima di copiarla"
        }
        return source.copyOf()
    }

    /** Scheda leggibile dentro lo ZIP per FL Studio. */
    fun flStudioInfo(title: String, beatName: String, bpm: Int, key: String,
                     totalFrames: Long, voiceCount: Int,
                     hasBeat: Boolean): String {
        val seconds = totalFrames.toDouble() / SAMPLE_RATE
        return buildString {
            appendLine("Zeno REC - progetto per FL Studio")
            appendLine("Titolo: ${title.ifBlank { "Traccia" }}")
            appendLine("Beat: ${beatName.ifBlank { if (hasBeat) "beat importato" else "nessun beat" }}")
            appendLine("BPM: ${if (bpm > 0) bpm.toString() else "non riconosciuto"}")
            appendLine("Tonalità: ${key.ifBlank { "non riconosciuta" }}")
            appendLine("Sample rate: $SAMPLE_RATE Hz")
            appendLine("Durata stem: ${"%.3f".format(seconds)} secondi")
            appendLine("Voci incluse: ${voiceCount.coerceIn(1, LAYERS)}")
            appendLine()
            appendLine("Come usarlo in FL Studio:")
            appendLine("1. Imposta il BPM del progetto FL Studio sul valore qui sopra.")
            appendLine("2. Trascina Beat e voci nella Playlist, tutti all'inizio (0:00).")
            appendLine("3. Gli stem WAV hanno la stessa lunghezza e sono già allineati.")
            appendLine("4. Sono registrazioni pulite: volumi, mute e solo dell'app non sono applicati.")
            appendLine("5. Il testo è nel file Testo.txt.")
        }
    }

    data class BeatAnalysis(val bpm: Int, val key: String)

    /**
     * Stima BPM e tonalità dal PCM stereo del beat (48 kHz), tutta
     * offline. BPM: inviluppo degli attacchi + autocorrelazione
     * 60-180. Tonalità: cromagramma FFT confrontato coi profili
     * maggiore/minore. È una stima: in editor si può correggere a mano.
     */
    fun analyzeBeat(samples: ShortArray): BeatAnalysis {
        val frames = samples.size / 2
        if (frames < SAMPLE_RATE * 4) return BeatAnalysis(0, "")
        val useFrames = min(frames, SAMPLE_RATE * 120)
        fun mono(frame: Int): Double =
            (samples[frame * 2].toInt() + samples[frame * 2 + 1].toInt()) / 65536.0

        // --- BPM ---
        val hop = SAMPLE_RATE / 100 // 10 ms
        val envSize = useFrames / hop
        val onset = DoubleArray(envSize)
        var prevEnergy = 0.0
        for (i in 0 until envSize) {
            var sum = 0.0
            var f = i * hop
            val end = min(useFrames, f + hop)
            while (f < end) { val v = mono(f); sum += v * v; f += 8 }
            val energy = ln(1.0 + sum)
            onset[i] = max(0.0, energy - prevEnergy)
            prevEnergy = energy
        }
        val mean = onset.average()
        for (i in onset.indices) onset[i] = max(0.0, onset[i] - mean * 0.5)
        var bestBpm = 0; var bestScore = -1.0
        for (bpm in 60..180) {
            val lag = (6000.0 / bpm).toInt().coerceAtLeast(1)
            var score = 0.0; var norm = 0.0
            var i = lag
            while (i < envSize) {
                score += onset[i] * onset[i - lag]
                norm += onset[i] * onset[i]
                i++
            }
            if (norm <= 0.0) continue
            // Preferenza morbida per tempi trap/rap comuni, senza
            // schiacciare mezzi/doppi tempi veri.
            val prior = exp(-((ln(bpm / 125.0)).pow(2)) / (2 * 0.45 * 0.45))
            val total = score / norm * (0.72 + 0.28 * prior)
            if (total > bestScore) { bestScore = total; bestBpm = bpm }
        }

        // --- Tonalità: cromagramma FFT su mono decimato a 12 kHz ---
        val decim = 4
        val rate = SAMPLE_RATE / decim
        val win = 8192
        val chroma = DoubleArray(12)
        var start = 0
        val maxStart = useFrames - win * decim
        while (start <= maxStart) {
            val re = DoubleArray(win); val im = DoubleArray(win)
            for (i in 0 until win) {
                val hann = 0.5 - 0.5 * cos(2 * Math.PI * i / (win - 1))
                re[i] = mono(start + i * decim) * hann
            }
            fft(re, im)
            for (bin in 1 until win / 2) {
                val freq = bin.toDouble() * rate / win
                if (freq < 50.0 || freq > 2000.0) continue
                val mag = sqrt(re[bin] * re[bin] + im[bin] * im[bin])
                if (mag <= 0.0) continue
                val midi = 69.0 + 12.0 * log2(freq / 440.0)
                val pc = ((midi.roundToInt() % 12) + 12) % 12
                // Bassi/pad pesano più degli armonici acuti.
                chroma[pc] += ln(1.0 + mag) / sqrt(freq / 110.0)
            }
            start += win * decim / 2
        }
        val major = doubleArrayOf(6.35,2.23,3.48,2.33,4.38,4.09,2.52,5.19,2.39,3.66,2.29,2.88)
        val minor = doubleArrayOf(6.33,2.68,3.52,5.38,2.60,3.53,2.54,4.75,3.98,2.69,3.34,3.17)
        val names = arrayOf("Do","Do#","Re","Mi bemolle","Mi","Fa","Fa#",
            "Sol","La bemolle","La","Si bemolle","Si")
        var bestKey = ""; var bestKeyScore = Double.NEGATIVE_INFINITY
        val chromaMean = chroma.average()
        for (rootNote in 0..11) {
            for ((profile, mode) in listOf(major to "maggiore", minor to "minore")) {
                var score = 0.0
                for (i in 0..11) score += (chroma[(rootNote + i) % 12] - chromaMean) * profile[i]
                if (score > bestKeyScore) {
                    bestKeyScore = score
                    bestKey = "${names[rootNote]} $mode"
                }
            }
        }
        return BeatAnalysis(bestBpm, if (chroma.max() > 0.0) bestKey else "")
    }

    private fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2 * Math.PI / len
            val wr = cos(ang); val wi = sin(ang)
            var i = 0
            while (i < n) {
                var cwr = 1.0; var cwi = 0.0
                for (k in 0 until len / 2) {
                    val ur = re[i + k]; val ui = im[i + k]
                    val vr = re[i + k + len / 2] * cwr - im[i + k + len / 2] * cwi
                    val vi = re[i + k + len / 2] * cwi + im[i + k + len / 2] * cwr
                    re[i + k] = ur + vr; im[i + k] = ui + vi
                    re[i + k + len / 2] = ur - vr; im[i + k + len / 2] = ui - vi
                    val nextWr = cwr * wr - cwi * wi
                    cwi = cwr * wi + cwi * wr; cwr = nextWr
                }
                i += len
            }
            len = len shl 1
        }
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
        require(dataBytes >= 0 && dataBytes <= Int.MAX_VALUE - 36 &&
            channels in 1..2 && sampleRate in 1..192000) {
            "Header WAV non valido o troppo grande"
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

/** Impostazioni mix, pan e offset manuale salvate nel progetto. */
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
    /** Offset manuale take in ms: positivo anticipa la voce dopo la cattura. */
    var recordOffsetMs: Int = 0,
    val layerPan: FloatArray = FloatArray(Logic.LAYERS),
    var loopStartFrame: Long = -1L,
    var loopEndFrame: Long = -1L,
    var loopEnabled: Boolean = false,
    var beatBpm: Int = 0,
    var beatKey: String = "",
    var exportName: String = "",
) {
    fun copyFrom(o: MixSettings) {
        beatVol = o.beatVol; monitorOn = o.monitorOn; monitorVol = o.monitorVol
        countIn = o.countIn; selectedLayer = o.selectedLayer
        voiceCount = o.voiceCount; recordOffsetMs = o.recordOffsetMs
        loopStartFrame = o.loopStartFrame; loopEndFrame = o.loopEndFrame
        loopEnabled = o.loopEnabled
        beatBpm = o.beatBpm; beatKey = o.beatKey; exportName = o.exportName
        o.layerVol.copyInto(layerVol); o.layerMute.copyInto(layerMute)
        o.layerLock.copyInto(layerLock); o.layerSolo.copyInto(layerSolo)
        o.layerPan.copyInto(layerPan)
        beatMute = o.beatMute
        sanitize()
    }

    /** Valori corrotti (NaN/infiniti/negativi da meta rovinati) mai in audio. */
    fun sanitize() {
        fun vol(v: Float, def: Float) =
            if (v.isFinite()) v.coerceIn(0f, 150f) else def
        beatVol = vol(beatVol, 100f)
        monitorVol = vol(monitorVol, 80f)
        recordOffsetMs = recordOffsetMs.coerceIn(-300, 300)
        for (i in layerVol.indices) {
            layerVol[i] = vol(layerVol[i], 100f)
            layerPan[i] = if (layerPan[i].isFinite()) layerPan[i].coerceIn(-1f, 1f) else 0f
        }
        // Registrazione sempre manuale: niente loop/punch-out automatico.
        // I campi restano solo per compatibilità con meta già scritti.
        loopStartFrame = -1L; loopEndFrame = -1L; loopEnabled = false
        beatBpm = if (beatBpm in 40..240) beatBpm else 0
        beatKey = beatKey.trim().take(40)
        exportName = exportName.trim().take(80)
        selectedLayer = selectedLayer.coerceIn(0, Logic.LAYERS - 1)
        voiceCount = voiceCount.coerceIn(Logic.DEFAULT_VOICES, Logic.LAYERS)
        selectedLayer = selectedLayer.coerceIn(0, voiceCount - 1)
    }
}
