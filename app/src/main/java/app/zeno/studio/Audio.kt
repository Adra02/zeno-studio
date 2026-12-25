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
import java.io.RandomAccessFile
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
                        // Mappata, non copiata in heap: un beat lungo
                        // non deve raddoppiare la RAM alla riapertura.
                        if (bytes in 4..MAX_FRAMES.toLong() * 4) {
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
                            require((rawSize + count) / max(1, srcCh) <= MAX_FRAMES) {
                                "Beat troppo lungo (max 10 minuti)"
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
}

    private fun isWav(file: File): Boolean = runCatching {
        file.inputStream().use { ins ->
            val h = ByteArray(12); ins.read(h) == 12 &&
                String(h, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                String(h, 8, 4, Charsets.US_ASCII) == "WAVE"
        }
    }.getOrDefault(false)

    /** WAV PCM 16/24-bit o float32, mono/stereo/multicanale -> 48k stereo. */
    private fun decodeWav(file: File, name: String): BeatPcm {
        RandomAccessFile(file, "r").use { raf ->
            val head = ByteArray(12); raf.readFully(head)
            var channels = 0; var rate = 0; var bits = 16; var audioFmt = 1
            while (raf.filePointer + 8 <= raf.length()) {
                val idB = ByteArray(4); raf.readFully(idB)
                val id = String(idB, Charsets.US_ASCII)
                val szB = ByteArray(4); raf.readFully(szB)
                val size = ByteBuffer.wrap(szB).order(ByteOrder.LITTLE_ENDIAN)
                    .int.toLong() and 0xFFFFFFFFL
                when (id) {
                    "fmt " -> {
                        val fmt = ByteArray(min(size, 40L).toInt())
                        raf.readFully(fmt)
                        val bb = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN)
                        if (fmt.size >= 16) {
                            audioFmt = bb.getShort(0).toInt()
                            channels = bb.getShort(2).toInt()
                            rate = bb.getInt(4); bits = bb.getShort(14).toInt()
                        }
                        raf.seek(raf.filePointer + (size - fmt.size) + (size % 2))
                    }
                    "data" -> {
                        require(channels in 1..8 && rate in 8000..192000) {
                            "WAV con formato non supportato"
                        }
                        val bytesPer = when {
                            bits == 32 -> 4 // float (fmt 3) o intero PCM
                            bits == 24 -> 3
                            bits == 16 -> 2
                            bits == 8 -> 1
                            else -> throw IllegalStateException(
                                "WAV $bits bit non supportato")
                        }
                        val avail = min(size, raf.length() - raf.filePointer)
                        val srcFrames = (avail / (bytesPer * channels)).toInt()
                        require(srcFrames in 1..Logic.SAMPLE_RATE * 60 * 10) {
                            "Beat troppo lungo (max 10 minuti)"
                        }
                        val stereo = ShortArray(srcFrames * 2)
                        val buf = ByteArray(65536)
                        var frame = 0
                        while (frame < srcFrames) {
                            val want = min(buf.size.toLong(),
                                (srcFrames - frame).toLong() * bytesPer * channels).toInt()
                            val read = raf.read(buf, 0, want)
                            if (read <= 0) break
                            val n = read / (bytesPer * channels)
                            for (i in 0 until n) {
                                for (c in 0..1) {
                                    val ch = if (channels == 1) 0 else c
                                    val o = (i * channels + ch) * bytesPer
                                    stereo[(frame + i) * 2 + c] = when (bytesPer) {
                                        4 -> if (audioFmt == 3)
                                            (ByteBuffer.wrap(buf, o, 4)
                                                .order(ByteOrder.LITTLE_ENDIAN).float * 32767f)
                                                .roundToInt().coerceIn(-32768, 32767).toShort()
                                        else (ByteBuffer.wrap(buf, o, 4)
                                            .order(ByteOrder.LITTLE_ENDIAN).int shr 16).toShort()
                                        3 -> (((buf[o + 2].toInt() shl 16) or
                                            ((buf[o + 1].toInt() and 0xFF) shl 8) or
                                            (buf[o].toInt() and 0xFF)) shr 8).toShort()
                                        1 -> (((buf[o].toInt() and 0xFF) - 128) * 256).toShort()
                                        else -> ((buf[o].toInt() and 0xFF) or
                                            (buf[o + 1].toInt() shl 8)).toShort()
                                    }
                                }
                            }
                            frame += n
                        }
                        val usable = if (frame == srcFrames) stereo
                            else stereo.copyOf(frame * 2)
                        require(usable.isNotEmpty()) { "Beat vuoto o non leggibile" }
                        if (rate == Logic.SAMPLE_RATE) return BeatPcm(usable, name)
                        val srcF = usable.size / 2
                        val outFrames = (srcF.toLong() * Logic.SAMPLE_RATE / rate).toInt()
                        require(outFrames <= Logic.SAMPLE_RATE * 60 * 10) {
                            "Beat troppo lungo (max 10 minuti)"
                        }
                        val out = ShortArray(outFrames * 2)
                        for (i in 0 until outFrames) {
                            val srcPos = i.toDouble() * rate / Logic.SAMPLE_RATE
                            val s0 = floor(srcPos).toInt().coerceIn(0, srcF - 1)
                            val s1 = min(srcF - 1, s0 + 1)
                            val frac = (srcPos - s0).toFloat()
                            for (c in 0..1) {
                                val a = usable[s0 * 2 + c].toFloat()
                                val b = usable[s1 * 2 + c].toFloat()
                                out[i * 2 + c] = (a + (b - a) * frac).roundToInt()
                                    .coerceIn(-32768, 32767).toShort()
                            }
                        }
                        return BeatPcm(out, name)
                    }
                    else -> raf.seek(raf.filePointer + size + (size % 2))
                }
            }
            throw IllegalStateException("WAV senza audio")
        }
    }

object Wav {
    /** Scrive WAV mono in streaming (layer), atomico via tmp. Solo thread IO. */
    fun writeMono(file: File, samples: ShortArray) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + "." + System.nanoTime() + ".tmp")
        try {
            BufferedOutputStream(FileOutputStream(tmp)).use { out ->
                out.write(Logic.wavHeader(samples.size * 2, 1))
                writeShorts(out, samples, samples.size)
            }
        } catch (e: java.io.IOException) {
            tmp.delete()
            throw IllegalStateException(
                if ((e.message ?: "").contains("No space", ignoreCase = true))
                    "Memoria del telefono piena: libera spazio e riprova"
                else e.message ?: "salvataggio voce non riuscito")
        }
        if (!tmp.renameTo(file)) { tmp.copyTo(file, overwrite = true); tmp.delete() }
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
            val head = ByteArray(12); raf.readFully(head)
            if (String(head, 0, 4, Charsets.US_ASCII) != "RIFF") return ShortArray(0)
            var channels = 1
            while (raf.filePointer + 8 <= raf.length()) {
                val idBytes = ByteArray(4); raf.readFully(idBytes)
                val id = String(idBytes, Charsets.US_ASCII)
                val sizeBytes = ByteArray(4); raf.readFully(sizeBytes)
                // Unsigned: 0xFFFFFFFF (streaming) = fino a fine file.
                val size = ByteBuffer.wrap(sizeBytes).order(ByteOrder.LITTLE_ENDIAN)
                    .int.toLong() and 0xFFFFFFFFL
                when (id) {
                    "fmt " -> {
                        val fmt = ByteArray(min(size, 16L).toInt()); raf.readFully(fmt)
                        if (fmt.size >= 4) {
                            channels = ByteBuffer.wrap(fmt, 2, 2)
                                .order(ByteOrder.LITTLE_ENDIAN).short.toInt().coerceIn(1, 2)
                        }
                        raf.seek(raf.filePointer + (size - fmt.size) + (size % 2))
                    }
                    "data" -> {
                        val frames = (min(size, raf.length() - raf.filePointer) /
                            (2 * channels)).coerceAtMost(
                                Logic.SAMPLE_RATE.toLong() * 60 * 15).toInt()
                        val out = ShortArray(frames)
                        val buf = ByteArray(65536)
                        var done = 0
                        while (done < frames) {
                            val want = min(buf.size, (frames - done) * 2 * channels)
                            val read = raf.read(buf, 0, want)
                            if (read <= 0) break
                            val bb = ByteBuffer.wrap(buf, 0, read)
                                .order(ByteOrder.LITTLE_ENDIAN)
                            val n = read / (2 * channels)
                            for (i in 0 until n) {
                                out[done + i] = if (channels == 1) bb.short
                                    else ((bb.short.toInt() + bb.short.toInt()) / 2).toShort()
                            }
                            done += n
                        }
                        return if (done == frames) out else out.copyOf(done)
                    }
                    else -> raf.seek(raf.filePointer + size + (size % 2))
                }
            }
            return ShortArray(0)
        }
    }
}

data class LatencyInfo(val estimatedMonitorMs: Double, val underruns: Int,
                       val wiredHeadphones: Boolean)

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

    init {
        // Cuffie cablate staccate: monitor spento subito e, se stavi
        // registrando, fermati e salva (il beat dall'altoparlante
        // finirebbe nel microfono e rovinerebbe il take).
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        runCatching {
            am?.registerAudioDeviceCallback(object : AudioDeviceCallback() {
                override fun onAudioDevicesRemoved(
                    removedDevices: Array<out AudioDeviceInfo>?,
                ) {
                    val wiredGone = removedDevices?.any {
                        it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                            it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                            it.type == AudioDeviceInfo.TYPE_USB_HEADSET
                    } == true && !wiredHeadphones()
                    if (!wiredGone) return
                    monitorKill = true
                    if (recording) {
                        lastError = "Cuffie staccate: registrazione " +
                            "fermata, take salvato fin qui"
                        onError?.invoke(lastError)
                        stopRecording(); pause()
                    } else if (playing) {
                        pause()
                    }
                }
            }, android.os.Handler(android.os.Looper.getMainLooper()))
        }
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

    fun latencyInfo(): LatencyInfo {
        val recMin = AudioRecord.getMinBufferSize(Logic.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val trackMin = AudioTrack.getMinBufferSize(Logic.SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val frames = (if (recMin > 0) recMin / 2 else 0) +
            (if (trackMin > 0) trackMin / 4 else 0)
        return LatencyInfo(frames * 1000.0 / Logic.SAMPLE_RATE, underruns,
            wiredHeadphones())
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
                val pos = positionFrames
                val gen = seekGen.get()
                if (pos >= totalFrames && !recording) { endedNaturally = true; break }
                if (recording && pos >= recordEndFrame && recordEndFrame != Long.MAX_VALUE) break
                // Mentre registri, il vecchio take del layer armato non
                // suona dal punch-in: senti beat + altre voci + te stesso.
                val exclude = if (recording && pos >= punchFrame) recordingLayer else -1
                Logic.mixBlock(out, block, pos, beat?.samples,
                    if (mix.beatMute) 0f else mix.beatVol,
                    layers, mix.layerVol, mix.layerMute, voiceOnly = false,
                    excludeLayer = exclude, layerSolo = mix.layerSolo)
                var written = 0
                while (written < out.size && playSession.get() == session) {
                    val w = track.write(out, written, out.size - written)
                    if (w < 0) {
                        lastError = "Errore audio $w"
                        if (playSession.get() == session) errorCb?.invoke(lastError)
                        return
                    }
                    written += w
                }
                if (playSession.get() == session && seekGen.get() == gen) {
                    positionFrames = pos + block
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
     * UNPROCESSED/VOICE_PERFORMANCE su alcuni Xiaomi si inizializzano ma
     * consegnano silenzio; MIC è la sorgente affidabile per registrare.
     * Il device integrato è forzato perché le cuffie cablate di
     * Alessandro non hanno microfono e non devono rubare l'ingresso.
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
                stoppedCb, checkpointCb)
        }, "studio-rec").apply {
            priority = Thread.MAX_PRIORITY; isDaemon = true; start()
        }
        play()
        return true
    }

    private fun recordLoop(
        recorder: AudioRecord, layer: Int, session: Int,
        countInDeadline: Long,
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
        var captured = ShortArray(expected)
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
                if (capturedSize >= Logic.SAMPLE_RATE * 60 * 15) {
                    lastError = "Registrazione fermata a 15 minuti: " +
                        "take salvato, continua da dove vuoi"
                    break
                }
                val read = recorder.read(buf, 0, block)
                val readEndNanos = System.nanoTime()
                if (read <= 0) {
                    if (read < 0) {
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
                        checkpointCb.invoke(layer, punchFrame, snapshot)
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
                if (capturedSize == 0) positionFrames = punchFrame
                countInDeadlineNanos = 0L
                pause()
            }
            if (stoppedCb == null && pendingTakeSaves > 0) pendingTakeSaves--
            try {
                stoppedCb?.invoke(layer, punchFrame,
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
        require(total <= Int.MAX_VALUE / 2) { "Traccia troppo lunga" }
        val beatSamples = beat?.samples
        val layerSnapshot = layers.copyOf()
        val volSnapshot = mix.layerVol.copyOf()
        val muteSnapshot = mix.layerMute.copyOf()
        val soloSnapshot = mix.layerSolo.copyOf()
        val beatVol = if (mix.beatMute) 0f else mix.beatVol
        var pos = 0L
        val block = 8192
        val nextBlock: (ShortArray) -> Int = { out ->
            if (pos >= total) 0 else {
                val n = min(block.toLong(), total - pos).toInt()
                Logic.mixBlock(out, n, pos, beatSamples, beatVol,
                    layerSnapshot, volSnapshot, muteSnapshot, voiceOnly,
                    layerSolo = soloSnapshot)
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
}
