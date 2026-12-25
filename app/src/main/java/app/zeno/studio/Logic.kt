package app.zeno.studio

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Logica pura (niente Android): testabile in unit test, leggera sul telefono. */
object Logic {
    const val SAMPLE_RATE = 48000
    const val LAYERS = 3 // Lead, Doppia, Sporche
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
     * Posizione da cui partire col conto iniziale: prima del punch-in se c'è
     * spazio, altrimenti negativa (silenzio contato, il beat parte a 0).
     */
    fun countInStartFrame(punchFrame: Long, countIn: Boolean): Long =
        if (!countIn) punchFrame.coerceAtLeast(0L)
        else punchFrame - COUNT_IN_MS * SAMPLE_RATE / 1000

    /** Secondi di conto ancora da mostrare (3,2,1) o 0 se già al punch-in. */
    fun countInSecondsLeft(positionFrame: Long, punchFrame: Long): Int {
        val left = punchFrame - positionFrame
        if (left <= 0) return 0
        return ((left * 1000 / SAMPLE_RATE + 999) / 1000).toInt().coerceIn(1, 3)
    }

    /**
     * Mix di un blocco: beat (stereo, solo volume) + layer mono (volume/mute).
     * Nessun effetto. Scrive in [out] interleaved stereo, ritorna i frame.
     * [posFrame] può essere negativo durante il conto iniziale (silenzio).
     */
    fun mixBlock(
        out: ShortArray, frames: Int, posFrame: Long,
        beat: ShortArray?, beatVol: Float,
        layers: Array<ShortArray?>, layerVol: FloatArray, layerMute: BooleanArray,
        voiceOnly: Boolean, excludeLayer: Int = -1,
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
                for (layer in layers.indices) {
                    if (layer == excludeLayer) continue
                    if (layer < layerMute.size && layerMute[layer]) continue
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

    // ---- Registrazione a pezzi (spezzata comoda) ----

    enum class PieceSize { BARRA, QUATTRO_BARRE, SEZIONE }

    /** Un pezzo da registrare: barre di testo + intervallo sul beat. */
    data class Piece(
        val index: Int, val title: String, val bars: List<String>,
        val startFrame: Long, val endFrame: Long,
    )

    private fun isHeader(line: String): Boolean {
        val t = line.trim()
        if (t.startsWith("[") && t.endsWith("]") && t.length > 2) return true
        // "Ritornello:" / "Strofa 1:" sì; una barra che finisce con ':' no.
        return t.endsWith(":") && t.length <= 30 &&
            t.dropLast(1).trim().split(Regex("\\s+")).size <= 3 &&
            !t.contains(',') && !t.contains('.')
    }

    /** Titolo dal testo: prima barra vera, saltando le intestazioni sezione. */
    fun deriveTitle(lyrics: String): String? =
        lyrics.lines().map { it.trim().trim('\uFEFF') }
            .firstOrNull { it.isNotBlank() && !isHeader(it) }
            ?.take(60)?.takeIf { it.isNotBlank() }

    /**
     * Divide il testo in pezzi toccabili. [totalFrames] = durata beat (o
     * stima): il tempo è distribuito in proporzione alla lunghezza delle
     * barre (in rap le barre durano circa uguale). Senza testo: pezzi da
     * ~8 s sul beat, così si registra spezzato anche senza lyrics.
     */
    fun pieces(lyrics: String, size: PieceSize, totalFrames: Long): List<Piece> {
        val sections = mutableListOf<Pair<String, MutableList<String>>>()
        var current = "Inizio" to mutableListOf<String>()
        sections += current
        for (raw in lyrics.lines()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (isHeader(line)) {
                current = line.trim('[', ']', ':').trim().ifBlank { "Sezione" } to
                    mutableListOf()
                sections += current
            } else current.second += line
        }
        val groups = mutableListOf<Pair<String, List<String>>>()
        for ((name, bars) in sections) {
            if (bars.isEmpty()) continue
            when (size) {
                PieceSize.SEZIONE -> groups += name to bars.toList()
                PieceSize.BARRA -> bars.forEachIndexed { i, b ->
                    groups += "$name · barra ${i + 1}" to listOf(b)
                }
                PieceSize.QUATTRO_BARRE -> bars.chunked(4).forEachIndexed { i, chunk ->
                    val from = i * 4 + 1
                    groups += "$name · barre $from–${from + chunk.size - 1}" to chunk
                }
            }
        }
        val total = max(totalFrames, SAMPLE_RATE.toLong())
        if (groups.isEmpty()) {
            val chunk = 8L * SAMPLE_RATE
            val count = max(1, ((total + chunk - 1) / chunk).toInt())
            return (0 until count).map { i ->
                Piece(i, "Pezzo ${i + 1}", emptyList(),
                    i * chunk, min(total, (i + 1) * chunk))
            }
        }
        val weights = groups.map { (_, bars) ->
            bars.sumOf { max(10, it.length) }.toDouble()
        }
        val weightSum = weights.sum()
        var acc = 0.0
        var prevEnd = 0L
        return groups.mapIndexed { i, (title, bars) ->
            // Confini monotoni e dentro il beat: mai pezzi sovrapposti o
            // oltre la fine, anche con tante barre su un beat corto.
            val start = max(prevEnd, (total * acc / weightSum).toLong())
                .coerceAtMost(max(0L, total - 1))
            acc += weights[i]
            val rawEnd = if (i == groups.lastIndex) total
                else (total * acc / weightSum).toLong()
            val end = rawEnd.coerceIn(start + 1, total)
            prevEnd = end
            Piece(i, title, bars, start, end)
        }
    }

    /**
     * Mette il take solo dentro il pezzo [startFrame, endFrame): fuori dal
     * pezzo non tocca niente, dentro sostituisce tutto (rifai pulito).
     * Micro-fade 5 ms ai bordi: niente click/tagli strani nell'unione.
     */
    fun mergePiece(
        existing: ShortArray?, startFrame: Long, endFrame: Long,
        take: ShortArray,
    ): ShortArray {
        if (take.isEmpty()) return existing ?: ShortArray(0)
        val start = startFrame.coerceAtLeast(0L)
        val room = endFrame - start
        if (room <= 0) return existing ?: ShortArray(0)
        require(start + min(take.size.toLong(), room) <= Int.MAX_VALUE) {
            "Pezzo troppo lungo"
        }
        val len = min(take.size.toLong(), room).toInt()
        val size = max(existing?.size?.toLong() ?: 0L, start + len).toInt()
        val out = ShortArray(size)
        if (existing != null) System.arraycopy(existing, 0, out, 0, existing.size)
        // Svuota il pezzo prima: un rifai più corto non lascia code vecchie.
        val clearEnd = min(size.toLong(), max(start + len, endFrame)).toInt()
        for (i in start.toInt() until clearEnd) out[i] = 0
        System.arraycopy(take, 0, out, start.toInt(), len)
        val fade = min(240, len / 4) // 5 ms a 48 kHz
        if (fade > 0) {
            for (i in 0 until fade) {
                val g = i.toFloat() / fade
                out[start.toInt() + i] =
                    (out[start.toInt() + i] * g).roundToInt().toShort()
                val j = start.toInt() + len - 1 - i
                out[j] = (out[j] * g).roundToInt().toShort()
            }
        }
        return out
    }

    /** Vero se nel pezzo c'è già voce registrata (spunta "fatto"). */
    fun rangeHasAudio(data: ShortArray?, startFrame: Long, endFrame: Long): Boolean {
        if (data == null) return false
        val from = startFrame.coerceIn(0, data.size.toLong()).toInt()
        val to = endFrame.coerceIn(from.toLong(), data.size.toLong()).toInt()
        // Passo adattivo: pezzi corti controllati fitti (una parola breve
        // o piano non sfugge), pezzi lunghi a salti per restare istantanei.
        val step = max(1, min(97, (to - from) / 4000))
        var i = from
        while (i < to) {
            if (abs(data[i].toInt()) > 120) return true
            i += step
        }
        return false
    }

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
    val layerVol: FloatArray = floatArrayOf(100f, 85f, 90f),
    val layerMute: BooleanArray = BooleanArray(Logic.LAYERS),
    var monitorOn: Boolean = true,
    var monitorVol: Float = 80f,
    var countIn: Boolean = true,
    var selectedLayer: Int = 0,
    var pieceSizeOrdinal: Int = 1, // QUATTRO_BARRE
    var selectedPiece: Int = 0,
) {
    fun copyFrom(o: MixSettings) {
        beatVol = o.beatVol; monitorOn = o.monitorOn; monitorVol = o.monitorVol
        countIn = o.countIn; selectedLayer = o.selectedLayer
        pieceSizeOrdinal = o.pieceSizeOrdinal; selectedPiece = o.selectedPiece
        o.layerVol.copyInto(layerVol); o.layerMute.copyInto(layerMute)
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
        pieceSizeOrdinal = pieceSizeOrdinal.coerceIn(0, 2)
        selectedPiece = selectedPiece.coerceAtLeast(0)
    }
}
