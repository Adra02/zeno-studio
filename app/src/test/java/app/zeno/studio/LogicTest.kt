package app.zeno.studio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

class LogicTest {

    @Test fun mergeTakePunchInSovrascriveDaPosizione() {
        val existing = shortArrayOf(1, 1, 1, 1, 1)
        val out = Logic.mergeTake(existing, 2, shortArrayOf(9, 9))
        assertArrayEquals(shortArrayOf(1, 1, 9, 9, 1), out)
    }

    @Test fun mergeTakeAllungaLayer() {
        val out = Logic.mergeTake(shortArrayOf(1), 3, shortArrayOf(7, 8))
        assertArrayEquals(shortArrayOf(1, 0, 0, 7, 8), out)
        assertArrayEquals(shortArrayOf(5), Logic.mergeTake(null, 0, shortArrayOf(5)))
        assertEquals(0, Logic.mergeTake(null, 0, ShortArray(0)).size)
    }

    @Test fun contoInizialePartePrimaOSilenzioContato() {
        val threeSec = 3L * Logic.SAMPLE_RATE
        assertEquals(0L, Logic.countInStartFrame(threeSec, countIn = true))
        assertEquals(-threeSec, Logic.countInStartFrame(0, countIn = true))
        assertEquals(1000L, Logic.countInStartFrame(1000, countIn = false))
        assertEquals(3, Logic.countInSecondsLeft(-threeSec, 0))
        assertEquals(1, Logic.countInSecondsLeft(-1, 0))
        assertEquals(0, Logic.countInSecondsLeft(0, 0))
        assertEquals(0, Logic.countInSecondsLeft(500, 0))
    }

    @Test fun mixSoloVolumiEMuteNessunEffetto() {
        val beat = shortArrayOf(1000, -1000, 2000, -2000)
        val lead = shortArrayOf(500, 500)
        val layers = arrayOf<ShortArray?>(lead, null, shortArrayOf(9999, 9999))
        val out = ShortArray(4)
        Logic.mixBlock(out, 2, 0, beat, 100f, layers,
            floatArrayOf(100f, 100f, 100f),
            booleanArrayOf(false, false, true), voiceOnly = false)
        // beat intatto + lead, sporche in mute escluse
        assertArrayEquals(shortArrayOf(1500, -500, 2500, -1500), out)
        // stem voce: niente beat
        Logic.mixBlock(out, 2, 0, beat, 100f, layers,
            floatArrayOf(50f, 100f, 100f),
            booleanArrayOf(false, false, true), voiceOnly = true)
        assertArrayEquals(shortArrayOf(250, 250, 250, 250), out)
        // conto iniziale (posizione negativa): silenzio
        Logic.mixBlock(out, 2, -100, beat, 100f, layers,
            floatArrayOf(100f, 100f, 100f), BooleanArray(3), voiceOnly = false)
        assertArrayEquals(shortArrayOf(0, 0, 0, 0), out)
    }

    @Test fun mixClippaSenzaOverflow() {
        val out = ShortArray(2)
        Logic.mixBlock(out, 1, 0, shortArrayOf(30000, -30000), 150f,
            arrayOf(shortArrayOf(30000), null, null),
            floatArrayOf(150f, 0f, 0f), BooleanArray(3), voiceOnly = false)
        assertEquals(32767, out[0].toInt())
        Logic.mixBlock(out, 1, 0, shortArrayOf(-30000, -30000), 150f,
            arrayOf(shortArrayOf(-30000), null, null),
            floatArrayOf(150f, 0f, 0f), BooleanArray(3), voiceOnly = false)
        assertEquals(-32768, out[0].toInt())
        assertEquals(-32768, out[1].toInt())
    }

    @Test fun peaksMonoEStereo() {
        val mono = ShortArray(1000) { if (it == 500) 32767 else 0 }
        val p = Logic.peaks(mono, 10, stereo = false)
        assertEquals(10, p.size)
        assertTrue(p.max() > 0.99f)
        assertTrue(Logic.peaks(ShortArray(0), 10, stereo = false).isEmpty())
        val stereo = shortArrayOf(0, 16384, 0, 0)
        assertTrue(Logic.peaks(stereo, 2, stereo = true)[0] > 0.49f)
    }

    @Test fun headerWavCorretto() {
        val h = Logic.wavHeader(400, 2)
        assertEquals(44, h.size)
        assertEquals("RIFF", String(h, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(h, 8, 4, Charsets.US_ASCII))
        assertEquals("data", String(h, 36, 4, Charsets.US_ASCII))
        val bb = java.nio.ByteBuffer.wrap(h).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(436, bb.getInt(4))
        assertEquals(48000, bb.getInt(24))
        assertEquals(400, bb.getInt(40))
    }

    @Test fun nomeFileExportPulito() {
        assertEquals("Mia Traccia-voce.mp3",
            Logic.sanitizeFileName("Mia Traccia!", "-voce.mp3"))
        assertEquals("traccia.wav", Logic.sanitizeFileName("!!!", ".wav"))
        assertEquals("traccia.mp3", Logic.sanitizeFileName("", ".mp3"))
    }

    @Test fun mp3VeroDaPcm() {
        // 0,5 s di sinusoide stereo: deve uscire un MP3 con frame validi.
        val frames = Logic.SAMPLE_RATE / 2
        val pcm = ShortArray(frames * 2)
        for (i in 0 until frames) {
            val v = (sin(2 * PI * 440 * i / Logic.SAMPLE_RATE) * 12000).toInt().toShort()
            pcm[i * 2] = v; pcm[i * 2 + 1] = v
        }
        val dest = File.createTempFile("studio-test", ".mp3")
        try {
            var pos = 0
            Mp3.encode(dest, frames.toLong(), { out ->
                if (pos >= frames) 0 else {
                    val n = minOf(out.size / 2, frames - pos)
                    System.arraycopy(pcm, pos * 2, out, 0, n * 2)
                    pos += n; n
                }
            })
            val bytes = dest.readBytes()
            assertTrue("MP3 troppo piccolo: ${bytes.size}", bytes.size > 1000)
            // ID3 o sync frame MPEG (0xFF 0xFB/0xF3/0xF2)
            val hasId3 = bytes.size > 3 && String(bytes, 0, 3, Charsets.US_ASCII) == "ID3"
            var hasSync = false
            for (i in 0 until minOf(bytes.size - 1, 4096)) {
                if (bytes[i] == 0xFF.toByte() &&
                    (bytes[i + 1].toInt() and 0xE0) == 0xE0) { hasSync = true; break }
            }
            assertTrue("Nessun frame MP3 valido", hasId3 || hasSync)
        } finally {
            dest.delete()
        }
    }

    @Test fun pezziDaTestoBarraQuattroSezione() {
        val lyrics = "[Strofa]\nuno due tre quattro\ncinque sei sette otto\n" +
            "nove dieci undici dodici\ntredici quattordici quindici sedici\n" +
            "[Ritornello]\nritorna ancora qui\nritorna ancora qui"
        val total = 60L * Logic.SAMPLE_RATE
        val quattro = Logic.pieces(lyrics, Logic.PieceSize.QUATTRO_BARRE, total)
        assertEquals(2, quattro.size)
        assertEquals(0L, quattro[0].startFrame)
        assertEquals(total, quattro[1].endFrame)
        assertEquals(quattro[0].endFrame, quattro[1].startFrame)
        assertEquals(6, Logic.pieces(lyrics, Logic.PieceSize.BARRA, total).size)
        val sezioni = Logic.pieces(lyrics, Logic.PieceSize.SEZIONE, total)
        assertEquals(2, sezioni.size)
        assertEquals("Ritornello", sezioni[1].title)
        // senza testo: pezzi da 8 s sul beat
        val vuoti = Logic.pieces("", Logic.PieceSize.QUATTRO_BARRE, total)
        assertEquals(8, vuoti.size)
        assertEquals(total, vuoti.last().endFrame)
    }

    @Test fun mergePieceRifaiPulitoSenzaCodeNeClick() {
        val existing = ShortArray(1000) { 1000 }
        val take = ShortArray(100) { 5000 }
        val out = Logic.mergePiece(existing, 200, 400, take)
        assertEquals(1000, out[199].toInt()) // fuori pezzo intatto
        assertEquals(0, out[200].toInt()) // fade-in: niente click
        assertEquals(5000, out[250].toInt())
        assertEquals(0, out[350].toInt()) // coda vecchia del pezzo cancellata
        assertEquals(1000, out[400].toInt()) // dopo il pezzo intatto
        assertTrue(Logic.rangeHasAudio(out, 200, 400))
        assertTrue(!Logic.rangeHasAudio(ShortArray(100), 0, 100))
        assertTrue(!Logic.rangeHasAudio(null, 0, 100))
    }

    @Test fun pezziMaiSovrappostiNeOltreBeat() {
        // Tante barre su beat corto: confini monotoni dentro il totale.
        val lyrics = (1..80).joinToString("\n") { "barra numero $it con parole" }
        val total = 10L * Logic.SAMPLE_RATE
        val pieces = Logic.pieces(lyrics, Logic.PieceSize.BARRA, total)
        assertEquals(80, pieces.size)
        assertEquals(0L, pieces.first().startFrame)
        assertEquals(total, pieces.last().endFrame)
        for (i in pieces.indices) {
            assertTrue(pieces[i].startFrame < pieces[i].endFrame)
            assertTrue(pieces[i].endFrame <= total)
            if (i > 0) assertEquals(pieces[i - 1].endFrame, pieces[i].startFrame)
        }
    }

    @Test fun barraCheFinisceConDuePuntiNonSparisce() {
        val lyrics = "[Strofa]\nte lo dico chiaro:\nquesta barra resta\nRitornello:\nritorna qui"
        val pieces = Logic.pieces(lyrics, Logic.PieceSize.SEZIONE,
            60L * Logic.SAMPLE_RATE)
        val allBars = pieces.flatMap { it.bars }
        assertTrue(allBars.contains("te lo dico chiaro:"))
        assertTrue(allBars.contains("questa barra resta"))
        assertEquals("te lo dico chiaro:", Logic.deriveTitle(lyrics))
    }

    @Test fun mergePieceIntervalloVuotoNonToccaNiente() {
        val existing = shortArrayOf(1, 2, 3)
        assertArrayEquals(existing,
            Logic.mergePiece(existing, 2, 2, shortArrayOf(9, 9)))
        assertArrayEquals(existing,
            Logic.mergePiece(existing, 3, 1, shortArrayOf(9, 9)))
    }

    @Test fun mixEscludeLayerArmatoEVolumiCorrotti() {
        val out = ShortArray(2)
        Logic.mixBlock(out, 1, 0, shortArrayOf(1000, 1000), Float.NaN,
            arrayOf(shortArrayOf(500), shortArrayOf(700), null),
            floatArrayOf(100f, Float.POSITIVE_INFINITY, 100f),
            BooleanArray(3), voiceOnly = false, excludeLayer = 0)
        // beat NaN = 0, lead escluso (vecchio take muto mentre registri),
        // volume infinito = 0: silenzio, nessun crash.
        assertArrayEquals(shortArrayOf(0, 0), out)
    }

    @Test fun nomeFileConAccentiERangeAudioPiano() {
        assertEquals("Città mia.mp3", Logic.sanitizeFileName("Città mia!", ".mp3"))
        val quiet = ShortArray(4800); quiet[100] = 500
        assertTrue(Logic.rangeHasAudio(quiet, 0, 4800))
        val settings = MixSettings(beatVol = Float.NaN, selectedLayer = 99)
        settings.sanitize()
        assertEquals(100f, settings.beatVol)
        assertEquals(2, settings.selectedLayer)
    }
}
