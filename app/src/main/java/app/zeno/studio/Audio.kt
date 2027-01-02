package app.zeno.studio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Build
import android.os.Process
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** PCM stereo interleaved 16-bit a 48 kHz. Picchi precalcolati fuori UI. */
class BeatPcm(val samples: ShortArray, val name: String) {
    val frames: Int get() = samples.size / 2
    val durationMs: Long get() = frames * 1000L / Logic.SAMPLE_RATE
    val peaks: List<Float> = Logic.peaks(samples, 120, stereo = true)
}

/**
 * Decodifica beat (mp3/m4a/wav/ogg/flac) in PCM 48k stereo.
 * Buffer ShortArray crescente: niente boxing, niente blocchi UI
 * (chiamare solo da thread IO). Tetto 10 minuti per la memoria del telefono.
 */
object BeatDecoder {
    private const val MAX_FRAMES = Logic.SAMPLE_RATE * 60 * 10

    /** Budget prudente per il PCM: non consumare tutto l'heap dell'app. */
    private fun decodeMemoryBudgetBytes(): Long =
        (Runtime.getRuntime().maxMemory() * 0.45).toLong().coerceAtLeast(8L * 1024 * 1024)

    /**
     * Beat già decodificato in cache PCM su disco: alla riapertura del
     * progetto niente decodifica MP3, play/record partono subito.
     * Cache valida solo se lunghezza+mtime del beat coincidono.
     */
    fun decodeCached(file: File, name: String, cache: File): BeatPcm {
        val stamp = file.length().toString() + ":" + file.lastModified()
        runCatching {
            if (cache.isFile && cache.length() > 64) {
                RandomAccessFile(cache, "r").use { raf ->
                    val head = ByteArray(64); raf.readFully(head)
                    val txt = String(head, Charsets.US_ASCII).trim()
                    if (txt == "ZBPCM1:$stamp") {
                        val bytes = raf.length() - 64
                        // Mappa il file e copia una sola volta nel buffer
                        // PCM finale: evita un ByteArray intermedio completo.
                        if (bytes in 4..minOf(MAX_FRAMES.toLong() * 4,
                                decodeMemoryBudgetBytes()) && bytes % 4L == 0L) {
                            val mapped = raf.channel.map(
                                java.nio.channels.FileChannel.MapMode.READ_ONLY,
                                64, bytes)
                            val shorts = ShortArray((bytes / 2).toInt())
                            mapped.order(ByteOrder.LITTLE_ENDIAN)
                                .asShortBuffer().get(shorts)
                            if (shorts.isNotEmpty()) return BeatPcm(shorts, name)
                        }
                    }
                }
            }
        }
        val pcm = decode(file, name)
        runCatching {
            cache.parentFile?.mkdirs()
            val tmp = File(cache.parentFile, "beat.pcm.tmp")
            BufferedOutputStream(FileOutputStream(tmp)).use { out ->
                out.write(("ZBPCM1:$stamp").padEnd(64, ' ')
                    .toByteArray(Charsets.US_ASCII))
                Wav.writeShorts(out, pcm.samples, pcm.samples.size)
            }
            if (!tmp.renameTo(cache)) { tmp.copyTo(cache, overwrite = true); tmp.delete() }
        }
        return pcm
    }

    fun decode(file: File, name: String): BeatPcm {
        // WAV PCM (beat esportato da DAW/ZENO): MediaExtractor su alcuni
        // telefoni non lo apre, il parser diretto è sicuro e veloce.
        if (isWav(file)) return decodeWav(file, name)
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            var track = -1; var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if ((f.getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) {
                    track = i; format = f; break
                }
            }
            require(track >= 0 && format != null) { "Nessuna traccia audio nel file" }
            extractor.selectTrack(track)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            var srcRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var srcCh = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            require(srcRate in 8000..192000 && srcCh in 1..8) {
                "Beat con formato audio non supportato"
            }
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
            val codec = MediaCodec.createDecoderByType(mime)
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                var raw = ShortArray(1 shl 20)
                var rawSize = 0
                val info = MediaCodec.BufferInfo()
                var inputDone = false; var outputDone = false; var guard = 0
                var lastProgress = System.currentTimeMillis()
                while (!outputDone && guard++ < 4_000_000) {
                    if (System.currentTimeMillis() - lastProgress > 15_000) {
                        throw IllegalStateException("Beat non decodificabile (codec fermo)")
                    }
                    if (!inputDone) {
                        val idx = codec.dequeueInputBuffer(10_000)
                        if (idx >= 0) {
                            val buf = codec.getInputBuffer(idx)!!
                            val size = extractor.readSampleData(buf, 0)
                            if (size < 0) {
                                codec.queueInputBuffer(idx, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(idx, 0, size, extractor.sampleTime, 0)
                                extractor.advance(); lastProgress = System.currentTimeMillis()
                            }
                        }
                    }
                    val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val f = codec.outputFormat
                            srcRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            srcCh = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            require(srcRate in 8000..192000 && srcCh in 1..8) {
                                "Beat con formato audio non supportato"
                            }
                            if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                                pcmEncoding = f.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            }
                        }
                        outIdx >= 0 -> {
                            val buf = codec.getOutputBuffer(outIdx)!!
                            buf.order(ByteOrder.LITTLE_ENDIAN)
                            buf.position(info.offset); buf.limit(info.offset + info.size)
                            val bytesPerSample = when (pcmEncoding) {
                                AudioFormat.ENCODING_PCM_FLOAT -> 4
                                AudioFormat.ENCODING_PCM_32BIT -> 4
                                AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
                                AudioFormat.ENCODING_PCM_8BIT -> 1
                                else -> 2
                            }
                            val count = buf.remaining() / bytesPerSample
                            // Il buffer MediaCodec può avere capacità fino al doppio
                            // dei campioni validi; stereo intermedio e ricampionamento
                            // richiedono altre copie. Rifiuta prima di esaurire l'heap.
                            val bytesPerFrameWorstCase =
                                if (srcCh == 2 && srcRate == Logic.SAMPLE_RATE) 12L else 16L
                            val memoryFrameLimit = minOf(MAX_FRAMES.toLong(),
                                decodeMemoryBudgetBytes() / bytesPerFrameWorstCase)
                            require((rawSize + count).toLong() / max(1, srcCh) <= memoryFrameLimit) {
                                "Beat troppo lungo per la memoria disponibile (max 10 minuti)"
                            }
                            if (rawSize + count > raw.size) {
                                var cap = raw.size
                                while (cap < rawSize + count) cap *= 2
                                raw = raw.copyOf(cap)
                            }
                            when (pcmEncoding) {
                                AudioFormat.ENCODING_PCM_FLOAT -> {
                                    val fb = buf.asFloatBuffer()
                                    for (i in 0 until count) {
                                        raw[rawSize + i] = (fb.get(i) * 32767f)
                                            .roundToInt().coerceIn(-32768, 32767).toShort()
                                    }
                                }
                                AudioFormat.ENCODING_PCM_8BIT -> {
                                    for (i in 0 until count) {
                                        raw[rawSize + i] =
                                            ((buf.get(info.offset + i).toInt() and 0xFF) - 128)
                                                .times(256).toShort()
                                    }
                                }
                                AudioFormat.ENCODING_PCM_32BIT -> {
                                    val ib = buf.asIntBuffer()
                                    for (i in 0 until count) {
                                        raw[rawSize + i] = (ib.get(i) shr 16).toShort()
                                    }
                                }
                                AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                                    for (i in 0 until count) {
                                        val o = info.offset + i * 3
                                        raw[rawSize + i] = (((buf.get(o + 2).toInt() shl 16) or
                                            ((buf.get(o + 1).toInt() and 0xFF) shl 8) or
                                            (buf.get(o).toInt() and 0xFF)) shr 8).toShort()
                                    }
                                }
                                else -> buf.asShortBuffer().get(raw, rawSize, count)
                            }
                            rawSize += count
                            lastProgress = System.currentTimeMillis()
                            codec.releaseOutputBuffer(outIdx, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                outputDone = true
                            }
                        }
                    }
                }
                require(rawSize > 0) { "Beat vuoto o non leggibile" }
                val srcFrames = rawSize / srcCh
                val stereo = ShortArray(srcFrames * 2)
                if (srcCh == 1) {
                    for (i in 0 until srcFrames) {
                        stereo[i * 2] = raw[i]; stereo[i * 2 + 1] = raw[i]
                    }
                } else if (srcCh == 2) {
                    System.arraycopy(raw, 0, stereo, 0, srcFrames * 2)
                } else {
                    // Oltre 2 canali: primi due (L/R), niente stride sbagliato.
                    for (i in 0 until srcFrames) {
                        stereo[i * 2] = raw[i * srcCh]
                        stereo[i * 2 + 1] = raw[i * srcCh + 1]
                    }
                }
                if (srcRate == Logic.SAMPLE_RATE) return BeatPcm(stereo, name)
                val outFrames = (srcFrames.toLong() * Logic.SAMPLE_RATE / srcRate).toInt()
                require(outFrames <= Logic.SAMPLE_RATE * 60 * 10) { "Beat troppo lungo (max 10 minuti)" }
                val out = ShortArray(outFrames * 2)
                for (i in 0 until outFrames) {
                    val srcPos = i.toDouble() * srcRate / Logic.SAMPLE_RATE
                    val s0 = floor(srcPos).toInt().coerceIn(0, srcFrames - 1)
                    val s1 = min(srcFrames - 1, s0 + 1)
                    val frac = (srcPos - s0).toFloat()
                    for (c in 0..1) {
                        val a = stereo[s0 * 2 + c].toFloat()
                        val b = stereo[s1 * 2 + c].toFloat()
                        out[i * 2 + c] = (a + (b - a) * frac).roundToInt()
                            .coerceIn(-32768, 32767).toShort()
                    }
                }
                return BeatPcm(out, name)
            } finally {
                runCatching { codec.stop() }; runCatching { codec.release() }
            }
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun isWav(file: File): Boolean = runCatching {
        file.inputStream().use { ins ->
            val h = ByteArray(12); ins.read(h) == 12 &&
                String(h, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                String(h, 8, 4, Charsets.US_ASCII) == "WAVE"
        }
    }.getOrDefault(false)

    /** WAV PCM 8/16/24/32-bit o float32, mono/multicanale -> 48 kHz stereo. */
    private fun decodeWav(file: File, name: String): BeatPcm {
        RandomAccessFile(file, "r").use { raf ->
            require(raf.length() >= 44L) { "WAV incompleto" }
            val header = ByteArray(12)
            raf.readFully(header)
            require(String(header, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                String(header, 8, 4, Charsets.US_ASCII) == "WAVE") {
                "File WAV non valido"
            }

            var channels = 0
            var rate = 0
            var bits = 0
            var audioFormat = 0
            var blockAlign = 0

            while (raf.filePointer + 8L <= raf.length()) {
                val idBytes = ByteArray(4)
                raf.readFully(idBytes)
                val id = String(idBytes, Charsets.US_ASCII)
                val sizeBytes = ByteArray(4)
                raf.readFully(sizeBytes)
                val size = ByteBuffer.wrap(sizeBytes).order(ByteOrder.LITTLE_ENDIAN)
                    .int.toLong() and 0xFFFF_FFFFL
                val chunkStart = raf.filePointer
                val chunkEnd = chunkStart + size + (size and 1L)
                require(chunkEnd >= chunkStart && chunkEnd <= raf.length()) {
                    "WAV danneggiato: blocco oltre la fine del file"
                }

                when (id) {
                    "fmt " -> {
                        require(size in 16L..4096L) { "Formato WAV non valido" }
                        val fmt = ByteArray(size.toInt())
                        raf.readFully(fmt)
                        val bb = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN)
                        audioFormat = bb.getShort(0).toInt() and 0xFFFF
                        channels = bb.getShort(2).toInt() and 0xFFFF
                        rate = bb.getInt(4)
                        blockAlign = bb.getShort(12).toInt() and 0xFFFF
                        bits = bb.getShort(14).toInt() and 0xFFFF

                        // WAVE_FORMAT_EXTENSIBLE: risolve il sottotipo PCM/IEEE float.
                        if (audioFormat == 0xFFFE) {
                            require(fmt.size >= 40) { "WAV extensible incompleto" }
                            audioFormat = ByteBuffer.wrap(fmt, 24, 2)
                                .order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
                        }
                        raf.seek(chunkEnd)
                    }
                    "data" -> {
                        require(channels in 1..8 && rate in 8000..192000) {
                            "WAV con numero canali o frequenza non supportati"
                        }
                        require(audioFormat == 1 || audioFormat == 3) {
                            "WAV compresso/non PCM: converti in PCM o MP3"
                        }
                        require((audioFormat == 3 && bits == 32) ||
                            (audioFormat == 1 && bits in setOf(8, 16, 24, 32))) {
                            "WAV $bits bit non supportato"
                        }
                        val bytesPerSample = bits / 8
                        val frameBytes = bytesPerSample * channels
                        require(blockAlign == frameBytes && frameBytes > 0) {
                            "Header WAV non coerente"
                        }
                        val available = min(size, raf.length() - raf.filePointer)
                        val framesLong = available / frameBytes
                        require(framesLong in 1L..MAX_FRAMES.toLong()) {
                            "Beat vuoto o troppo lungo (max 10 minuti)"
                        }
                        val outputFramesEstimate = framesLong * Logic.SAMPLE_RATE / rate
                        val estimatedPcmBytes = framesLong * 4L +
                            if (rate == Logic.SAMPLE_RATE) 0L else outputFramesEstimate * 4L
                        require(estimatedPcmBytes <= decodeMemoryBudgetBytes()) {
                            "Beat troppo grande per la memoria disponibile: usa un file più corto o riduci la frequenza"
                        }
                        require(framesLong <= Int.MAX_VALUE.toLong() / 2L) {
                            "Beat oltre i limiti del formato interno"
                        }
                        val sourceFrames = framesLong.toInt()
                        val stereo = ShortArray(sourceFrames * 2)
                        val bufferFrames = max(1, (64 * 1024) / frameBytes)
                        val buffer = ByteArray(bufferFrames * frameBytes)
                        var frame = 0
                        while (frame < sourceFrames) {
                            val framesThisBlock = min(bufferFrames, sourceFrames - frame)
                            val bytesWanted = framesThisBlock * frameBytes
                            raf.readFully(buffer, 0, bytesWanted)
                            for (i in 0 until framesThisBlock) {
                                for (outChannel in 0..1) {
                                    // Per più di due canali usa L/R principali;
                                    // non confonde stride e dimensioni del frame.
                                    val inChannel = if (channels == 1) 0 else outChannel
                                    val offset = i * frameBytes + inChannel * bytesPerSample
                                    val sample = when {
                                        audioFormat == 3 -> {
                                            val value = ByteBuffer.wrap(buffer, offset, 4)
                                                .order(ByteOrder.LITTLE_ENDIAN).float
                                            if (value.isFinite()) (value.coerceIn(-1f, 1f) * 32767f)
                                                .roundToInt().coerceIn(-32768, 32767)
                                            else 0
                                        }
                                        bits == 8 -> ((buffer[offset].toInt() and 0xFF) - 128) shl 8
                                        bits == 16 -> (buffer[offset].toInt() and 0xFF) or
                                            (buffer[offset + 1].toInt() shl 8)
                                        bits == 24 -> {
                                            var value = (buffer[offset + 2].toInt() shl 16) or
                                                ((buffer[offset + 1].toInt() and 0xFF) shl 8) or
                                                (buffer[offset].toInt() and 0xFF)
                                            if (value and 0x800000 != 0) value = value or -0x1000000
                                            value shr 8
                                        }
                                        else -> ByteBuffer.wrap(buffer, offset, 4)
                                            .order(ByteOrder.LITTLE_ENDIAN).int shr 16
                                    }
                                    stereo[(frame + i) * 2 + outChannel] =
                                        sample.coerceIn(-32768, 32767).toShort()
                                }
                            }
                            frame += framesThisBlock
                        }

                        if (rate == Logic.SAMPLE_RATE) return BeatPcm(stereo, name)
                        val outputFrames = (sourceFrames.toLong() * Logic.SAMPLE_RATE / rate)
                            .coerceAtMost(MAX_FRAMES.toLong()).toInt()
                        require(outputFrames > 0) { "Beat troppo corto" }
                        val output = ShortArray(outputFrames * 2)
                        for (i in 0 until outputFrames) {
                            val sourcePosition = i.toDouble() * rate / Logic.SAMPLE_RATE
                            val s0 = floor(sourcePosition).toInt().coerceIn(0, sourceFrames - 1)
                            val s1 = min(sourceFrames - 1, s0 + 1)
                            val fraction = (sourcePosition - s0).toFloat()
                            for (c in 0..1) {
                                val a = stereo[s0 * 2 + c].toFloat()
                                val b = stereo[s1 * 2 + c].toFloat()
                                output[i * 2 + c] = (a + (b - a) * fraction)
                                    .roundToInt().coerceIn(-32768, 32767).toShort()
                            }
                        }
                        return BeatPcm(output, name)
                    }
                    else -> raf.seek(chunkEnd)
                }
            }
            throw IllegalStateException("WAV senza audio")
        }
    }

}

object Wav {
    /** Scrive WAV mono in streaming (layer), atomico via tmp. Solo thread IO. */
    fun writeMono(file: File, samples: ShortArray) {
        require(samples.size <= (Int.MAX_VALUE - 44) / 2) { "Registrazione troppo lunga" }
        file.parentFile?.let { parent ->
            if (!parent.exists() && !parent.mkdirs()) {
                throw IllegalStateException("Cartella di salvataggio non disponibile")
            }
        }
        val tmp = File(file.parentFile, file.name + "." + System.nanoTime() + ".tmp")
        var committed = false
        try {
            BufferedOutputStream(FileOutputStream(tmp)).use { out ->
                out.write(Logic.wavHeader(samples.size * 2, 1))
                writeShorts(out, samples, samples.size)
            }
            check(tmp.length() == 44L + samples.size * 2L) { "Scrittura WAV incompleta" }
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                check(file.length() == 44L + samples.size * 2L) { "Copia WAV incompleta" }
                tmp.delete()
            }
            committed = true
        } catch (e: Exception) {
            val friendly = if ((e.message ?: "").contains("No space", ignoreCase = true))
                "Memoria del telefono piena: libera spazio e riprova"
            else e.message ?: "Salvataggio voce non riuscito"
            throw IllegalStateException(friendly, e)
        } finally {
            if (!committed) tmp.delete()
        }
    }

    fun writeShorts(out: java.io.OutputStream, samples: ShortArray, count: Int) {
        val buf = ByteBuffer.allocate(16384).order(ByteOrder.LITTLE_ENDIAN)
        var i = 0
        while (i < count) {
            buf.clear()
            while (buf.remaining() >= 2 && i < count) buf.putShort(samples[i++])
            out.write(buf.array(), 0, buf.position())
        }
    }

    /** Legge WAV PCM16 mono/stereo -> mono, in streaming. Solo thread IO. */
    fun readMono(file: File): ShortArray {
        if (!file.isFile || file.length() < 44) return ShortArray(0)
        RandomAccessFile(file, "r").use { raf ->
            val header = ByteArray(12)
            raf.readFully(header)
            if (String(header, 0, 4, Charsets.US_ASCII) != "RIFF" ||
                String(header, 8, 4, Charsets.US_ASCII) != "WAVE") return ShortArray(0)
            var channels = 0
            var rate = 0
            var bits = 0
            var format = 0
            while (raf.filePointer + 8 <= raf.length()) {
                val idBytes = ByteArray(4); raf.readFully(idBytes)
                val id = String(idBytes, Charsets.US_ASCII)
                val sizeBytes = ByteArray(4); raf.readFully(sizeBytes)
                val size = ByteBuffer.wrap(sizeBytes).order(ByteOrder.LITTLE_ENDIAN)
                    .int.toLong() and 0xFFFFFFFFL
                val chunkStart = raf.filePointer
                val chunkEnd = chunkStart + size + (size and 1L)
                if (chunkEnd < chunkStart || chunkEnd > raf.length()) return ShortArray(0)
                when (id) {
                    "fmt " -> {
                        if (size < 16L || size > 4096L) return ShortArray(0)
                        val fmt = ByteArray(size.toInt()); raf.readFully(fmt)
                        val bb = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN)
                        format = bb.getShort(0).toInt() and 0xFFFF
                        channels = bb.getShort(2).toInt() and 0xFFFF
                        rate = bb.getInt(4)
                        bits = bb.getShort(14).toInt() and 0xFFFF
                        raf.seek(chunkEnd)
                    }
                    "data" -> {
                        if (format != 1 || channels !in 1..2 || rate != Logic.SAMPLE_RATE || bits != 16) {
                            return ShortArray(0)
                        }
                        val frameBytes = channels * 2
                        val available = min(size, raf.length() - raf.filePointer)
                        val frames = (available / frameBytes).coerceAtMost(
                            Logic.SAMPLE_RATE.toLong() * 60L * 15L).toInt()
                        if (frames <= 0) return ShortArray(0)
                        val out = ShortArray(frames)
                        val buf = ByteArray(64 * 1024)
                        var done = 0
                        while (done < frames) {
                            val requestedFrames = min(buf.size / frameBytes, frames - done)
                            val wanted = requestedFrames * frameBytes
                            // Complete reads only; don't reinterpret partial frames.
                            var got = 0
                            while (got < wanted) {
                                val read = raf.read(buf, got, wanted - got)
                                if (read < 0) break
                                got += read
                            }
                            val completeFrames = got / frameBytes
                            if (completeFrames == 0) break
                            val bb = ByteBuffer.wrap(buf, 0, completeFrames * frameBytes)
                                .order(ByteOrder.LITTLE_ENDIAN)
                            repeat(completeFrames) { i ->
                                out[done + i] = if (channels == 1) bb.short
                                    else ((bb.short.toInt() + bb.short.toInt()) / 2).toShort()
                            }
                            done += completeFrames
                            if (got < wanted) break
                        }
                        return if (done == frames) out else out.copyOf(done)
                    }
                    else -> raf.seek(chunkEnd)
                }
            }
            return ShortArray(0)
        }
    }
}

data class LatencyInfo(val estimatedMonitorMs: Double, val underruns: Int,
                       val wiredHeadphones: Boolean, val bluetoothOutput: Boolean = false)

/**
 * Motore leggero: play beat+layer (solo volumi/mute), registra manuale
 * sul layer scelto con punch-in e conto iniziale, monitor voce pulita
 * (nessun effetto) solo con cuffie cablate. Loop audio senza allocazioni.
 * Start/stop non bloccano mai il main thread (niente join in UI).
 */
class AudioEngine(context: Context) {
    private val context: Context = context.applicationContext
    /** Progetto aperto nell'editor: le operazioni async vecchie non
     *  devono mai toccare beat/layer del progetto nuovo. */
    @Volatile var activeProjectId: String? = null
    /** Take in salvataggio: il prossimo record può partire subito,
     * i salvataggi restano in coda senza bloccare start/stop. */
    @Volatile var pendingTakeSaves: Int = 0
    val takeSaving: Boolean get() = pendingTakeSaves > 0
    val mix = MixSettings()
    @Volatile var beat: BeatPcm? = null
    val layers = arrayOfNulls<ShortArray>(Logic.LAYERS)
    val layerPeaks = arrayOfNulls<List<Float>>(Logic.LAYERS)

    @Volatile var positionFrames: Long = 0; private set
    @Volatile var punchFrame: Long = 0; private set
    @Volatile var recordEndFrame: Long = Long.MAX_VALUE; private set
    @Volatile var playing: Boolean = false; private set
    @Volatile var recording: Boolean = false; private set
    @Volatile var lastError: String = ""; private set
    @Volatile var underruns: Int = 0; private set
    @Volatile var monitorActive: Boolean = false; private set
    @Volatile var recordingLayer: Int = -1; private set
    /** Scadenza unica conto: prima di questo istante beat fermo e take vuoto. */
    @Volatile private var countInDeadlineNanos: Long = 0L
    /** Waveform voce in diretta: 120 picchi aggiornati nel loop mic. */
    @Volatile var livePeaks: FloatArray = FloatArray(120); private set
    @Volatile var livePeakTick: Long = 0; private set
    // Un record loop alla volta: stop+record rapido non deve far
    // interferire il finally del vecchio col nuovo take.
    @Volatile private var recordBusy: Boolean = false
    @Volatile private var currentTrack: AudioTrack? = null
    @Volatile private var currentRecorder: AudioRecord? = null
    // Cuffie staccate: il monitor si spegne al prossimo blocco mic
    // (~10 ms), mai feedback sull'altoparlante.
    @Volatile private var monitorKill: Boolean = false
    // Seek mentre suona: il blocco in scrittura non deve riportare
    // la posizione indietro sovrascrivendo il punto scelto.
    private val seekGen = AtomicInteger(0)

    private val playSession = AtomicInteger(0)
    private val recordSession = AtomicInteger(0)
    var onRecordingStopped: ((layer: Int, startFrame: Long, samples: ShortArray) -> Unit)? = null
    var onPlaybackEnded: (() -> Unit)? = null
    var onError: ((String) -> Unit)? = null
    /** Checkpoint take ogni ~15 s: recupero se l'app muore registrando. */
    var onCheckpoint: ((layer: Int, startFrame: Long, samples: ShortArray) -> Unit)? = null

    // Focus audio: chiamata o altra app che suona = fermati e salva,
    // mai beat/voce mescolati con la chiamata nel take.
    private var focusRequest: android.media.AudioFocusRequest? = null
    @Volatile private var focusHeld: Boolean = false
    @Volatile private var focusForRecord: Boolean = false
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS ||
            change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT ||
            change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            focusHeld = false
            if (recording) {
                lastError = "Chiamata o altra app audio: registrazione " +
                    "fermata, take salvato fin qui"
                onError?.invoke(lastError)
                stopRecording(); pause()
            } else if (playing) {
                pause()
            }
        }
    }

    private fun ensureAudioFocus(): Boolean {
        if (focusHeld) return true
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return true
        val request = android.media.AudioFocusRequest.Builder(
            AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setOnAudioFocusChangeListener(focusListener)
            .setWillPauseWhenDucked(true)
            .build()
        focusRequest = request
        focusHeld = am.requestAudioFocus(request) ==
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        return focusHeld
    }

    private fun abandonAudioFocus() {
        if (!focusHeld) return
        focusHeld = false
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        focusRequest?.let { runCatching { am?.abandonAudioFocusRequest(it) } }
    }

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            val wiredGone = removedDevices?.any {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            } == true && !wiredHeadphones()
            if (!wiredGone) return
            monitorKill = true
            if (recording) {
                lastError = "Cuffie staccate: registrazione fermata, take salvato fin qui"
                onError?.invoke(lastError)
                stopRecording(); pause()
            } else if (playing) pause()
        }
    }

    init {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        runCatching {
            am?.registerAudioDeviceCallback(audioDeviceCallback,
                android.os.Handler(android.os.Looper.getMainLooper()))
        }
    }

    /** Rilascia callback e focus audio al termine del lifecycle dell'Activity. */
    fun dispose() {
        stopAll()
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        runCatching { am?.unregisterAudioDeviceCallback(audioDeviceCallback) }
        abandonAudioFocus()
    }

    val totalFrames: Long get() = max(
        beat?.frames?.toLong() ?: 0L,
        layers.maxOf { it?.size?.toLong() ?: 0L },
    )

    fun seekMs(ms: Long) {
        if (recording) return
        seekGen.incrementAndGet()
        positionFrames = (ms * Logic.SAMPLE_RATE / 1000)
            .coerceIn(0, max(0L, totalFrames))
        runCatching { currentTrack?.flush() }
    }
    fun positionMs(): Long = max(0L, positionFrames) * 1000 / Logic.SAMPLE_RATE
    fun durationMs(): Long = totalFrames * 1000 / Logic.SAMPLE_RATE
    fun countInLeft(): Int =
        if (recording) Logic.countInSecondsLeft(
            System.nanoTime(), countInDeadlineNanos) else 0

    private fun wiredHeadphoneDevice(): AudioDeviceInfo? {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return null
        return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }
    }

    fun wiredHeadphones(): Boolean = wiredHeadphoneDevice() != null

    fun bluetoothOutput(): Boolean =
        if (Build.VERSION.SDK_INT >= 23) {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            } == true
        } else false

    fun latencyInfo(): LatencyInfo {
        val recMin = AudioRecord.getMinBufferSize(Logic.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val trackMin = AudioTrack.getMinBufferSize(Logic.SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val frames = (if (recMin > 0) recMin / 2 else 0) +
            (if (trackMin > 0) trackMin / 4 else 0)
        return LatencyInfo(frames * 1000.0 / Logic.SAMPLE_RATE, underruns,
            wiredHeadphones(), bluetoothOutput())
    }

    private fun newLowLatencyTrack(): AudioTrack {
        val minBuf = AudioTrack.getMinBufferSize(Logic.SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val builder = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder()
                .setSampleRate(Logic.SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(max(minBuf, 2048))
            .setTransferMode(AudioTrack.MODE_STREAM)
        if (Build.VERSION.SDK_INT >= 26) {
            builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        }
        val track = builder.build()
        // Beat e monitor nelle cuffie cablate quando ci sono: la voce
        // monitorata non deve mai finire sull'altoparlante (feedback).
        wiredHeadphoneDevice()?.let { track.preferredDevice = it }
        return track
    }

    /** Picchi layer sulla durata totale: il pezzo copre solo il suo punto. */
    fun layerPeaksFor(layer: Int): List<Float>? =
        layers.getOrNull(layer)?.let {
            Logic.peaksOverTotal(it, 120, totalFrames)
        }

    fun refreshAllLayerPeaks() {
        for (i in layers.indices) layerPeaks[i] = layerPeaksFor(i)
    }

    /**
     * Niente AudioTrack "calda" riusata: su alcuni telefoni una track
     * creata e mai partita, messa in pausa prima del primo play, poi
     * non suona al primo registra (partiva solo dopo un play/pausa a
     * mano). Ogni sessione crea la sua track e la fa partire subito:
     * durante il conto scrive silenzio, allo zero scrive il beat.
     */
    fun warmUp() { /* beat già decodificato in cache: basta quello */ }

    fun play() {
        if (playing) return
        if (!recording && !ensureAudioFocus()) {
            lastError = "Audio occupato da una chiamata o un'altra app"
            onError?.invoke(lastError)
            return
        }
        // In registrazione il punto scelto non si sposta mai, neppure a fine beat.
        if (!recording && positionFrames >= totalFrames && totalFrames > 0) {
            positionFrames = 0
        }
        playing = true
        val session = playSession.incrementAndGet()
        val deadline = if (recording) countInDeadlineNanos else 0L
        val endedCb = onPlaybackEnded
        val errorCb = onError
        Thread({
            playbackLoop(session, deadline, endedCb, errorCb)
        }, "studio-play").apply {
            priority = Thread.MAX_PRIORITY; isDaemon = true; start()
        }
    }

    /** Non bloccante: il thread audio esce da solo. */
    fun pause() {
        playSession.incrementAndGet()
        playing = false
        if (!recording && !focusForRecord) abandonAudioFocus()
        // Svuota subito il buffer udibile: niente coda vecchia dopo stop/seek.
        runCatching { currentTrack?.pause() }
        runCatching { currentTrack?.flush() }
    }

    fun stopAll() {
        if (recording) stopRecording()
        pause()
    }

    private fun playbackLoop(
        session: Int, countInDeadline: Long = 0L,
        endedCb: (() -> Unit)? = null, errorCb: ((String) -> Unit)? = null,
    ) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val track = try { newLowLatencyTrack() } catch (e: Exception) {
            lastError = "Audio non disponibile: ${e.message}"
            if (playSession.get() == session) {
                playing = false; errorCb?.invoke(lastError)
            }
            return
        }
        val block = 1024
        val out = ShortArray(block * 2)
        var endedNaturally = false
        currentTrack = track
        try {
            // Track partita SUBITO, anche al primo registra appena
            // entrato nel progetto: durante 3·2·1 scrive silenzio
            // (beat fermo sul punto scelto), alla stessa scadenza da
            // cui parte la cattura scrive il beat. Niente pausa prima
            // del primo play: è quello che lo bloccava.
            track.play()
            if (countInDeadline > System.nanoTime()) {
                val silence = ShortArray(block * 2)
                while (playSession.get() == session && recording &&
                    System.nanoTime() < countInDeadline) {
                    val w = track.write(silence, 0, silence.size)
                    if (w < 0) { lastError = "Errore audio $w"; return }
                }
                if (playSession.get() != session || !recording) return
                // Via il silenzio accodato nel buffer: il beat parte
                // allo zero esatto, allineato col take, non in ritardo
                // di un buffer rispetto alla voce.
                runCatching { track.flush() }
            }
            while (playSession.get() == session) {
                var pos = positionFrames
                val gen = seekGen.get()
                if (pos >= totalFrames && !recording) { endedNaturally = true; break }
                if (recording && pos >= recordEndFrame && recordEndFrame != Long.MAX_VALUE) break
                val renderFrames = block
                // Mentre registri, il vecchio take del layer armato non
                // suona dal punch-in: senti beat + altre voci + te stesso.
                val exclude = if (recording && pos >= punchFrame) recordingLayer else -1
                Logic.mixBlock(out, renderFrames, pos, beat?.samples,
                    if (mix.beatMute) 0f else mix.beatVol,
                    layers, mix.layerVol, mix.layerMute, voiceOnly = false,
                    excludeLayer = exclude, layerSolo = mix.layerSolo,
                    layerPan = mix.layerPan)
                var written = 0
                val outSamples = renderFrames * 2
                while (written < outSamples && playSession.get() == session) {
                    val w = track.write(out, written, outSamples - written)
                    if (w < 0) {
                        lastError = "Errore audio $w"
                        if (playSession.get() == session) errorCb?.invoke(lastError)
                        return
                    }
                    written += w
                }
                if (playSession.get() == session && seekGen.get() == gen) {
                    val next = pos + renderFrames
                    positionFrames = next
                }
                if (Build.VERSION.SDK_INT >= 24) underruns = track.underrunCount
            }
        } catch (e: Exception) {
            lastError = "Riproduzione fermata: ${e.message}"
            if (playSession.get() == session) errorCb?.invoke(lastError)
        } finally {
            if (currentTrack === track) currentTrack = null
            // Track di sessione rilasciata: la prossima riparte pulita
            // e suona subito, anche senza un play/pausa prima.
            runCatching { track.stop() }; runCatching { track.release() }
            if (playSession.get() == session) {
                playing = false
                if (!recording && !focusForRecord) abandonAudioFocus()
                if (endedNaturally) endedCb?.invoke()
            }
        }
    }

    /**
     * Microfono del telefono, sempre. Le sorgenti speciali
     * UNPROCESSED/VOICE_PERFORMANCE su alcuni dispositivi si inizializzano
     * ma consegnano silenzio; MIC è la sorgente affidabile per registrare.
     * Il microfono integrato viene preferito per non cambiare ingresso
     * quando si collegano cuffie cablate senza microfono.
     */
    private fun newPhoneMicRecorder(bufferBytes: Int): AudioRecord {
        val format = AudioFormat.Builder()
            .setSampleRate(Logic.SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()
        val builder = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.MIC)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferBytes)
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE)
            as? AudioManager
        val builtInMic = audioManager
            ?.getDevices(AudioManager.GET_DEVICES_INPUTS)
            ?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        val recorder = builder.build()
        // setPreferredDevice sta sull'AudioRecord costruito (API 28+),
        // non sul Builder: sul Builder non compila proprio.
        if (builtInMic != null && Build.VERSION.SDK_INT >= 28) {
            runCatching { recorder.setPreferredDevice(builtInMic) }
        }
        return recorder
    }

    /**
     * Registra sul layer scelto dal punch-in (posizione attuale).
     * Col conto: beat e take restano fermi sul punto scelto per 3 s e
     * partono insieme alla scadenza. Ritorna false se microfono assente.
     */
    fun startRecording(layer: Int, endFrame: Long = Long.MAX_VALUE): Boolean {
        if (recording || recordBusy) return false
        if (layer !in 0 until Logic.LAYERS) return false
        val minBuf = AudioRecord.getMinBufferSize(Logic.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) { lastError = "Microfono non disponibile"; return false }
        if (context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) {
            lastError = "Permesso microfono negato"; return false
        }
        val free = runCatching {
            android.os.StatFs(context.filesDir.absolutePath).availableBytes
        }.getOrDefault(Long.MAX_VALUE)
        if (free < 64L * 1024 * 1024) {
            lastError = "Memoria del telefono quasi piena: libera " +
                "spazio prima di registrare"
            return false
        }
        if (!ensureAudioFocus()) {
            lastError = "Audio occupato da una chiamata o un'altra app"
            return false
        }
        focusForRecord = true
        val recorder = try {
            newPhoneMicRecorder(max(minBuf, 8192))
        } catch (e: SecurityException) {
            lastError = "Permesso microfono negato"
            focusForRecord = false
            if (!playing) abandonAudioFocus()
            return false
        } catch (e: Exception) {
            lastError = "Microfono non disponibile: ${e.message}"
            focusForRecord = false
            if (!playing) abandonAudioFocus()
            return false
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            lastError = "Microfono occupato o permesso mancante"
            focusForRecord = false
            if (!playing) abandonAudioFocus()
            runCatching { recorder.release() }; return false
        }
        lastError = ""
        // Se il beat stava già suonando, fermalo prima di fissare il punto:
        // durante il conto non deve avanzare né farsi sentire.
        if (playing) pause()
        punchFrame = positionFrames.coerceAtLeast(0L)
        val saveStartFrame = Logic.compensatedRecordingStartFrame(punchFrame, mix.recordOffsetMs)
        recordEndFrame = if (endFrame > punchFrame) endFrame else Long.MAX_VALUE
        positionFrames = punchFrame
        countInDeadlineNanos = Logic.countInDeadlineNanos(
            System.nanoTime(), mix.countIn)
        recordingLayer = layer
        livePeaks = FloatArray(120); livePeakTick++
        monitorKill = false
        currentRecorder = recorder
        // Callback catturata ORA: se nel frattempo si apre un altro
        // progetto, questo take finisce nel suo progetto vero, mai
        // in quello nuovo che ha sovrascritto onRecordingStopped.
        val stoppedCb = onRecordingStopped
        val checkpointCb = onCheckpoint
        recordBusy = true
        pendingTakeSaves++ // import/back aspettano, record no
        recording = true
        warmUp()
        val session = recordSession.incrementAndGet()
        Thread({
            recordLoop(recorder, layer, session, countInDeadlineNanos,
                saveStartFrame, stoppedCb, checkpointCb)
        }, "studio-rec").apply {
            priority = Thread.MAX_PRIORITY; isDaemon = true; start()
        }
        play()
        return true
    }

    private fun recordLoop(
        recorder: AudioRecord, layer: Int, session: Int,
        countInDeadline: Long,
        saveStartFrame: Long,
        stoppedCb: ((layer: Int, startFrame: Long, samples: ShortArray) -> Unit)?,
        checkpointCb: ((layer: Int, startFrame: Long, samples: ShortArray) -> Unit)? = null,
    ) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        var monitorTrack: AudioTrack? = null
        val block = 512
        val buf = ShortArray(block)
        val monitorBuf = ShortArray(block * 2)
        // Preallocato sul beat rimasto dal punch-in: niente copie nel
        // loop audio e niente 17 MB fissi a ogni primo registra.
        val beatLeft = (beat?.frames?.toLong() ?: 0L) - punchFrame
        val expected = when {
            recordEndFrame != Long.MAX_VALUE ->
                (recordEndFrame - punchFrame).coerceIn(block.toLong(),
                    Logic.SAMPLE_RATE.toLong() * 60 * 10).toInt() + block
            beatLeft > 0 -> beatLeft.coerceIn(
                Logic.SAMPLE_RATE.toLong(),
                Logic.SAMPLE_RATE.toLong() * 60 * 10).toInt() + block
            else -> Logic.SAMPLE_RATE * 60 + block
        }
        // Parti con al massimo 10 secondi e cresci solo se il take lo
        // richiede: aprire REC su un beat lungo non alloca subito decine
        // di MB che magari non verranno mai usati.
        var captured = ShortArray(min(expected, Logic.SAMPLE_RATE * 10))
        var capturedSize = 0
        var blocks = 0
        var nextCheckpoint = Logic.SAMPLE_RATE * 15
        try {
            // Monitor già pronto durante il conto: allo zero senti subito
            // voce+beat, senza attesa creazione AudioTrack. Solo cuffie
            // cablate e instradato esplicitamente su di esse.
            if (mix.monitorOn && wiredHeadphones()) {
                monitorTrack = runCatching { newLowLatencyTrack() }.getOrNull()
                monitorActive = monitorTrack != null
            }
            // Microfono caldo durante il conto per partire senza attesa,
            // ma campioni/monitor/waveform prima della scadenza scartati.
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                "Microfono non partito"
            }
            while (recording && recordSession.get() == session) {
                if (punchFrame + capturedSize >= recordEndFrame) break
                val read = recorder.read(buf, 0, block)
                val readEndNanos = System.nanoTime()
                if (read <= 0) {
                    if (read < 0) {
                        // AudioRecord.stop() può sbloccare read() con un
                        // errore negativo: se lo stop è volontario non va
                        // mostrato come guasto del microfono.
                        if (!recording || recordSession.get() != session) break
                        lastError = when (read) {
                            AudioRecord.ERROR_INVALID_OPERATION ->
                                "Microfono non attivo: controlla permesso e riprova"
                            AudioRecord.ERROR_BAD_VALUE ->
                                "Microfono non compatibile con questa registrazione"
                            AudioRecord.ERROR_DEAD_OBJECT ->
                                "Microfono interrotto dal telefono: riprova"
                            else -> "Errore microfono $read"
                        }
                        break
                    }
                    continue
                }
                val skip = Logic.countInSkipSamples(
                    read, readEndNanos, countInDeadline)
                val available = read - skip
                if (available <= 0) continue
                val remaining = if (recordEndFrame == Long.MAX_VALUE) available
                    else (recordEndFrame - punchFrame - capturedSize)
                        .coerceIn(0L, available.toLong()).toInt()
                if (remaining <= 0) break
                var peak = 0
                for (i in skip until skip + remaining) {
                    val a = abs(buf[i].toInt()); if (a > peak) peak = a
                }
                val capturePos = punchFrame + capturedSize
                val total = if (recordEndFrame != Long.MAX_VALUE)
                    recordEndFrame else max(totalFrames, capturePos + remaining)
                val idx = Logic.livePeakIndex(capturePos, total)
                val v = peak / 32768f
                if (v > livePeaks[idx]) livePeaks[idx] = v
                livePeakTick++
                if (capturedSize + remaining > captured.size) {
                    captured = captured.copyOf(
                        max(captured.size * 2, capturedSize + remaining))
                }
                System.arraycopy(buf, skip, captured, capturedSize, remaining)
                capturedSize += remaining
                if (checkpointCb != null && capturedSize >= nextCheckpoint) {
                    nextCheckpoint += Logic.SAMPLE_RATE * 15
                    // Copia breve, scrittura su IO fuori dal loop mic:
                    // se l'app muore, il take si recupera alla riapertura.
                    val snapshot = captured.copyOf(capturedSize)
                    runCatching {
                        checkpointCb.invoke(layer, saveStartFrame, snapshot)
                    }
                }
                // Monitor voce pulita solo cuffie cablate, ricontrollato
                // ~ogni mezzo secondo: cuffie staccate = monitor spento
                // subito (niente feedback), toggle rispettato in diretta.
                if (monitorKill && monitorTrack != null) {
                    runCatching { monitorTrack?.stop() }
                    runCatching { monitorTrack?.release() }
                    monitorTrack = null; monitorActive = false
                    monitorKill = false
                }
                if (blocks++ % 24 == 0) {
                    val want = mix.monitorOn && wiredHeadphones()
                    if (want && monitorTrack == null) {
                        monitorTrack = runCatching { newLowLatencyTrack() }.getOrNull()
                        monitorActive = monitorTrack != null
                    } else if (!want && monitorTrack != null) {
                        runCatching { monitorTrack?.stop() }
                        runCatching { monitorTrack?.release() }
                        monitorTrack = null; monitorActive = false
                    }
                }
                if (monitorTrack != null && mix.monitorOn) {
                    // Protetto tutto: una track monitor rotta si spegne
                    // e basta, non deve mai fermare la registrazione.
                    val ok = runCatching {
                        val mt = monitorTrack!!
                        if (mt.playState != AudioTrack.PLAYSTATE_PLAYING) mt.play()
                        val g = if (mix.monitorVol.isFinite())
                            mix.monitorVol.coerceIn(0f, 150f) / 100f else 0f
                        for (i in 0 until remaining) {
                            val sample = (buf[skip + i] * g).roundToInt()
                                .coerceIn(-32768, 32767).toShort()
                            monitorBuf[i * 2] = sample
                            monitorBuf[i * 2 + 1] = sample
                        }
                        // Non bloccante: il monitor non ferma mai il mic.
                        mt.write(monitorBuf, 0, remaining * 2,
                            AudioTrack.WRITE_NON_BLOCKING)
                    }.isSuccess
                    if (!ok) {
                        runCatching { monitorTrack?.release() }
                        monitorTrack = null; monitorActive = false
                    }
                }
            }
        } catch (e: Exception) {
            // Stop volontario (anche nel conto) non e' un errore da
            // mostrare: solo i guasti veri mentre registravi.
            if (recording && recordSession.get() == session) {
                lastError = "Registrazione fermata: ${e.message}"
            }
        } finally {
            runCatching { recorder.stop() }; runCatching { recorder.release() }
            runCatching { monitorTrack?.stop() }; runCatching { monitorTrack?.release() }
            monitorActive = false
            if (currentRecorder === recorder) currentRecorder = null
            focusForRecord = false
            if (recordSession.get() == session) {
                recording = false
                recordingLayer = -1
                // Fermato durante il conto: resta esattamente al punch.
                positionFrames = (punchFrame + capturedSize.toLong())
                    .coerceAtLeast(punchFrame)
                countInDeadlineNanos = 0L
                pause()
            }
            if (stoppedCb == null && pendingTakeSaves > 0) pendingTakeSaves--
            try {
                stoppedCb?.invoke(layer, saveStartFrame,
                    captured.copyOf(capturedSize))
            } finally {
                recordBusy = false
            }
        }
    }

    /** Non bloccante: merge/salvataggio avvengono nella callback su IO. */
    fun stopRecording() {
        recording = false
        // Beat fermo SUBITO al tocco, anche fuori dal conto: niente
        // coda audio mentre il take si salva in background.
        pause()
        // Sblocca una read() ferma: lo stop chiude subito, il take
        // catturato fin qui si salva comunque nella callback.
        runCatching { currentRecorder?.stop() }
    }

    /**
     * Export in streaming su file (WAV o MP3), mix completo o stem voce.
     * Solo thread background. Rispetta volumi/mute scelti.
     */
    fun exportTo(dest: File, mp3: Boolean, voiceOnly: Boolean,
                 onProgress: (Float) -> Unit = {}) {
        val total = totalFrames
        require(total > 0) { "Niente da esportare: metti un beat o registra" }
        require(total <= (Int.MAX_VALUE.toLong() - 36L) / 4L) {
            "Traccia troppo lunga per WAV/MP3: dividi il progetto prima dell'export"
        }
        val beatSamples = beat?.samples
        val layerSnapshot = layers.copyOf()
        val volSnapshot = mix.layerVol.copyOf()
        val muteSnapshot = mix.layerMute.copyOf()
        val soloSnapshot = mix.layerSolo.copyOf()
        val panSnapshot = mix.layerPan.copyOf()
        val beatVol = if (mix.beatMute) 0f else mix.beatVol
        val anySolo = soloSnapshot.any { it }
        val audibleVoice = layerSnapshot.indices.any { i ->
            val data = layerSnapshot[i]
            data != null && data.isNotEmpty() &&
                !(muteSnapshot.getOrNull(i) ?: false) &&
                (!anySolo || (soloSnapshot.getOrNull(i) ?: false)) &&
                (volSnapshot.getOrNull(i)?.let { it.isFinite() && it > 0f } ?: false) &&
                Logic.takePeak(data) > 0
        }
        val audibleBeat = !voiceOnly && beatSamples != null && beatSamples.isNotEmpty() &&
            beatVol.isFinite() && beatVol > 0f && Logic.takePeak(beatSamples) > 0
        require(if (voiceOnly) audibleVoice else audibleVoice || audibleBeat) {
            if (voiceOnly) "Nessuna voce udibile da esportare: registra o attiva una take"
            else "Il mix è vuoto o tutte le tracce sono mute"
        }
        var pos = 0L
        val block = 8192
        val nextBlock: (ShortArray) -> Int = { out ->
            if (pos >= total) 0 else {
                val n = min(block.toLong(), total - pos).toInt()
                Logic.mixBlock(out, n, pos, beatSamples, beatVol,
                    layerSnapshot, volSnapshot, muteSnapshot, voiceOnly,
                    layerSolo = soloSnapshot, layerPan = panSnapshot)
                pos += n
                n
            }
        }
        if (mp3) {
            Mp3.encode(dest, total, nextBlock, onProgress)
        } else {
            dest.parentFile?.mkdirs()
            BufferedOutputStream(FileOutputStream(dest)).use { out ->
                out.write(Logic.wavHeader((total * 4).toInt(), 2))
                val buf = ShortArray(block * 2)
                while (true) {
                    val n = nextBlock(buf)
                    if (n <= 0) break
                    Wav.writeShorts(out, buf, n * 2)
                    onProgress((pos.toFloat() / total).coerceIn(0f, 1f))
                }
            }
        }
    }

    /**
     * ZIP per FL Studio: stem WAV puliti e allineati dall'inizio,
     * beat stereo, ogni voce mono, testo e scheda BPM/tonalità.
     * Tutti gli stem sono riempiti di silenzio fino alla stessa
     * lunghezza, così in Playlist si trascinano a 0:00 senza offset.
     * Solo thread background.
     */
    fun exportFlStudioZip(dest: OutputStream, title: String, lyrics: String,
                          beatName: String, bpm: Int, key: String,
                          voiceCount: Int) {
        val total = totalFrames
        require(total > 0) { "Niente da esportare: metti un beat o registra" }
        require(total <= (Int.MAX_VALUE.toLong() - 36L) / 4L) {
            "Progetto troppo lungo per stem WAV: dividilo prima dell'export"
        }
        val beatSnapshot = beat
        val layerSnapshot = layers.copyOf()
        val lastRecorded = layerSnapshot.indexOfLast {
            it != null && it.isNotEmpty() && Logic.takePeak(it) > 0
        } + 1
        val voices = max(voiceCount.coerceIn(1, Logic.LAYERS), lastRecorded)
            .coerceIn(1, Logic.LAYERS)
        val zeros = ByteArray(64 * 1024)
        fun writePaddedShorts(zip: ZipOutputStream, samples: ShortArray?,
                             channels: Int) {
            val presentFrames = if (samples == null) 0L
                else (samples.size / channels).toLong()
            if (samples != null && presentFrames > 0) {
                Wav.writeShorts(zip, samples, (presentFrames * channels).toInt())
            }
            var silenceBytes = (total - presentFrames).coerceAtLeast(0L) *
                channels * 2L
            while (silenceBytes > 0) {
                val n = min(zeros.size.toLong(), silenceBytes).toInt()
                zip.write(zeros, 0, n); silenceBytes -= n
            }
        }
        ZipOutputStream(dest.buffered()).use { zip ->
            zip.setLevel(Deflater.BEST_SPEED)
            zip.putNextEntry(ZipEntry("00_INFO-FL-Studio.txt"))
            zip.write(Logic.flStudioInfo(title, beatName, bpm, key,
                total, voices, beatSnapshot != null).toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            var number = 1
            if (beatSnapshot != null) {
                zip.putNextEntry(ZipEntry(
                    "%02d_Beat.wav".format(number++)))
                zip.write(Logic.wavHeader((total * 4).toInt(), 2))
                writePaddedShorts(zip, beatSnapshot.samples, 2)
                zip.closeEntry()
            }
            for (i in 0 until voices) {
                zip.putNextEntry(ZipEntry(
                    "%02d_Voce-%d.wav".format(number++, i + 1)))
                zip.write(Logic.wavHeader((total * 2).toInt(), 1))
                writePaddedShorts(zip, layerSnapshot[i], 1)
                zip.closeEntry()
            }
            zip.putNextEntry(ZipEntry("%02d_Testo.txt".format(number)))
            zip.write(lyrics.ifBlank { "(testo vuoto)\n" }
                .toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
    }
}
