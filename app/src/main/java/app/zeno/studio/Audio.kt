package app.zeno.studio

import android.content.Context
import android.media.AudioAttributes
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

    fun decode(file: File, name: String): BeatPcm {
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
            var srcCh = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
            val codec = MediaCodec.createDecoderByType(mime)
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                var raw = ShortArray(1 shl 20)
                var rawSize = 0
                val info = MediaCodec.BufferInfo()
                var inputDone = false; var outputDone = false; var guard = 0
                while (!outputDone && guard++ < 4_000_000) {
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
                                extractor.advance()
                            }
                        }
                    }
                    val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val f = codec.outputFormat
                            srcRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            srcCh = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
                        }
                        outIdx >= 0 -> {
                            val buf = codec.getOutputBuffer(outIdx)!!
                            buf.order(ByteOrder.LITTLE_ENDIAN)
                            buf.position(info.offset); buf.limit(info.offset + info.size)
                            val count = buf.remaining() / 2
                            require(rawSize + count <= MAX_FRAMES * 2) {
                                "Beat troppo lungo (max 10 minuti)"
                            }
                            if (rawSize + count > raw.size) {
                                var cap = raw.size
                                while (cap < rawSize + count) cap *= 2
                                raw = raw.copyOf(cap)
                            }
                            buf.asShortBuffer().get(raw, rawSize, count)
                            rawSize += count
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
                } else {
                    System.arraycopy(raw, 0, stereo, 0, srcFrames * 2)
                }
                if (srcRate == Logic.SAMPLE_RATE) return BeatPcm(stereo, name)
                val outFrames = (srcFrames.toLong() * Logic.SAMPLE_RATE / srcRate).toInt()
                require(outFrames <= MAX_FRAMES) { "Beat troppo lungo (max 10 minuti)" }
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

object Wav {
    /** Scrive WAV mono in streaming (layer), atomico via tmp. Solo thread IO. */
    fun writeMono(file: File, samples: ShortArray) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        BufferedOutputStream(FileOutputStream(tmp)).use { out ->
            out.write(Logic.wavHeader(samples.size * 2, 1))
            writeShorts(out, samples, samples.size)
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
                val size = ByteBuffer.wrap(sizeBytes).order(ByteOrder.LITTLE_ENDIAN).int
                when (id) {
                    "fmt " -> {
                        val fmt = ByteArray(min(size, 16)); raf.readFully(fmt)
                        if (fmt.size >= 4) {
                            channels = ByteBuffer.wrap(fmt, 2, 2)
                                .order(ByteOrder.LITTLE_ENDIAN).short.toInt().coerceIn(1, 2)
                        }
                        raf.seek(raf.filePointer + (size - fmt.size) + (size % 2))
                    }
                    "data" -> {
                        val frames = (min(size.toLong(), raf.length() - raf.filePointer) /
                            (2 * channels)).toInt()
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
class AudioEngine(private val context: Context) {
    val mix = MixSettings()
    @Volatile var beat: BeatPcm? = null
    val layers = arrayOfNulls<ShortArray>(Logic.LAYERS)
    val layerPeaks = arrayOfNulls<List<Float>>(Logic.LAYERS)

    @Volatile var positionFrames: Long = 0; private set
    @Volatile var punchFrame: Long = 0; private set
    @Volatile var playing: Boolean = false; private set
    @Volatile var recording: Boolean = false; private set
    @Volatile var inputLevel: Float = 0f; private set
    @Volatile var lastError: String = ""; private set
    @Volatile var underruns: Int = 0; private set
    @Volatile var monitorActive: Boolean = false; private set

    private val playSession = AtomicInteger(0)
    private val recordSession = AtomicInteger(0)
    var onRecordingStopped: ((layer: Int, startFrame: Long, samples: ShortArray) -> Unit)? = null
    var onPlaybackEnded: (() -> Unit)? = null

    val totalFrames: Long get() = max(
        beat?.frames?.toLong() ?: 0L,
        layers.maxOf { it?.size?.toLong() ?: 0L },
    )

    fun seekMs(ms: Long) {
        if (recording) return
        positionFrames = (ms * Logic.SAMPLE_RATE / 1000)
            .coerceIn(0, max(0L, totalFrames))
    }
    fun positionMs(): Long = max(0L, positionFrames) * 1000 / Logic.SAMPLE_RATE
    fun durationMs(): Long = totalFrames * 1000 / Logic.SAMPLE_RATE
    fun countInLeft(): Int =
        if (recording) Logic.countInSecondsLeft(positionFrames, punchFrame) else 0

    fun wiredHeadphones(): Boolean {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return false
        return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_USB_DEVICE
        }
    }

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
            .setBufferSizeInBytes(max(minBuf, 4096))
            .setTransferMode(AudioTrack.MODE_STREAM)
        if (Build.VERSION.SDK_INT >= 26) {
            builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        }
        return builder.build()
    }

    fun play() {
        if (playing) return
        if (positionFrames >= totalFrames && totalFrames > 0) positionFrames = 0
        playing = true
        val session = playSession.incrementAndGet()
        Thread({ playbackLoop(session) }, "studio-play").apply {
            priority = Thread.MAX_PRIORITY; isDaemon = true; start()
        }
    }

    /** Non bloccante: il thread audio esce da solo. */
    fun pause() {
        playSession.incrementAndGet()
        playing = false
    }

    fun stopAll() {
        if (recording) stopRecording()
        pause()
    }

    private fun playbackLoop(session: Int) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val track = try { newLowLatencyTrack() } catch (e: Exception) {
            lastError = "Audio non disponibile: ${e.message}"
            if (playSession.get() == session) playing = false
            return
        }
        val block = 1024
        val out = ShortArray(block * 2)
        var endedNaturally = false
        try {
            track.play()
            while (playSession.get() == session) {
                val pos = positionFrames
                if (pos >= totalFrames && !recording) { endedNaturally = true; break }
                Logic.mixBlock(out, block, pos, beat?.samples, mix.beatVol,
                    layers, mix.layerVol, mix.layerMute, voiceOnly = false)
                var written = 0
                while (written < out.size && playSession.get() == session) {
                    val w = track.write(out, written, out.size - written)
                    if (w < 0) { lastError = "Errore audio $w"; return }
                    written += w
                }
                if (playSession.get() == session) positionFrames = pos + block
                if (Build.VERSION.SDK_INT >= 24) underruns = track.underrunCount
            }
        } catch (e: Exception) {
            lastError = "Riproduzione fermata: ${e.message}"
        } finally {
            runCatching { track.stop() }; runCatching { track.release() }
            if (playSession.get() == session) {
                playing = false
                if (endedNaturally) onPlaybackEnded?.invoke()
            }
        }
    }

    /**
     * Registra sul layer scelto dal punch-in (posizione attuale).
     * Col conto: parte 3 s prima (o silenzio contato se a inizio traccia),
     * cattura solo dal punch-in. Ritorna false se microfono non disponibile.
     */
    fun startRecording(layer: Int): Boolean {
        if (recording) return false
        val minBuf = AudioRecord.getMinBufferSize(Logic.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) { lastError = "Microfono non disponibile"; return false }
        val recorder = try {
            AudioRecord(
                if (Build.VERSION.SDK_INT >= 29) MediaRecorder.AudioSource.VOICE_PERFORMANCE
                else MediaRecorder.AudioSource.VOICE_RECOGNITION,
                Logic.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, max(minBuf, 4096))
        } catch (e: SecurityException) {
            lastError = "Permesso microfono negato"; return false
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            lastError = "Microfono occupato o permesso mancante"
            runCatching { recorder.release() }; return false
        }
        punchFrame = positionFrames.coerceAtLeast(0L)
        positionFrames = Logic.countInStartFrame(punchFrame, mix.countIn)
        recording = true
        val session = recordSession.incrementAndGet()
        Thread({ recordLoop(recorder, layer, session) }, "studio-rec").apply {
            priority = Thread.MAX_PRIORITY; isDaemon = true; start()
        }
        if (!playing) play()
        return true
    }

    private fun recordLoop(recorder: AudioRecord, layer: Int, session: Int) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        var monitorTrack: AudioTrack? = null
        val block = 512
        val buf = ShortArray(block)
        val monitorBuf = ShortArray(block * 2)
        var captured = ShortArray(1 shl 18)
        var capturedSize = 0
        try {
            recorder.startRecording()
            // Monitor voce pulita: solo cuffie cablate (niente feedback/latenza BT).
            if (mix.monitorOn && wiredHeadphones()) {
                monitorTrack = newLowLatencyTrack().apply { play() }
                monitorActive = true
            }
            while (recording && recordSession.get() == session) {
                val read = recorder.read(buf, 0, block)
                if (read <= 0) {
                    if (read < 0) { lastError = "Errore microfono $read"; break }
                    continue
                }
                var peak = 0
                for (i in 0 until read) {
                    val a = abs(buf[i].toInt()); if (a > peak) peak = a
                }
                inputLevel = peak / 32768f
                if (positionFrames >= punchFrame) {
                    if (capturedSize + read > captured.size) {
                        captured = captured.copyOf(max(captured.size * 2, capturedSize + read))
                    }
                    System.arraycopy(buf, 0, captured, capturedSize, read)
                    capturedSize += read
                }
                if (monitorTrack != null) {
                    val g = mix.monitorVol / 100f
                    for (i in 0 until read) {
                        val v = (buf[i] * g).roundToInt()
                            .coerceIn(-32768, 32767).toShort()
                        monitorBuf[i * 2] = v; monitorBuf[i * 2 + 1] = v
                    }
                    monitorTrack.write(monitorBuf, 0, read * 2)
                }
            }
        } catch (e: Exception) {
            lastError = "Registrazione fermata: ${e.message}"
        } finally {
            runCatching { recorder.stop() }; runCatching { recorder.release() }
            runCatching { monitorTrack?.stop() }; runCatching { monitorTrack?.release() }
            monitorActive = false
            inputLevel = 0f
            recording = false
            pause()
            onRecordingStopped?.invoke(layer, punchFrame, captured.copyOf(capturedSize))
        }
    }

    /** Non bloccante: merge/salvataggio avvengono nella callback su IO. */
    fun stopRecording() {
        recording = false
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
        val beatVol = mix.beatVol
        var pos = 0L
        val block = 8192
        val nextBlock: (ShortArray) -> Int = { out ->
            if (pos >= total) 0 else {
                val n = min(block.toLong(), total - pos).toInt()
                Logic.mixBlock(out, n, pos, beatSamples, beatVol,
                    layerSnapshot, volSnapshot, muteSnapshot, voiceOnly)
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
