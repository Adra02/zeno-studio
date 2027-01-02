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

    @Test fun contoInizialeBeatETakeSoloAllaScadenza() {
        val now = 10_000_000_000L
        val deadline = Logic.countInDeadlineNanos(now, countIn = true)
        assertEquals(now + 3_000_000_000L, deadline)
        assertEquals(now, Logic.countInDeadlineNanos(now, countIn = false))
        assertEquals(3, Logic.countInSecondsLeft(now, deadline))
        assertEquals(2, Logic.countInSecondsLeft(now + 1_000_000_000L, deadline))
        assertEquals(1, Logic.countInSecondsLeft(deadline - 1L, deadline))
        assertEquals(0, Logic.countInSecondsLeft(deadline, deadline))
        // Blocco interamente prima dello zero: tutto scartato.
        assertEquals(512, Logic.countInSkipSamples(512, deadline - 1L, deadline))
        // Blocco a cavallo: entra solo la parte dalla scadenza in poi.
        val halfBlockNanos = 256L * 1_000_000_000L / Logic.SAMPLE_RATE
        assertEquals(256, Logic.countInSkipSamples(
            512, deadline + halfBlockNanos, deadline))
        // Blocco dopo lo zero: nessun campione scartato.
        assertEquals(0, Logic.countInSkipSamples(
            512, deadline + 512L * 1_000_000_000L / Logic.SAMPLE_RATE,
            deadline))
    }

    @Test fun mixSoloVolumiEMuteNessunEffetto() {
        val beat = shortArrayOf(1000, -1000, 2000, -2000)
        val voce1 = shortArrayOf(500, 500)
        val layers = arrayOf<ShortArray?>(voce1, null, shortArrayOf(9999, 9999))
        val out = ShortArray(4)
        Logic.mixBlock(out, 2, 0, beat, 100f, layers,
            floatArrayOf(100f, 100f, 100f),
            booleanArrayOf(false, false, true), voiceOnly = false)
        // beat intatto + Voce 1, Voce 3 in mute esclusa
        assertArrayEquals(shortArrayOf(1500, -500, 2500, -1500), out)
        // stem voce: niente beat
        Logic.mixBlock(out, 2, 0, beat, 100f, layers,
            floatArrayOf(50f, 100f, 100f),
            booleanArrayOf(false, false, true), voiceOnly = true)
        assertArrayEquals(shortArrayOf(250, 250, 250, 250), out)
        // posizione negativa difensiva: silenzio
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
        assertEquals(-32767, out[0].toInt())
        assertEquals(-32767, out[1].toInt())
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

    @Test fun titoloSaltaIntestazioni() {
        assertEquals("te lo dico chiaro:",
            Logic.deriveTitle("[Strofa]\nte lo dico chiaro:\nquesta resta"))
    }
    @Test fun mixEscludeLayerArmatoEVolumiCorrotti() {
        val out = ShortArray(2)
        Logic.mixBlock(out, 1, 0, shortArrayOf(1000, 1000), Float.NaN,
            arrayOf(shortArrayOf(500), shortArrayOf(700), null),
            floatArrayOf(100f, Float.POSITIVE_INFINITY, 100f),
            BooleanArray(3), voiceOnly = false, excludeLayer = 0)
        // beat NaN = 0, Voce 1 esclusa (vecchio take muto mentre registri),
        // volume infinito = 0: silenzio, nessun crash.
        assertArrayEquals(shortArrayOf(0, 0), out)
    }

    @Test fun vociNumerateEwaveformLive() {
        assertEquals("Voce 1", Logic.voiceName(0))
        assertEquals("Voce 2", Logic.voiceName(1))
        assertEquals(0, Logic.livePeakIndex(0, 48000))
        assertEquals(60, Logic.livePeakIndex(24000, 48000))
        assertEquals(119, Logic.livePeakIndex(999999, 48000))
        val m = MixSettings(voiceCount = 3, selectedLayer = 2); m.sanitize()
        assertEquals(3, m.voiceCount); assertEquals(2, m.selectedLayer)
    }

    @Test fun takeVoce1SalvabileEwaveformVisibile() {
        // Voce piano dal microfono telefono: take vero, non vuoto/silenzioso.
        val take = ShortArray(4800) { i ->
            if (i % 100 == 0) 300 else 40
        }
        val merged = Logic.mergeTake(null, 0, take)
        assertEquals(take.size, merged.size)
        assertEquals(300, Logic.takePeak(merged))
        assertEquals(0, Logic.takePeak(ShortArray(100)))
        val peaks = Logic.peaks(merged, 120, stereo = false)
        val visible = Logic.displayPeaks(peaks)
        assertTrue(visible.max() > 0.9f)
        assertEquals(listOf(0f, 0f), Logic.displayPeaks(listOf(0f, 0f)))
    }

    @Test fun nomeFileConAccenti() {
        assertEquals("Città mia.mp3", Logic.sanitizeFileName("Città mia!", ".mp3"))
        val settings = MixSettings(beatVol = Float.NaN, selectedLayer = 99)
        settings.sanitize()
        assertEquals(100f, settings.beatVol)
        assertEquals(1, settings.selectedLayer) // solo Voce 1/2 di default
    }

    @Test fun importTestoZeno() {
        assertEquals(true, Logic.isTextImport("testo.txt", "testo.txt", "text/plain"))
        assertEquals(true, Logic.isTextImport("file", "testo.txt", "application/octet-stream"))
        assertEquals(false, Logic.isTextImport("beat.mp3", "beat.mp3", "audio/mpeg"))
    }

    // Simula l'intent ACTION_SEND_MULTIPLE di ZENO: EXTRA_TEXT + stream
    // [testo.txt, beat] (o ordine inverso), classificando e unendo come
    // fa ProjectStore.importShared. Il testo non deve mai sparire.
    private fun simulateImport(
        extraText: String?,
        streams: List<Triple<String, String, String?>>, // nome, mime, contenuto testo
    ): Pair<String, String> {
        var lyrics = extraText?.takeIf { it.isNotBlank() } ?: ""
        var beat = ""
        for ((name, type, content) in streams) {
            when (Logic.classifyImport(name, name, type)) {
                Logic.ImportKind.TEXT ->
                    lyrics = Logic.mergeLyrics(lyrics, content ?: "")
                Logic.ImportKind.AUDIO -> if (beat.isBlank()) beat = name
                Logic.ImportKind.UNKNOWN -> {
                    if (Logic.looksLikeText(content ?: "")) {
                        lyrics = Logic.mergeLyrics(lyrics, content ?: "")
                    } else if (beat.isBlank()) {
                        beat = name
                    }
                }
            }
        }
        return lyrics to beat
    }

    @Test fun intentTestoPiuBeatEntrambiGliOrdini() {
        val testo = "prima barra\nseconda barra"
        val streams = listOf(
            Triple("testo.txt", "text/plain", testo),
            Triple("beat.mp3", "audio/mpeg", null),
        )
        assertEquals(testo to "beat.mp3", simulateImport(testo, streams))
        assertEquals(testo to "beat.mp3", simulateImport(testo, streams.reversed()))
        // Senza EXTRA_TEXT (testo lungo): basta il file testo.txt.
        assertEquals(testo to "beat.mp3", simulateImport(null, streams))
        // File testo illeggibile/vuoto: resta EXTRA_TEXT, mai placeholder.
        val unreadable = listOf(
            Triple("testo.txt", "text/plain", ""),
            Triple("beat.mp3", "audio/mpeg", null),
        )
        assertEquals(testo to "beat.mp3", simulateImport(testo, unreadable))
        // Senza revisione non sostituisce un EXTRA_TEXT esistente col file:
        // evitare una vecchia copia più lunga che sovrascrive il nuovo testo.
        assertEquals("prima barra" to "beat.mp3",
            simulateImport("prima barra", streams))
        // Beat senza estensione/MIME con EXTRA_TEXT presente: non si
        // scarta, e' il beat (testo gia' arrivato dall'intent).
        val unknownBeat = listOf(Triple("file", "application/octet-stream", null))
        assertEquals(testo to "file", simulateImport(testo, unknownBeat))
        // Primo beat vince, il secondo audio non lo sostituisce.
        val twoBeats = listOf(
            Triple("testo.txt", "text/plain", testo),
            Triple("beat.mp3", "audio/mpeg", null),
            Triple("altro.mp3", "audio/mpeg", null),
        )
        assertEquals(testo to "beat.mp3", simulateImport(null, twoBeats))
    }

    @Test fun classificazioneNonMescolaTestoEBeat() {
        assertEquals(Logic.ImportKind.TEXT,
            Logic.classifyImport("testo.txt", "testo.txt", "application/octet-stream"))
        assertEquals(Logic.ImportKind.TEXT,
            Logic.classifyImport("file", "testo.txt", ""))
        assertEquals(Logic.ImportKind.AUDIO,
            Logic.classifyImport("beat.bin", "beat.bin", "application/octet-stream"))
        assertEquals(Logic.ImportKind.AUDIO,
            Logic.classifyImport("beat", "beat", "audio/mpeg"))
        assertEquals(Logic.ImportKind.UNKNOWN,
            Logic.classifyImport("file", "file", "application/octet-stream"))
    }

    @Test fun mergeLyricsPreservaLaVersionePiuCompleta() {
        assertEquals("testo vero", Logic.mergeLyrics("testo vero", ""))
        assertEquals("testo vero", Logic.mergeLyrics("", "testo vero"))
        assertEquals("bozza", Logic.mergeLyrics(
            "bozza", "versione completa"))
        // Regressione import ZENO: autosave vuoto non azzera il testo.
        assertEquals("testo vero", Logic.lyricsToSave("", "testo vero"))
        assertEquals("nuovo", Logic.lyricsToSave("nuovo", "vecchio"))
    }

    @Test fun mergeLyricsPiuBreveNonSostituisceUnaVersionePiuVecchia() {
        assertEquals("testo vecchio molto lungo",
            Logic.mergeLyricsByRevision("testo vecchio molto lungo", "nuova breve", 7L, 6L))
        assertEquals("nuova breve",
            Logic.mergeLyricsByRevision("testo vecchio molto lungo", "nuova breve", 7L, 8L))
        assertEquals("testo vecchio molto lungo",
            Logic.mergeLyricsByRevision("testo vecchio molto lungo", "nuova breve", 7L, 7L))
        assertEquals("", Logic.cleanServerNullableText(null))
        assertEquals("", Logic.cleanServerNullableText("null"))
        assertEquals("città", Logic.cleanServerNullableText(" città "))
        assertTrue(Logic.shouldConfirmReplacement(true, true))
        assertTrue(!Logic.shouldConfirmReplacement(false, true))
    }

    @Test fun offsetLatenaSelezioneETouchSlop() {
        assertEquals(0L, Logic.compensatedRecordingStartFrame(100, 300))
        assertEquals(5280L, Logic.compensatedRecordingStartFrame(19680, 300))
        assertEquals(-300, Logic.latencyOffsetFromWireLatency(-900))
        assertEquals(300, Logic.latencyOffsetFromWireLatency(900))
        assertTrue(Logic.isTimelineTap(8f, 12f))
        assertTrue(!Logic.isTimelineTap(13f, 12f))
        assertEquals(Logic.SAMPLE_RATE / 5L, Logic.segmentSelectionToleranceFrames())
    }

    @Test fun segmentazioneConIsteresiEMinimoSilenzio() {
        val sr = Logic.SAMPLE_RATE
        val samples = ShortArray(sr * 3)
        for (i in sr until sr + sr / 2) samples[i] = 1000
        for (i in sr * 2 until sr * 2 + sr / 20) samples[i] = 0
        val found = Logic.findSegmentsHysteresis(
            samples,
            enterThreshold = 500,
            exitThreshold = 100,
            minSilenceFrames = sr / 10,
            minSegmentFrames = sr / 10,
        )
        assertEquals(1, found.size)
        assertEquals(sr.toLong(), found[0].start)
    }

    @Test fun binarioNonDiventaTesto() {
        assertEquals(false, Logic.looksLikeText("MP3\u0000\u0001\u0002binario"))
        assertEquals(true, Logic.looksLikeText("barra uno\nbarra due, città"))
        assertEquals(false, Logic.looksLikeText("   \n "))
    }


    @Test fun waveformPezzoSoloAlSuoPunto() {
        // Beat 10 s, pezzo registrato solo tra 2 s e 4 s.
        val total = Logic.SAMPLE_RATE * 10L
        val layer = ShortArray(Logic.SAMPLE_RATE * 4)
        for (i in Logic.SAMPLE_RATE * 2 until Logic.SAMPLE_RATE * 4)
            layer[i] = 16000
        val peaks = Logic.peaksOverTotal(layer, 120, total)
        assertEquals(120, peaks.size)
        assertTrue(peaks[0] == 0f && peaks[12] == 0f) // prima: vuoto
        assertTrue(peaks[36] > 0.4f) // 3 s: dentro il pezzo
        assertTrue(peaks[60] == 0f && peaks[119] == 0f) // dopo: vuoto
    }

    @Test fun pezziTrovatiEdEliminatoSoloQuello() {
        val sr = Logic.SAMPLE_RATE
        val layer = ShortArray(sr * 8)
        for (i in sr until sr * 2) layer[i] = 9000 // pezzo 1: 1-2 s
        for (i in sr * 4 until sr * 5) layer[i] = 7000 // pezzo 2: 4-5 s
        val segments = Logic.findSegments(layer)
        assertEquals(2, segments.size)
        val tapped = Logic.segmentAt(segments, sr * 4L + 100)
        assertTrue(tapped != null)
        assertEquals(null, Logic.segmentAt(segments, sr * 3L))
        val cleaned = Logic.deleteSegment(layer, tapped!!)
        // Pezzo 2 via, pezzo 1 identico al suo posto.
        assertTrue(cleaned.copyOfRange(sr, sr * 2).all { it.toInt() == 9000 })
        assertTrue(cleaned.size <= sr * 2)
        assertEquals(1, Logic.findSegments(cleaned).size)
        // Eliminare l'unico pezzo = layer vuoto.
        val only = Logic.deleteSegment(cleaned, Logic.findSegments(cleaned)[0])
        assertEquals(0, only.size)
    }


    @Test fun zoomFinestraSegmentoAlPuntoEsatto() {
        val sr = Logic.SAMPLE_RATE
        val layer = ShortArray(sr * 10)
        for (i in sr * 4 until sr * 5) layer[i] = 16000 // pezzo 4-5 s
        // Finestra zoom 3-6 s: pezzo nel terzo centrale, fuori vuoto.
        val peaks = Logic.peaksWindow(layer, 90, sr * 10L,
            sr * 3L, sr * 6L, stereo = false)
        assertEquals(90, peaks.size)
        assertTrue(peaks[5] == 0f && peaks[85] == 0f)
        assertTrue(peaks[45] > 0.4f)
    }


    @Test fun lucchettoVoceSalvatoNelMix() {
        val mix = MixSettings()
        mix.layerLock[0] = true
        val copy = MixSettings().apply { copyFrom(mix) }
        assertTrue(copy.layerLock[0])
        assertTrue(!copy.layerLock[1])
    }

    @Test fun soloFaSuonareSoloLeVociInSolo() {
        val out = ShortArray(2)
        val layers = arrayOf<ShortArray?>(
            shortArrayOf(500), shortArrayOf(700), null)
        Logic.mixBlock(out, 1, 0, shortArrayOf(1000, 1000), 100f,
            layers, floatArrayOf(100f, 100f, 100f), BooleanArray(3),
            voiceOnly = false,
            layerSolo = booleanArrayOf(false, true, false))
        // Beat + sola Voce 2 in solo: Voce 1 fuori.
        assertArrayEquals(shortArrayOf(1700, 1700), out)
        // Stem con solo: niente beat, solo Voce 2.
        Logic.mixBlock(out, 1, 0, shortArrayOf(1000, 1000), 100f,
            layers, floatArrayOf(100f, 100f, 100f), BooleanArray(3),
            voiceOnly = true,
            layerSolo = booleanArrayOf(false, true, false))
        assertArrayEquals(shortArrayOf(700, 700), out)
        // Solo + mute insieme: il mute vince, silenzio voce.
        Logic.mixBlock(out, 1, 0, null, 100f,
            layers, floatArrayOf(100f, 100f, 100f),
            booleanArrayOf(false, true, false),
            voiceOnly = true,
            layerSolo = booleanArrayOf(false, true, false))
        assertArrayEquals(shortArrayOf(0, 0), out)
        val mix = MixSettings()
        mix.layerSolo[1] = true; mix.beatMute = true
        val copy = MixSettings().apply { copyFrom(mix) }
        assertTrue(copy.layerSolo[1] && copy.beatMute)
    }

    @Test fun testoImportatoAccentiMaiRotti() {
        val testo = "città perché già"
        assertEquals(testo,
            Logic.decodeTextBytes(testo.toByteArray(Charsets.UTF_8)))
        assertEquals(testo, Logic.decodeTextBytes(
            byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
                testo.toByteArray(Charsets.UTF_8)))
        // Windows-1252 da editor vecchio: accenti veri, niente �.
        assertEquals(testo, Logic.decodeTextBytes(testo.toByteArray(
            java.nio.charset.Charset.forName("windows-1252"))))
        assertEquals(testo, Logic.decodeTextBytes(
            testo.toByteArray(Charsets.UTF_16)))
    }

    @Test fun pezzoCortoSelezionabileAncheTocandoVicino() {
        val sr = Logic.SAMPLE_RATE
        val segments = listOf(Logic.Segment(sr * 2L, sr * 3L))
        assertEquals(segments[0],
            Logic.segmentNear(segments, sr * 3L + sr / 2, sr.toLong()))
        assertEquals(null,
            Logic.segmentNear(segments, sr * 6L, sr.toLong()))
    }

    @Test fun takeSilenziosoRiconosciuto() {
        // Il callback scarta il take a picco zero senza sovrascrivere
        // la voce buona sotto il punch-in: qui la base resta intatta.
        val base = shortArrayOf(9000, 9000, 9000, 9000)
        assertEquals(0, Logic.takePeak(ShortArray(4800)))
        assertTrue(Logic.takePeak(base) > 0)
    }

    @Test fun modificaPezzoSpostaTagliaVolume() {
        val base = shortArrayOf(0, 1000, 2000, 3000, 0, 0, 0, 0, 500)
        // Sposta +2, taglia 1 inizio, volume 50%: resta 1000,1500 a 4,5.
        val out = Logic.editSegment(base, Logic.Segment(1, 4),
            shiftFrames = 2, trimStart = 1, gainPercent = 50f)
        assertArrayEquals(shortArrayOf(0, 0, 0, 0, 1000, 1500, 0, 0, 500), out)
        // Taglia fine + volume 200 anti-clipping.
        val loud = Logic.editSegment(shortArrayOf(20000, 20000, 7),
            Logic.Segment(0, 2), trimEnd = 1, gainPercent = 200f)
        assertTrue(loud[0].toInt() in 32680..32700)
        assertEquals(0, loud[1].toInt())
        assertEquals(7, loud[2].toInt())
        // Lo spostamento non deve cancellare un'altra take: rifiuta la
        // destinazione occupata. Su una zona vuota il clamp a zero funziona.
        try {
            Logic.editSegment(base, Logic.Segment(6, 9), shiftFrames = -100)
            throw AssertionError("Uno spostamento non deve sovrascrivere una take")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("occupata"))
        }
        val empty = ShortArray(10).also { it[8] = 500 }
        val early = Logic.editSegment(empty, Logic.Segment(6, 9), shiftFrames = -100)
        assertEquals(500, early[2].toInt())
    }


    @Test fun panOffsetEProtezioneMix() {
        val out = ShortArray(6)
        Logic.mixBlock(out, 2, 0, null, 100f,
            arrayOf(shortArrayOf(1000, 1000)), floatArrayOf(100f),
            BooleanArray(1), voiceOnly = true,
            layerPan = floatArrayOf(1f), outOffsetFrames = 1)
        assertArrayEquals(shortArrayOf(0, 0, 0, 1000, 0, 1000), out)

        Logic.mixBlock(out, 1, 0, shortArrayOf(Short.MAX_VALUE, Short.MIN_VALUE),
            100f, emptyArray(), FloatArray(0), BooleanArray(0), voiceOnly = false)
        assertEquals(31749, out[0].toInt())
        assertEquals(-31749, out[1].toInt())
    }

    @Test fun divisioneManualeCreaDueClipSenzaAlterareAudio() {
        val samples = ShortArray(40000) { 1200 }
        val before = samples.copyOf()
        val segments = Logic.findSegments(samples, hardCuts = listOf(20000L))
        assertEquals(listOf(Logic.Segment(0, 20000), Logic.Segment(20000, 40000)), segments)
        assertArrayEquals(before, samples)
    }

    @Test fun duplicazioneNonSovrascriveTakeEsistenti() {
        val base = shortArrayOf(0, 100, 200, 300, 0, 0, 0, 0, 0, 0)
        val duplicated = Logic.duplicateSegment(base, Logic.Segment(1, 4), 5)
        assertArrayEquals(shortArrayOf(0, 100, 200, 300, 0, 0, 100, 200, 300, 0), duplicated)
        val occupied = shortArrayOf(0, 100, 200, 300, 0, 800, 900, 0)
        try {
            Logic.duplicateSegment(occupied, Logic.Segment(1, 4), 4)
            throw AssertionError("La duplicazione non deve sovrascrivere una take esistente")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("occupata"))
        }
    }

    @Test fun duplicaPezzoVoce1SuVoce2StessoPunto() {
        val voce1 = shortArrayOf(0, 0, 100, 200, 300, 0)
        val voce2Vuota = Logic.copySegmentToLayer(
            ShortArray(0), voce1, Logic.Segment(2, 5))
        assertArrayEquals(shortArrayOf(0, 0, 100, 200, 300), voce2Vuota)
        val voce2ConAltro = shortArrayOf(0, 0, 0, 0, 0, 0, 900)
        assertArrayEquals(
            shortArrayOf(0, 0, 100, 200, 300, 0, 900),
            Logic.copySegmentToLayer(voce2ConAltro, voce1, Logic.Segment(2, 5)))
        try {
            Logic.copySegmentToLayer(
                shortArrayOf(0, 0, 800, 0, 0), voce1, Logic.Segment(2, 5))
            throw AssertionError("Non deve sovrascrivere Voce 2")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("occupato"))
        }
    }

    @Test fun offsetEPanFannoParteDelMixPersistibileSenzaLoopAutomatico() {
        val source = MixSettings(recordOffsetMs = 125, loopStartFrame = 100,
            loopEndFrame = 200, loopEnabled = true).apply {
            layerPan[0] = -0.5f
        }
        val copy = MixSettings().apply { copyFrom(source) }
        assertEquals(125, copy.recordOffsetMs)
        // Registrazione manuale: eventuali vecchi campi loop vengono spenti.
        assertEquals(-1L, copy.loopStartFrame)
        assertEquals(-1L, copy.loopEndFrame)
        assertTrue(!copy.loopEnabled)
        assertEquals(-0.5f, copy.layerPan[0], 0.001f)
        copy.recordOffsetMs = 900
        copy.sanitize()
        assertEquals(300, copy.recordOffsetMs)
    }

    @Test fun analisiBeatBpmETonalita() {
        // Click a 120 BPM + accordo Mi bemolle minore (Eb-Gb-Bb).
        val seconds = 12
        val frames = Logic.SAMPLE_RATE * seconds
        val pcm = ShortArray(frames * 2)
        val freqs = listOf(155.56, 185.0, 233.08, 311.13)
        for (i in 0 until frames) {
            var v = 0.0
            for (f in freqs) v += sin(2 * PI * f * i / Logic.SAMPLE_RATE) * 1800
            val beatPos = i % (Logic.SAMPLE_RATE / 2)
            if (beatPos < 1200) v += (1200 - beatPos) * 12.0
            val sample = v.toInt().coerceIn(-30000, 30000).toShort()
            pcm[i * 2] = sample; pcm[i * 2 + 1] = sample
        }
        val info = Logic.analyzeBeat(pcm)
        assertTrue("BPM stimato ${info.bpm}", info.bpm in 116..124)
        assertEquals("Mi bemolle minore", info.key)
        assertEquals(0, Logic.analyzeBeat(ShortArray(100)).bpm)
        val mix = MixSettings(beatBpm = info.bpm, beatKey = info.key,
            exportName = "Mia traccia")
        val copy = MixSettings().apply { copyFrom(mix) }
        assertEquals(info.bpm, copy.beatBpm)
        assertEquals(info.key, copy.beatKey)
        assertEquals("Mia traccia", copy.exportName)
    }

    @Test fun copiaTuttaVoce1SuVoce2EInfoFlStudio() {
        val voce1 = shortArrayOf(0, 100, -200, 0)
        val copia = Logic.copyWholeLayer(voce1)
        assertArrayEquals(voce1, copia)
        copia[1] = 999
        assertEquals(100, voce1[1].toInt()) // copia indipendente
        try {
            Logic.copyWholeLayer(shortArrayOf(0, 0))
            throw AssertionError("Voce vuota non copiabile")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("vuota"))
        }
        val info = Logic.flStudioInfo("Vada come vada", "beat.mp3", 125,
            "Mi bemolle minore", Logic.SAMPLE_RATE * 10L, 2, true)
        assertTrue(info.contains("Zeno REC"))
        assertTrue(info.contains("BPM: 125"))
        assertTrue(info.contains("Tonalità: Mi bemolle minore"))
        assertTrue(info.contains("già allineati"))
    }

    @Test fun tempoPrecisoBarraBianca() {
        assertEquals("0:00.0", Logic.formatPreciseMs(0))
        assertEquals("0:05.4", Logic.formatPreciseMs(5_432))
        assertEquals("3:55.0", Logic.formatPreciseMs(235_000))
        assertEquals("0:00.0", Logic.formatPreciseMs(-500))
    }
}
