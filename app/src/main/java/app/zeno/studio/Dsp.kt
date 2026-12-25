package app.zeno.studio

import kotlin.math.*

/**
 * Catena voce pura Kotlin (niente dipendenze): Auto-Tune (YIN + pitch shift
 * granulare), gate, saturazione, compressore, EQ 3 bande, de-esser, echo,
 * riverbero. Processa SOLO la voce: il beat non passa mai da qui.
 * Stessa catena per monitor realtime, riproduzione ed export.
 */
enum class Scale(val label: String, val degrees: IntArray) {
    MINOR("Minore", intArrayOf(0, 2, 3, 5, 7, 8, 10)),
    MAJOR("Maggiore", intArrayOf(0, 2, 4, 5, 7, 9, 11)),
    MINOR_PENT("Pent. minore", intArrayOf(0, 3, 5, 7, 10)),
    MAJOR_PENT("Pent. maggiore", intArrayOf(0, 2, 4, 7, 9)),
    CHROMATIC("Cromatica", intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11)),
}

val NOTE_NAMES = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")

data class FxParams(
    var autotuneOn: Boolean = true,
    var amount: Float = 80f,          // 0..100 forza correzione
    var retuneMs: Float = 40f,        // velocità aggancio nota
    var keyRoot: Int = 9,             // A
    var scale: Scale = Scale.MINOR,
    var gate: Float = 20f,            // 0..100
    var saturation: Float = 10f,      // 0..100
    var comp: Float = 50f,            // 0..100
    var eqLow: Float = 0f,            // dB -12..+12
    var eqMid: Float = 0f,
    var eqHigh: Float = 2f,
    var deesser: Float = 40f,         // 0..100
    var echoMix: Float = 15f,         // 0..100
    var echoMs: Float = 320f,
    var reverbMix: Float = 18f,       // 0..100
    var voiceVol: Float = 100f,       // 0..150
    var beatVol: Float = 85f,         // 0..150
) {
    fun copyFrom(o: FxParams) {
        autotuneOn = o.autotuneOn; amount = o.amount; retuneMs = o.retuneMs
        keyRoot = o.keyRoot; scale = o.scale; gate = o.gate
        saturation = o.saturation; comp = o.comp; eqLow = o.eqLow
        eqMid = o.eqMid; eqHigh = o.eqHigh; deesser = o.deesser
        echoMix = o.echoMix; echoMs = o.echoMs; reverbMix = o.reverbMix
        voiceVol = o.voiceVol; beatVol = o.beatVol
    }
}

object Presets {
    val names = listOf("Naturale forte", "Ritornello", "Hard Tune", "Pulita", "Cathedral", "Off")
    fun apply(name: String, p: FxParams) {
        when (name) {
            "Naturale forte" -> { p.autotuneOn = true; p.amount = 80f; p.retuneMs = 45f; p.comp = 50f; p.echoMix = 12f; p.reverbMix = 16f; p.saturation = 10f; p.eqHigh = 2f }
            "Ritornello" -> { p.autotuneOn = true; p.amount = 95f; p.retuneMs = 25f; p.comp = 60f; p.echoMix = 22f; p.reverbMix = 26f; p.saturation = 14f; p.eqHigh = 3f }
            "Hard Tune" -> { p.autotuneOn = true; p.amount = 100f; p.retuneMs = 5f; p.comp = 55f; p.echoMix = 15f; p.reverbMix = 18f }
            "Pulita" -> { p.autotuneOn = true; p.amount = 55f; p.retuneMs = 70f; p.comp = 35f; p.echoMix = 5f; p.reverbMix = 8f; p.saturation = 0f }
            "Cathedral" -> { p.autotuneOn = true; p.amount = 85f; p.retuneMs = 40f; p.echoMix = 30f; p.echoMs = 420f; p.reverbMix = 55f }
            "Off" -> { p.autotuneOn = false; p.echoMix = 0f; p.reverbMix = 0f; p.saturation = 0f; p.comp = 0f }
        }
    }
}

/** Nota MIDI più vicina dentro la scala. */
fun snapMidi(midi: Double, root: Int, scale: Scale): Double {
    val base = floor(midi).toInt()
    var best = midi; var bestDist = Double.MAX_VALUE
    for (cand in base - 6..base + 6) {
        val deg = ((cand - root) % 12 + 12) % 12
        if (deg in scale.degrees) {
            val d = abs(cand - midi)
            if (d < bestDist) { bestDist = d; best = cand.toDouble() }
        }
    }
    return best
}

fun freqToMidi(f: Double): Double = 69.0 + 12.0 * (ln(f / 440.0) / ln(2.0))
fun midiToFreq(m: Double): Double = 440.0 * 2.0.pow((m - 69.0) / 12.0)

/** Rilevatore pitch YIN semplificato, finestra 2048 @48k (serve per 65 Hz). */
class PitchDetector(private val sampleRate: Int = 48000) {
    private val window = 2048
    private val buf = FloatArray(window)
    private var filled = 0
    var lastFreq: Double = 0.0; private set
    var confidence: Double = 0.0; private set

    /** Ritorna frequenza stimata o 0 se non voce. */
    fun detect(input: FloatArray, offset: Int, length: Int): Double {
        var i = 0
        while (i < length) {
            val take = min(window - filled, length - i)
            System.arraycopy(input, offset + i, buf, filled, take)
            filled += take; i += take
            if (filled == window) {
                analyze()
                // scorri di metà finestra
                System.arraycopy(buf, window / 2, buf, 0, window / 2)
                filled = window / 2
            }
        }
        return lastFreq
    }

    private fun analyze() {
        var energy = 0.0
        for (v in buf) energy += v * v
        val rms = sqrt(energy / window)
        if (rms < 0.004) { lastFreq = 0.0; confidence = 0.0; return }
        val minPeriod = sampleRate / 1000   // 1000 Hz
        val maxPeriod = sampleRate / 65     // 65 Hz
        val half = window / 2
        var bestPeriod = -1; var bestVal = Double.MAX_VALUE
        val diff = DoubleArray(maxPeriod + 1)
        for (tau in minPeriod..maxPeriod) {
            var sum = 0.0
            var j = 0
            while (j < half) {
                val d = (buf[j] - buf[j + tau]).toDouble()
                sum += d * d; j++
            }
            diff[tau] = sum
        }
        // cumulative mean normalized difference (YIN)
        var running = 0.0
        var chosen = -1
        for (tau in minPeriod..maxPeriod) {
            running += diff[tau]
            val cmnd = if (running > 0) diff[tau] * (tau - minPeriod + 1) / running else 1.0
            if (cmnd < bestVal) { bestVal = cmnd; bestPeriod = tau }
            if (cmnd < 0.12 && chosen < 0) { chosen = tau; break }
        }
        val period = if (chosen > 0) chosen else bestPeriod
        if (period <= 0 || bestVal > 0.35) { lastFreq = 0.0; confidence = 0.0; return }
        // interpolazione parabolica
        var shift = 0.0
        if (period in (minPeriod + 1) until maxPeriod) {
            val a = diff[period - 1]; val b = diff[period]; val c = diff[period + 1]
            val denom = a - 2 * b + c
            if (denom != 0.0) shift = 0.5 * (a - c) / denom
        }
        lastFreq = sampleRate / (period + shift)
        confidence = (1.0 - bestVal).coerceIn(0.0, 1.0)
    }

    fun reset() { filled = 0; lastFreq = 0.0; confidence = 0.0; buf.fill(0f) }
}

/**
 * Pitch shift granulare overlap-add: grana 1024, hop 256.
 * Latenza intrinseca ~1024 campioni (21 ms @48k): dichiarata, non nascosta.
 */
class GranularPitchShifter {
    private val grain = 1024
    private val hop = 256
    private val ring = FloatArray(8192)
    private var writePos = 0L
    private val outRing = FloatArray(8192)
    private val outNorm = FloatArray(8192)
    private var readPos = 0L
    private var nextGrainAt = 0L
    private val hann = FloatArray(grain) { i -> (0.5 - 0.5 * cos(2.0 * PI * i / (grain - 1))).toFloat() }
    @Volatile var ratio: Double = 1.0

    val latencySamples: Int get() = grain

    fun reset() {
        ring.fill(0f); outRing.fill(0f); outNorm.fill(0f)
        writePos = 0; readPos = 0; nextGrainAt = 0; ratio = 1.0
    }

    /** Processa in-place mono. */
    fun process(buf: FloatArray, offset: Int, length: Int) {
        for (i in 0 until length) {
            ring[(writePos % ring.size).toInt()] = buf[offset + i]
            writePos++
            if (writePos >= nextGrainAt + grain) {
                renderGrain()
                nextGrainAt += hop
            }
            val idx = (readPos % outRing.size).toInt()
            val norm = outNorm[idx]
            buf[offset + i] = if (norm > 0.001f) outRing[idx] / norm else 0f
            outRing[idx] = 0f; outNorm[idx] = 0f
            readPos++
        }
    }

    private fun renderGrain() {
        val r = ratio.coerceIn(0.5, 2.0)
        // centro grana ancorato a nextGrainAt: leggi a velocità r attorno al centro
        val centerIn = nextGrainAt + grain / 2
        val centerOut = nextGrainAt + grain / 2
        for (i in 0 until grain) {
            val srcPos = centerIn + ((i - grain / 2) * r)
            val s0 = floor(srcPos).toLong()
            val frac = (srcPos - s0).toFloat()
            val a = ring[((s0 % ring.size + ring.size) % ring.size).toInt()]
            val b = ring[(((s0 + 1) % ring.size + ring.size) % ring.size).toInt()]
            val v = a + (b - a) * frac
            val outIdx = (((centerOut - grain / 2 + i) % outRing.size + outRing.size) % outRing.size).toInt()
            val w = hann[i]
            outRing[outIdx] += v * w
            outNorm[outIdx] += w
        }
    }
}

private class Biquad {
    private var b0 = 1.0; private var b1 = 0.0; private var b2 = 0.0
    private var a1 = 0.0; private var a2 = 0.0
    private var x1 = 0.0; private var x2 = 0.0; private var y1 = 0.0; private var y2 = 0.0
    fun peaking(sr: Int, freq: Double, q: Double, gainDb: Double) {
        val a = 10.0.pow(gainDb / 40.0)
        val w = 2 * PI * freq / sr
        val alpha = sin(w) / (2 * q)
        val cw = cos(w)
        b0 = 1 + alpha * a; b1 = -2 * cw; b2 = 1 - alpha * a
        val a0 = 1 + alpha / a; a1 = -2 * cw / a0; a2 = (1 - alpha / a) / a0
        b0 /= a0; b1 /= a0; b2 /= a0
    }
    fun lowShelf(sr: Int, freq: Double, gainDb: Double) {
        val a = 10.0.pow(gainDb / 40.0)
        val w = 2 * PI * freq / sr
        val alpha = sin(w) / 2 * sqrt(2.0)
        val cw = cos(w); val sq = 2 * sqrt(a) * alpha
        b0 = a * ((a + 1) - (a - 1) * cw + sq)
        b1 = 2 * a * ((a - 1) - (a + 1) * cw)
        b2 = a * ((a + 1) - (a - 1) * cw - sq)
        val a0 = (a + 1) + (a - 1) * cw + sq
        a1 = -2 * ((a - 1) + (a + 1) * cw) / a0
        a2 = ((a + 1) + (a - 1) * cw - sq) / a0
        b0 /= a0; b1 /= a0; b2 /= a0
    }
    fun highShelf(sr: Int, freq: Double, gainDb: Double) {
        val a = 10.0.pow(gainDb / 40.0)
        val w = 2 * PI * freq / sr
        val alpha = sin(w) / 2 * sqrt(2.0)
        val cw = cos(w); val sq = 2 * sqrt(a) * alpha
        b0 = a * ((a + 1) + (a - 1) * cw + sq)
        b1 = -2 * a * ((a - 1) + (a + 1) * cw)
        b2 = a * ((a + 1) + (a - 1) * cw - sq)
        val a0 = (a + 1) - (a - 1) * cw + sq
        a1 = 2 * ((a - 1) - (a + 1) * cw) / a0
        a2 = ((a + 1) - (a - 1) * cw - sq) / a0
        b0 /= a0; b1 /= a0; b2 /= a0
    }
    fun process(x: Float): Float {
        val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
        x2 = x1; x1 = x.toDouble(); y2 = y1; y1 = y
        return y.toFloat()
    }
    fun reset() { x1 = 0.0; x2 = 0.0; y1 = 0.0; y2 = 0.0 }
}

/** Riverbero Schroeder leggero: 4 comb + 2 allpass, stereo decorrelato. */
private class Reverb(private val sr: Int) {
    private val combLensL = intArrayOf(1557, 1617, 1491, 1422)
    private val combLensR = intArrayOf(1617, 1557, 1422, 1491)
    private val combsL = combLensL.map { FloatArray(it * sr / 44100) }
    private val combsR = combLensR.map { FloatArray(it * sr / 44100) }
    private val idxL = IntArray(4); private val idxR = IntArray(4)
    private val apLens = intArrayOf(225, 556)
    private val apsL = apLens.map { FloatArray(it * sr / 44100) }
    private val apsR = apLens.map { FloatArray((it + 23) * sr / 44100) }
    private val apIdxL = IntArray(2); private val apIdxR = IntArray(2)

    fun process(x: Float, out: FloatArray) {
        var l = 0f; var r = 0f
        for (c in 0..3) {
            val bl = combsL[c]; val il = idxL[c]
            val yl = bl[il]; bl[il] = x + yl * 0.78f; idxL[c] = (il + 1) % bl.size; l += yl
            val br = combsR[c]; val ir = idxR[c]
            val yr = br[ir]; br[ir] = x + yr * 0.78f; idxR[c] = (ir + 1) % br.size; r += yr
        }
        l *= 0.25f; r *= 0.25f
        for (a in 0..1) {
            val bl = apsL[a]; val il = apIdxL[a]
            val yl = -0.5f * l + bl[il]; bl[il] = l + 0.5f * yl; apIdxL[a] = (il + 1) % bl.size; l = yl
            val br = apsR[a]; val ir = apIdxR[a]
            val yr = -0.5f * r + br[ir]; br[ir] = r + 0.5f * yr; apIdxR[a] = (ir + 1) % br.size; r = yr
        }
        out[0] = l; out[1] = r
    }
    fun reset() {
        combsL.forEach { it.fill(0f) }; combsR.forEach { it.fill(0f) }
        apsL.forEach { it.fill(0f) }; apsR.forEach { it.fill(0f) }
    }
}

/**
 * Catena voce completa. processMonoStereo: input mono, output stereo
 * interleaved in [out] (lunghezza >= length*2). Solo voce.
 */
class VoiceChain(private val sampleRate: Int = 48000) {
    val params = FxParams()
    private val detector = PitchDetector(sampleRate)
    private val shifter = GranularPitchShifter()
    private var currentRatio = 1.0
    private var targetRatio = 1.0
    private var hpPrevIn = 0f; private var hpPrevOut = 0f
    private var gateEnv = 0f
    private var compEnv = 0f
    private val eqLow = Biquad(); private val eqMid = Biquad(); private val eqHigh = Biquad()
    private var eqDirty = true
    private var deessHpPrevIn = 0f; private var deessHpPrevOut = 0f; private var deessEnv = 0f
    private val echoBuf = FloatArray(sampleRate * 2)
    private var echoPos = 0
    private val reverb = Reverb(sampleRate)
    private val revOut = FloatArray(2)
    private val scratch = FloatArray(8192)

    @Volatile var detectedFreq: Double = 0.0; private set
    @Volatile var correctionSemitones: Double = 0.0; private set
    val autotuneLatencySamples: Int get() = shifter.latencySamples + 512

    fun markEqDirty() { eqDirty = true }

    fun reset() {
        detector.reset(); shifter.reset(); reverb.reset()
        echoBuf.fill(0f); echoPos = 0
        hpPrevIn = 0f; hpPrevOut = 0f; gateEnv = 0f; compEnv = 0f
        deessHpPrevIn = 0f; deessHpPrevOut = 0f; deessEnv = 0f
        eqLow.reset(); eqMid.reset(); eqHigh.reset()
        currentRatio = 1.0; targetRatio = 1.0
        detectedFreq = 0.0; correctionSemitones = 0.0
    }

    fun process(input: FloatArray, offset: Int, length: Int, outStereo: FloatArray) {
        val p = params
        val work = if (length <= scratch.size) scratch else FloatArray(length)
        System.arraycopy(input, offset, work, 0, length)

        // High-pass 70 Hz (pulizia)
        val hpAlpha = 0.991f
        for (i in 0 until length) {
            val x = work[i]
            val y = hpAlpha * (hpPrevOut + x - hpPrevIn)
            hpPrevIn = x; hpPrevOut = y; work[i] = y
        }
        // Gate morbido
        val gateThresh = (p.gate / 100f) * 0.02f
        for (i in 0 until length) {
            val a = abs(work[i])
            gateEnv += if (a > gateEnv) 0.01f * (a - gateEnv) else 0.0005f * (a - gateEnv)
            if (gateThresh > 0f && gateEnv < gateThresh) {
                work[i] *= (gateEnv / gateThresh).coerceIn(0f, 1f)
            }
        }
        // Auto-Tune
        if (p.autotuneOn && p.amount > 0f) {
            val f = detector.detect(work, 0, length)
            detectedFreq = f
            if (f > 0) {
                val midi = freqToMidi(f)
                val snapped = snapMidi(midi, p.keyRoot, p.scale)
                val semis = (snapped - midi) * (p.amount / 100.0)
                correctionSemitones = semis
                targetRatio = 2.0.pow(semis / 12.0)
            }
            // retune: smoothing esponenziale del rapporto
            val tauSamples = max(1.0, p.retuneMs / 1000.0 * sampleRate)
            val k = 1.0 - exp(-length / tauSamples)
            currentRatio += (targetRatio - currentRatio) * k
            shifter.ratio = currentRatio
            shifter.process(work, 0, length)
        } else {
            detectedFreq = detector.detect(work, 0, length)
            correctionSemitones = 0.0
            // shifter bypassato: niente latenza extra quando è spento
        }
        // Saturazione leggera
        if (p.saturation > 0f) {
            val drive = 1f + p.saturation / 100f * 3f
            val norm = tanh(drive.toDouble()).toFloat()
            for (i in 0 until length) work[i] = tanh((work[i] * drive).toDouble()).toFloat() / norm
        }
        // Compressore (soglia -18 dB, ratio da amount, makeup)
        if (p.comp > 0f) {
            val ratio = 1f + p.comp / 100f * 7f
            val thresh = 0.126f
            val makeup = 1f + p.comp / 100f * 0.9f
            for (i in 0 until length) {
                val a = abs(work[i])
                compEnv += if (a > compEnv) 0.005f * (a - compEnv) else 0.0003f * (a - compEnv)
                var g = 1f
                if (compEnv > thresh) {
                    val over = compEnv / thresh
                    g = (over.pow(1f / ratio - 1f))
                }
                work[i] *= g * makeup
            }
        }
        // EQ
        if (eqDirty) {
            eqLow.lowShelf(sampleRate, 120.0, p.eqLow.toDouble())
            eqMid.peaking(sampleRate, 1000.0, 0.9, p.eqMid.toDouble())
            eqHigh.highShelf(sampleRate, 6000.0, p.eqHigh.toDouble())
            eqDirty = false
        }
        for (i in 0 until length) {
            work[i] = eqHigh.process(eqMid.process(eqLow.process(work[i])))
        }
        // De-esser: energia sopra ~6 kHz -> attenua solo quella banda
        if (p.deesser > 0f) {
            val amt = p.deesser / 100f
            for (i in 0 until length) {
                val x = work[i]
                val hp = 0.55f * (deessHpPrevOut + x - deessHpPrevIn)
                deessHpPrevIn = x; deessHpPrevOut = hp
                val a = abs(hp)
                deessEnv += if (a > deessEnv) 0.02f * (a - deessEnv) else 0.001f * (a - deessEnv)
                if (deessEnv > 0.03f) {
                    val cut = ((deessEnv - 0.03f) * 6f).coerceIn(0f, 0.8f) * amt
                    work[i] = x - hp * cut
                }
            }
        }
        // Echo + riverbero -> stereo
        val echoDelay = (p.echoMs / 1000f * sampleRate).toInt().coerceIn(1, echoBuf.size - 1)
        val echoMix = p.echoMix / 100f * 0.55f
        val revMix = p.reverbMix / 100f * 0.7f
        val vol = p.voiceVol / 100f
        for (i in 0 until length) {
            val dry = work[i]
            val echoIdx = (echoPos - echoDelay + echoBuf.size) % echoBuf.size
            val echo = echoBuf[echoIdx]
            echoBuf[echoPos] = dry + echo * 0.35f
            echoPos = (echoPos + 1) % echoBuf.size
            reverb.process(dry + echo * echoMix * 0.5f, revOut)
            var l = dry + echo * echoMix + revOut[0] * revMix
            var r = dry + echo * echoMix * 0.92f + revOut[1] * revMix
            l *= vol; r *= vol
            // limiter morbido finale voce (mai clip duro)
            outStereo[i * 2] = softClip(l)
            outStereo[i * 2 + 1] = softClip(r)
        }
    }

    private fun softClip(x: Float): Float =
        if (x > 0.95f) 0.95f + 0.04f * (1f - exp(-(x - 0.95f) * 8f))
        else if (x < -0.95f) -0.95f - 0.04f * (1f - exp((x + 0.95f) * 8f))
        else x
}
