package app.zeno.studio

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class DspTest {
    private fun sine(freq: Double, seconds: Double, amp: Float = 0.5f): FloatArray {
        val n = (48000 * seconds).toInt()
        return FloatArray(n) { (amp * sin(2 * PI * freq * it / 48000)).toFloat() }
    }

    @Test fun pitchDetectorFindsA4() {
        val d = PitchDetector()
        val input = sine(440.0, 0.5)
        var f = 0.0
        var i = 0
        while (i < input.size) {
            val n = min(512, input.size - i)
            f = d.detect(input, i, n); i += n
        }
        assertTrue("freq=$f", abs(f - 440.0) < 6.0)
    }

    @Test fun pitchDetectorFindsLowVoice() {
        val d = PitchDetector()
        val input = sine(110.0, 0.5)
        var f = 0.0; var i = 0
        while (i < input.size) {
            val n = min(512, input.size - i)
            f = d.detect(input, i, n); i += n
        }
        assertTrue("freq=$f", abs(f - 110.0) < 4.0)
    }

    @Test fun silenceIsNotVoice() {
        val d = PitchDetector()
        assertEquals(0.0, d.detect(FloatArray(4096), 0, 4096), 0.001)
    }

    @Test fun snapToMinorScale() {
        // A minore: C# (61) non è in scala -> C (60) o D (62)
        val snapped = snapMidi(61.0, 9, Scale.MINOR)
        assertTrue(snapped == 60.0 || snapped == 62.0)
        // A (69) resta
        assertEquals(69.0, snapMidi(69.1, 9, Scale.MINOR), 0.001)
    }

    @Test fun autotuneMovesOffNoteTowardScale() {
        val chain = VoiceChain()
        chain.params.autotuneOn = true
        chain.params.amount = 100f; chain.params.retuneMs = 5f
        chain.params.keyRoot = 9; chain.params.scale = Scale.MINOR
        chain.params.echoMix = 0f; chain.params.reverbMix = 0f
        chain.params.comp = 0f; chain.params.gate = 0f; chain.params.saturation = 0f
        // 466 Hz = A# , fuori scala A minore -> deve correggere verso A o B
        val input = sine(466.16, 1.0)
        val out = FloatArray(512 * 2)
        var i = 0
        while (i < input.size) {
            val n = min(512, input.size - i)
            chain.process(input, i, n, out); i += n
        }
        assertTrue("correzione=${chain.correctionSemitones}",
            abs(chain.correctionSemitones) > 0.5)
        assertTrue("freq=${chain.detectedFreq}", abs(chain.detectedFreq - 466.16) < 12.0)
    }

    @Test fun voiceChainOutputNotSilentAndBounded() {
        val chain = VoiceChain()
        val input = sine(220.0, 0.5, 0.8f)
        val out = FloatArray(512 * 2)
        var peak = 0f; var i = 0
        while (i < input.size) {
            val n = min(512, input.size - i)
            chain.process(input, i, n, out)
            for (v in out) { assertTrue(v.isFinite()); peak = max(peak, abs(v)) }
            i += n
        }
        assertTrue("peak=$peak", peak > 0.05f)
        assertTrue("peak=$peak", peak <= 1.01f)
    }

    @Test fun eqChangesOutput() {
        fun render(eqHigh: Float): Double {
            val chain = VoiceChain()
            chain.params.autotuneOn = false; chain.params.comp = 0f
            chain.params.echoMix = 0f; chain.params.reverbMix = 0f
            chain.params.gate = 0f; chain.params.saturation = 0f
            chain.params.eqHigh = eqHigh; chain.markEqDirty()
            val input = sine(8000.0, 0.3, 0.3f)
            val out = FloatArray(512 * 2)
            var energy = 0.0; var i = 0
            while (i < input.size) {
                val n = min(512, input.size - i)
                chain.process(input, i, n, out)
                if (i > 4800) for (j in 0 until n) energy += out[j * 2] * out[j * 2]
                i += n
            }
            return energy
        }
        assertTrue(render(12f) > render(-12f) * 2)
    }

    @Test fun presetsApply() {
        val p = FxParams()
        Presets.apply("Hard Tune", p)
        assertEquals(100f, p.amount, 0.01f)
        Presets.apply("Off", p)
        assertFalse(p.autotuneOn)
    }
}
