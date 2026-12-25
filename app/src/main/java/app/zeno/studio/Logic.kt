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
        voiceOnly: Boolean,
    ) {
        val bg = if (voiceOnly) 0f else beatVol / 100f
        for (i in 0 until frames) {
            val f = posFrame + i
            var l = 0f; var r = 0f
            if (f >= 0) {
                if (beat != null && bg != 0f && f * 2 + 1 < beat.size) {
                    l += beat[(f * 2).toInt()] * bg
                    r += beat[(f * 2 + 1).toInt()] * bg
                }
                for (layer in layers.indices) {
                    if (layerMute[layer]) continue
                    val data = layers[layer] ?: continue
                    if (f < data.size) {
                        val v = data[f.toInt()] * (layerVol[layer] / 100f)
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

    fun sanitizeFileName(title: String, suffix: String): String {
        val base = title.replace(Regex("[^A-Za-z0-9 _-]"), "").trim()
            .replace(Regex("\\s+"), " ").take(60).ifBlank { "traccia" }
        return base + suffix
    }

    /** Header WAV PCM16 (44 byte), dataBytes noto a fine scrittura. */
    fun wavHeader(dataBytes: Int, channels: Int, sampleRate: Int = SAMPLE_RATE): ByteArray {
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
) {
    fun copyFrom(o: MixSettings) {
        beatVol = o.beatVol; monitorOn = o.monitorOn; monitorVol = o.monitorVol
        countIn = o.countIn; selectedLayer = o.selectedLayer
        o.layerVol.copyInto(layerVol); o.layerMute.copyInto(layerMute)
    }
}
