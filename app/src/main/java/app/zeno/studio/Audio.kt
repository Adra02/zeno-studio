package app.zeno.studio

import android.content.Context
import android.media.*
import android.os.Build
import android.os.Process
import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.*

/** PCM stereo interleaved 16-bit a 48 kHz (beat, intatto: mai processato). */
class BeatPcm(val samples: ShortArray, val name: String) {
    val frames: Int get() = samples.size / 2
    val durationMs: Long get() = frames * 1000L / SAMPLE_RATE
    fun peaks(buckets: Int): List<Float> {
        if (frames == 0) return emptyList()
        val out = FloatArray(buckets)
        val per = max(1, frames / buckets)
        for (b in 0 until buckets) {
            var m = 0
            val start = b * per
            var i = start
            while (i < min(frames, start + per)) {
                val v = max(abs(samples[i * 2].toInt()), abs(samples[i * 2 + 1].toInt()))
                if (v > m) m = v
                i += max(1, per / 64)
            }
            out[b] = m / 32768f
        }
        return out.toList()
    }
    companion object { const val SAMPLE_RATE = 48000 }
}

/** Decodifica qualsiasi audio Android (mp3/m4a/wav/ogg/flac) in PCM 48k stereo. */
object BeatDecoder {
    fun decode(file: File, name: String): BeatPcm {
        val extractor = MediaExtractor()
        extractor.setDataSource(file.absolutePath)
        var track = -1; var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            if ((f.getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) { track = i; format = f; break }
        }
        require(track >= 0 && format != null) { "Nessuna traccia audio nel file" }
        extractor.selectTrack(track)
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        val srcRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val srcCh = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, null, null, 0)
        codec.start()
        val raw = ArrayList<Short>(1 shl 20)
        val info = MediaCodec.BufferInfo()
        var inputDone = false; var outputDone = false
        var guard = 0
        while (!outputDone && guard++ < 2_000_000) {
            if (!inputDone) {
                val idx = codec.dequeueInputBuffer(10_000)
                if (idx >= 0) {
                    val buf = codec.getInputBuffer(idx)!!
                    val size = extractor.readSampleData(buf, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(idx, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val outIdx = codec.dequeueOutputBuffer(info, 10_000)
            if (outIdx >= 0) {
                val buf = codec.getOutputBuffer(outIdx)!!
                buf.order(ByteOrder.LITTLE_ENDIAN)
                buf.position(info.offset); buf.limit(info.offset + info.size)
                while (buf.remaining() >= 2) raw.add(buf.short)
                codec.releaseOutputBuffer(outIdx, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
            }
        }
        codec.stop(); codec.release(); extractor.release()
        require(raw.isNotEmpty()) { "Beat vuoto o non leggibile" }
        // a stereo
        val srcFrames = raw.size / srcCh
        val stereo = ShortArray(srcFrames * 2)
        for (i in 0 until srcFrames) {
            if (srcCh == 1) { stereo[i * 2] = raw[i]; stereo[i * 2 + 1] = raw[i] }
            else { stereo[i * 2] = raw[i * 2]; stereo[i * 2 + 1] = raw[i * 2 + 1] }
        }
        // resample lineare a 48k se serve
        if (srcRate == BeatPcm.SAMPLE_RATE) return BeatPcm(stereo, name)
        val outFrames = (srcFrames.toLong() * BeatPcm.SAMPLE_RATE / srcRate).toInt()
        val out = ShortArray(outFrames * 2)
        for (i in 0 until outFrames) {
            val srcPos = i.toDouble() * srcRate / BeatPcm.SAMPLE_RATE
            val s0 = floor(srcPos).toInt().coerceIn(0, srcFrames - 1)
            val s1 = min(srcFrames - 1, s0 + 1)
            val frac = (srcPos - s0).toFloat()
            for (c in 0..1) {
                val a = stereo[s0 * 2 + c].toFloat(); val b = stereo[s1 * 2 + c].toFloat()
                out[i * 2 + c] = (a + (b - a) * frac).roundToInt().coerceIn(-32768, 32767).toShort()
            }
        }
        return BeatPcm(out, name)
    }
}

object Wav {
    fun writeMono(file: File, samples: ShortArray, sampleRate: Int = 48000) =
        write(file, samples, 1, sampleRate)
    fun writeStereo(file: File, samples: ShortArray, sampleRate: Int = 48000) =
        write(file, samples, 2, sampleRate)

    private fun write(file: File, samples: ShortArray, channels: Int, sampleRate: Int) {
        file.parentFile?.mkdirs()
        val dataBytes = samples.size * 2
        BufferedOutputStream(FileOutputStream(file)).use { out ->
            val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            h.put("RIFF".toByteArray()); h.putInt(36 + dataBytes); h.put("WAVE".toByteArray())
            h.put("fmt ".toByteArray()); h.putInt(16); h.putShort(1); h.putShort(channels.toShort())
            h.putInt(sampleRate); h.putInt(sampleRate * channels * 2)
            h.putShort((channels * 2).toShort()); h.putShort(16)
            h.put("data".toByteArray()); h.putInt(dataBytes)
            out.write(h.array())
            val buf = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN)
            var i = 0
            while (i < samples.size) {
                buf.clear()
                while (buf.remaining() >= 2 && i < samples.size) buf.putShort(samples[i++])
                out.write(buf.array(), 0, buf.position())
            }
        }
    }

    /** Legge WAV PCM16 mono/stereo -> mono (media canali se stereo). */
    fun readMono(file: File): ShortArray {
        if (!file.isFile || file.length() < 44) return ShortArray(0)
        val bytes = file.readBytes()
        // cerca chunk data
        var pos = 12; var channels = 1; var dataStart = -1; var dataLen = 0
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = ByteBuffer.wrap(bytes, pos + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
            if (id == "fmt " && size >= 16) {
                channels = ByteBuffer.wrap(bytes, pos + 10, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt().coerceIn(1, 2)
            }
            if (id == "data") { dataStart = pos + 8; dataLen = min(size, bytes.size - dataStart); break }
            pos += 8 + size + (size % 2)
        }
        if (dataStart < 0) return ShortArray(0)
        val frames = dataLen / (2 * channels)
        val out = ShortArray(frames)
        val bb = ByteBuffer.wrap(bytes, dataStart, dataLen).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            if (channels == 1) out[i] = bb.short
            else out[i] = ((bb.short.toInt() + bb.short.toInt()) / 2).toShort()
        }
        return out
    }

    fun peaks(samples: ShortArray, buckets: Int): List<Float> {
        if (samples.isEmpty()) return emptyList()
        val out = FloatArray(buckets)
        val per = max(1, samples.size / buckets)
        for (b in 0 until buckets) {
            var m = 0; var i = b * per
            while (i < min(samples.size, (b + 1) * per)) {
                val v = abs(samples[i].toInt()); if (v > m) m = v
                i += max(1, per / 64)
            }
            out[b] = m / 32768f
        }
        return out.toList()
    }
}

data class LatencyInfo(
    val recordBufferFrames: Int,
    val trackBufferFrames: Int,
    val framesPerBurst: Int,
    val deviceSampleRate: Int,
    val underruns: Int,
    val estimatedMonitorMs: Double,
)

/**
 * Motore: riproduzione beat+voci, registrazione manuale su layer scelto,
 * monitor realtime con Auto-Tune. AudioTrack PERFORMANCE_MODE_LOW_LATENCY,
 * buffer minimo. Misura e riporta latenza stimata e underrun: mai "zero".
 */
class AudioEngine(private val context: Context) {
    val params = FxParams()
    @Volatile var beat: BeatPcm? = null
    val layers = arrayOfNulls<ShortArray>(4)
    val layerFxOn = booleanArrayOf(true, true, false, true)
    val layerMute = BooleanArray(4)
    val layerVol = floatArrayOf(100f, 85f, 90f, 80f)

    @Volatile var positionFrames: Long = 0; private set
    @Volatile var playing: Boolean = false; private set
    @Volatile var recording: Boolean = false; private set
    @Volatile var monitorOn: Boolean = true
    @Volatile var inputLevel: Float = 0f; private set
    @Volatile var lastError: String = ""; private set
    @Volatile var underruns: Int = 0; private set
    @Volatile var detectedFreq: Double = 0.0; private set
    @Volatile var correctionSemis: Double = 0.0; private set

    private val stopFlag = AtomicBoolean(false)
    private var playThread: Thread? = null
    private var recordThread: Thread? = null
    private var recordStartFrame: Long = 0
    private var recordLayer: Int = 0
    private val recordedChunks = ArrayList<ShortArray>()
    @Volatile var recordedFrames: Int = 0; private set
    var onRecordingStopped: ((layer: Int, startFrame: Long, samples: ShortArray) -> Unit)? = null
    var onPlaybackEnded: (() -> Unit)? = null

    val totalFrames: Long get() = max(
        beat?.frames?.toLong() ?: 0L,
        layers.maxOf { it?.size?.toLong() ?: 0L },
    )

    fun seekMs(ms: Long) {
        positionFrames = (ms * BeatPcm.SAMPLE_RATE / 1000).coerceIn(0, max(0L, totalFrames))
    }
    fun positionMs(): Long = positionFrames * 1000 / BeatPcm.SAMPLE_RATE
    fun durationMs(): Long = totalFrames * 1000 / BeatPcm.SAMPLE_RATE

    fun latencyInfo(): LatencyInfo {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val burst = am?.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull() ?: 0
        val devRate = am?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 48000
        val recMin = AudioRecord.getMinBufferSize(
            BeatPcm.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val trackMin = AudioTrack.getMinBufferSize(
            BeatPcm.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val recFrames = if (recMin > 0) recMin / 2 else 0
        val trackFrames = if (trackMin > 0) trackMin / 4 else 0
        val autotuneFrames = if (params.autotuneOn) 1536 else 0
        val estMs = (recFrames + trackFrames + autotuneFrames) * 1000.0 / BeatPcm.SAMPLE_RATE
        return LatencyInfo(recFrames, trackFrames, burst, devRate, underruns, estMs)
    }

    private fun newLowLatencyTrack(): AudioTrack {
        val minBuf = AudioTrack.getMinBufferSize(
            BeatPcm.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val builder = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder()
                .setSampleRate(BeatPcm.SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(max(minBuf, 4096))
            .setTransferMode(AudioTrack.MODE_STREAM)
        if (Build.VERSION.SDK_INT >= 26) builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        return builder.build()
    }

    fun play() {
        if (playing) return
        if (positionFrames >= totalFrames && totalFrames > 0) positionFrames = 0
        stopFlag.set(false)
        playing = true
        playThread = Thread({ playbackLoop() }, "studio-play").apply {
            priority = Thread.MAX_PRIORITY; isDaemon = true; start()
        }
    }

    fun pause() {
        stopFlag.set(true)
        playing = false
        playThread?.join(500); playThread = null
    }

    fun stopAll() {
        if (recording) stopRecording()
        pause()
    }

    private fun playbackLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val track = try { newLowLatencyTrack() } catch (e: Exception) {
            lastError = "Audio non disponibile: ${e.message}"; playing = false; return
        }
        val chains = Array(4) { VoiceChain() }
        val block = 512
        val mix = ShortArray(block * 2)
        val voiceIn = FloatArray(block)
        val voiceOut = FloatArray(block * 2)
        val accL = FloatArray(block); val accR = FloatArray(block)
        try {
            track.play()
            while (!stopFlag.get()) {
                val pos = positionFrames
                if (pos >= totalFrames && !recording) break
                accL.fill(0f); accR.fill(0f)
                // Beat: campioni originali, solo volume scelto da lui
                val b = beat
                val beatGain = params.beatVol / 100f
                if (b != null) {
                    for (i in 0 until block) {
                        val f = pos + i
                        if (f < b.frames) {
                            accL[i] += b.samples[(f * 2).toInt()] / 32768f * beatGain
                            accR[i] += b.samples[(f * 2 + 1).toInt()] / 32768f * beatGain
                        }
                    }
                }
                // Voci: catena effetti solo su di loro
                for (layer in 0..3) {
                    val data = layers[layer] ?: continue
                    if (layerMute[layer]) continue
                    var any = false
                    for (i in 0 until block) {
                        val f = pos + i
                        val v = if (f < data.size) data[f.toInt()] / 32768f else 0f
                        voiceIn[i] = v; if (v != 0f) any = true
                    }
                    if (!any && !layerFxOn[layer]) continue
                    val gain = layerVol[layer] / 100f
                    if (layerFxOn[layer]) {
                        val chain = chains[layer]
                        chain.params.copyFrom(params)
                        chain.params.voiceVol = 100f
                        chain.markEqDirty()
                        chain.process(voiceIn, 0, block, voiceOut)
                        for (i in 0 until block) {
                            accL[i] += voiceOut[i * 2] * gain
                            accR[i] += voiceOut[i * 2 + 1] * gain
                        }
                    } else {
                        for (i in 0 until block) {
                            accL[i] += voiceIn[i] * gain; accR[i] += voiceIn[i] * gain
                        }
                    }
                }
                for (i in 0 until block) {
                    mix[i * 2] = (accL[i].coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
                    mix[i * 2 + 1] = (accR[i].coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
                }
                var written = 0
                while (written < mix.size && !stopFlag.get()) {
                    val w = track.write(mix, written, mix.size - written)
                    if (w < 0) { lastError = "Errore audio $w"; stopFlag.set(true); break }
                    written += w
                }
                positionFrames = pos + block
                if (Build.VERSION.SDK_INT >= 24) underruns = track.underrunCount
            }
        } catch (e: Exception) {
            lastError = "Riproduzione fermata: ${e.message}"
        } finally {
            runCatching { track.stop() }; runCatching { track.release() }
            val ended = !stopFlag.get()
            playing = false
            if (ended) onPlaybackEnded?.invoke()
        }
    }

    /** Registra sul layer scelto dalla posizione attuale. Ritorna false se microfono negato/occupato. */
    fun startRecording(layer: Int): Boolean {
        if (recording) return false
        val minBuf = AudioRecord.getMinBufferSize(
            BeatPcm.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) { lastError = "Microfono non disponibile"; return false }
        val recorder = try {
            AudioRecord(
                if (Build.VERSION.SDK_INT >= 29) MediaRecorder.AudioSource.VOICE_PERFORMANCE else MediaRecorder.AudioSource.VOICE_RECOGNITION,
                BeatPcm.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, max(minBuf, 4096),
            )
        } catch (e: SecurityException) {
            lastError = "Permesso microfono negato"; return false
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            lastError = "Microfono occupato o permesso mancante"
            runCatching { recorder.release() }; return false
        }
        recordLayer = layer
        recordStartFrame = positionFrames
        synchronized(recordedChunks) { recordedChunks.clear() }
        recordedFrames = 0
        recording = true
        if (!playing) play()
        recordThread = Thread({ recordLoop(recorder) }, "studio-rec").apply {
            priority = Thread.MAX_PRIORITY; isDaemon = true; start()
        }
        return true
    }

    private fun recordLoop(recorder: AudioRecord) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val monitorChain = VoiceChain()
        var monitorTrack: AudioTrack? = null
        val block = 256
        val buf = ShortArray(block)
        val floatIn = FloatArray(block)
        val stereoOut = FloatArray(block * 2)
        val monitorBuf = ShortArray(block * 2)
        try {
            recorder.startRecording()
            if (monitorOn) {
                monitorTrack = newLowLatencyTrack().apply { play() }
            }
            while (recording) {
                val read = recorder.read(buf, 0, block)
                if (read <= 0) {
                    if (read < 0) { lastError = "Errore microfono $read"; break }
                    continue
                }
                val chunk = buf.copyOf(read)
                synchronized(recordedChunks) { recordedChunks.add(chunk) }
                recordedFrames += read
                var peak = 0f
                for (i in 0 until read) {
                    floatIn[i] = buf[i] / 32768f
                    val a = abs(floatIn[i]); if (a > peak) peak = a
                }
                inputLevel = peak
                if (monitorTrack != null) {
                    monitorChain.params.copyFrom(params)
                    monitorChain.markEqDirty()
                    monitorChain.process(floatIn, 0, read, stereoOut)
                    detectedFreq = monitorChain.detectedFreq
                    correctionSemis = monitorChain.correctionSemitones
                    for (i in 0 until read) {
                        monitorBuf[i * 2] = (stereoOut[i * 2].coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
                        monitorBuf[i * 2 + 1] = (stereoOut[i * 2 + 1].coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
                    }
                    monitorTrack.write(monitorBuf, 0, read * 2)
                }
            }
        } catch (e: Exception) {
            lastError = "Registrazione fermata: ${e.message}"
        } finally {
            runCatching { recorder.stop() }; runCatching { recorder.release() }
            runCatching { monitorTrack?.stop() }; runCatching { monitorTrack?.release() }
            inputLevel = 0f
            val all: ShortArray
            synchronized(recordedChunks) {
                all = ShortArray(recordedChunks.sumOf { it.size })
                var o = 0
                for (c in recordedChunks) { System.arraycopy(c, 0, all, o, c.size); o += c.size }
                recordedChunks.clear()
            }
            val wasRecording = recording
            recording = false
            if (wasRecording || all.isNotEmpty()) {
                onRecordingStopped?.invoke(recordLayer, recordStartFrame, all)
            }
        }
    }

    fun stopRecording() {
        recording = false
        recordThread?.join(1500); recordThread = null
        pause()
    }

    /** Mix offline: beat intatto (solo volume) + voci con effetti. */
    fun renderMix(voiceOnly: Boolean): ShortArray {
        val total = totalFrames
        require(total > 0) { "Niente da esportare" }
        val out = ShortArray((total * 2).toInt())
        val chains = Array(4) { VoiceChain() }
        val block = 4096
        val voiceIn = FloatArray(block)
        val voiceOut = FloatArray(block * 2)
        var pos = 0L
        while (pos < total) {
            val n = min(block.toLong(), total - pos).toInt()
            val accL = FloatArray(n); val accR = FloatArray(n)
            val b = beat
            if (!voiceOnly && b != null) {
                val g = params.beatVol / 100f
                for (i in 0 until n) {
                    val f = pos + i
                    if (f < b.frames) {
                        accL[i] += b.samples[(f * 2).toInt()] / 32768f * g
                        accR[i] += b.samples[(f * 2 + 1).toInt()] / 32768f * g
                    }
                }
            }
            for (layer in 0..3) {
                val data = layers[layer] ?: continue
                if (layerMute[layer]) continue
                for (i in 0 until n) {
                    val f = pos + i
                    voiceIn[i] = if (f < data.size) data[f.toInt()] / 32768f else 0f
                }
                val gain = layerVol[layer] / 100f
                if (layerFxOn[layer]) {
                    val chain = chains[layer]
                    chain.params.copyFrom(params); chain.params.voiceVol = 100f
                    chain.markEqDirty()
                    chain.process(voiceIn, 0, n, voiceOut)
                    for (i in 0 until n) {
                        accL[i] += voiceOut[i * 2] * gain; accR[i] += voiceOut[i * 2 + 1] * gain
                    }
                } else {
                    for (i in 0 until n) { accL[i] += voiceIn[i] * gain; accR[i] += voiceIn[i] * gain }
                }
            }
            for (i in 0 until n) {
                out[((pos + i) * 2).toInt()] = (accL[i].coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
                out[((pos + i) * 2 + 1).toInt()] = (accR[i].coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
            }
            pos += n
        }
        return out
    }
}
