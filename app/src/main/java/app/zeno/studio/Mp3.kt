package app.zeno.studio

import java.io.File
import java.io.FileOutputStream
import javax.sound.sampled.AudioFormat

/**
 * Export MP3 vero: encoder jump3r (port Java di LAME, LGPL, dipendenza
 * de.sciss:jump3r) chiamato via reflection, così la compilazione non
 * dipende dalle sue firme e un suo errore diventa messaggio chiaro,
 * mai un crash. Gira su thread di background con progresso: la UI
 * resta fluida anche se l'encode dura.
 */
object Mp3 {
    const val BITRATE_KBPS = 192

    /**
     * Codifica PCM stereo interleaved 16-bit a 48 kHz in MP3.
     * [nextBlock] riempie il buffer passato e ritorna i frame scritti
     * (0 = fine). [onProgress] 0..1 se [totalFrames] > 0.
     */
    fun encode(
        dest: File, totalFrames: Long,
        nextBlock: (ShortArray) -> Int,
        onProgress: (Float) -> Unit = {},
    ) {
        val format = AudioFormat(Logic.SAMPLE_RATE.toFloat(), 16, 2, true, false)
        // Firme verificate sul jar jump3r 1.0.5 (javap):
        // LameEncoder(AudioFormat, bitRate, channelMode, quality, vbr),
        // encodeBuffer(byte[] pcm, offset, length, byte[] out).
        val encoderClass = try {
            Class.forName("de.sciss.jump3r.lowlevel.LameEncoder")
        } catch (e: Exception) {
            throw IllegalStateException("Encoder MP3 non disponibile")
        }
        val channelMode = encoderClass.getField("CHANNEL_MODE_STEREO").getInt(null)
        val quality = encoderClass.getField("QUALITY_HIGH").getInt(null)
        val encoder = encoderClass
            .getConstructor(AudioFormat::class.java, Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType)
            .newInstance(format, BITRATE_KBPS, channelMode, quality, false)
        val encodeBuffer = encoderClass.getMethod(
            "encodeBuffer", ByteArray::class.java, Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, ByteArray::class.java)
        val encodeFinish = encoderClass.getMethod("encodeFinish", ByteArray::class.java)
        val close = runCatching { encoderClass.getMethod("close") }.getOrNull()

        val blockFrames = 8192
        val interleaved = ShortArray(blockFrames * 2)
        val pcmBytes = ByteArray(blockFrames * 4)
        val mp3buf = ByteArray((blockFrames * 1.25).toInt() + 7200)
        var done = 0L
        dest.parentFile?.mkdirs()
        try {
            FileOutputStream(dest).buffered().use { out ->
                while (true) {
                    val frames = nextBlock(interleaved)
                    if (frames <= 0) break
                    for (i in 0 until frames * 2) {
                        val v = interleaved[i].toInt()
                        pcmBytes[i * 2] = (v and 0xFF).toByte()
                        pcmBytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
                    }
                    val n = try {
                        encodeBuffer.invoke(
                            encoder, pcmBytes, 0, frames * 4, mp3buf) as Int
                    } catch (e: java.lang.reflect.InvocationTargetException) {
                        throw IllegalStateException(
                            "Encoder MP3: ${e.targetException?.message ?: "errore"}")
                    }
                    if (n > 0) out.write(mp3buf, 0, n)
                    done += frames
                    if (totalFrames > 0) onProgress((done.toFloat() / totalFrames).coerceIn(0f, 1f))
                }
                val n = try {
                    encodeFinish.invoke(encoder, mp3buf) as Int
                } catch (e: java.lang.reflect.InvocationTargetException) {
                    throw IllegalStateException(
                        "Encoder MP3: ${e.targetException?.message ?: "errore"}")
                }
                if (n > 0) out.write(mp3buf, 0, n)
            }
        } catch (e: java.io.IOException) {
            throw IllegalStateException(
                if ((e.message ?: "").contains("No space", ignoreCase = true))
                    "Memoria del telefono piena: libera spazio e riprova"
                else e.message ?: "scrittura MP3 non riuscita")
        } finally {
            runCatching { close?.invoke(encoder) }
        }
        require(dest.length() > 0) { "MP3 vuoto" }
    }
}
