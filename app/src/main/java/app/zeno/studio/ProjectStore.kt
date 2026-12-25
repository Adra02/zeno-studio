package app.zeno.studio

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.util.Properties
import java.util.zip.ZipInputStream
import kotlin.math.max

/**
 * Progetti locali dell'app separata.
 * NOTA ZENO: ZENO 3.1.19 tiene testo in filesDir/zeno-data/projects/<id>/
 * blocco-note.txt e beat in filesDir/beat/<id>/ + prefs "zeno-beat-<id>".
 * Android vieta a un'altra app di leggere quei file privati: import diretto
 * impossibile senza modificare ZENO. Qui: import zip (testo+beat), import
 * testo e beat separati, e ricezione da Condividi (SEND/SEND_MULTIPLE).
 */
data class StudioProject(
    val id: String,
    var title: String,
    var lyrics: String = "",
    var beatName: String = "",
    val updatedAt: Long = System.currentTimeMillis(),
)

class ProjectStore(private val context: Context) {
    private val base = File(context.filesDir, "projects").apply { mkdirs() }

    fun dir(id: String) = File(base, id).apply { mkdirs() }
    fun beatFile(id: String) = File(dir(id), "beat.bin")
    fun layerFile(id: String, layer: Int) = File(dir(id), "layer$layer.wav")
    fun layerBackup(id: String, layer: Int) = File(dir(id), "layer$layer.bak.wav")

    fun list(): List<StudioProject> =
        base.listFiles()?.filter { it.isDirectory }?.mapNotNull { load(it.name) }
            ?.sortedByDescending { it.updatedAt } ?: emptyList()

    fun create(title: String = "Nuova traccia"): StudioProject {
        val id = "s" + System.currentTimeMillis().toString(36) +
            (0..9999).random().toString().padStart(4, '0')
        val p = StudioProject(id, title)
        save(p, FxParams())
        return p
    }

    fun load(id: String): StudioProject? {
        val d = File(base, id)
        if (!d.isDirectory) return null
        val meta = Properties()
        val mf = File(d, "meta.properties")
        if (mf.isFile) runCatching { mf.inputStream().use { meta.load(it) } }
        val lyrics = runCatching { File(d, "lyrics.txt").readText(Charsets.UTF_8) }.getOrDefault("")
        return StudioProject(
            id = id,
            title = meta.getProperty("title", "Traccia"),
            lyrics = lyrics,
            beatName = meta.getProperty("beatName", ""),
            updatedAt = meta.getProperty("updatedAt", "0").toLongOrNull() ?: 0L,
        )
    }

    fun save(p: StudioProject, params: FxParams) {
        val d = dir(p.id)
        File(d, "lyrics.txt").writeText(p.lyrics, Charsets.UTF_8)
        val meta = Properties()
        meta.setProperty("title", p.title)
        meta.setProperty("beatName", p.beatName)
        meta.setProperty("updatedAt", System.currentTimeMillis().toString())
        meta.setProperty("autotuneOn", params.autotuneOn.toString())
        meta.setProperty("amount", params.amount.toString())
        meta.setProperty("retuneMs", params.retuneMs.toString())
        meta.setProperty("keyRoot", params.keyRoot.toString())
        meta.setProperty("scale", params.scale.name)
        meta.setProperty("gate", params.gate.toString())
        meta.setProperty("saturation", params.saturation.toString())
        meta.setProperty("comp", params.comp.toString())
        meta.setProperty("eqLow", params.eqLow.toString())
        meta.setProperty("eqMid", params.eqMid.toString())
        meta.setProperty("eqHigh", params.eqHigh.toString())
        meta.setProperty("deesser", params.deesser.toString())
        meta.setProperty("echoMix", params.echoMix.toString())
        meta.setProperty("echoMs", params.echoMs.toString())
        meta.setProperty("reverbMix", params.reverbMix.toString())
        meta.setProperty("voiceVol", params.voiceVol.toString())
        meta.setProperty("beatVol", params.beatVol.toString())
        File(d, "meta.properties").outputStream().use { meta.store(it, "studio") }
    }

    fun loadParams(id: String, into: FxParams) {
        val mf = File(dir(id), "meta.properties")
        if (!mf.isFile) return
        val meta = Properties()
        runCatching { mf.inputStream().use { meta.load(it) } }.getOrElse { return }
        fun f(k: String, cur: Float) = meta.getProperty(k)?.toFloatOrNull() ?: cur
        into.autotuneOn = meta.getProperty("autotuneOn")?.toBooleanStrictOrNull() ?: into.autotuneOn
        into.amount = f("amount", into.amount)
        into.retuneMs = f("retuneMs", into.retuneMs)
        into.keyRoot = meta.getProperty("keyRoot")?.toIntOrNull()?.coerceIn(0, 11) ?: into.keyRoot
        into.scale = runCatching { Scale.valueOf(meta.getProperty("scale", "MINOR")) }.getOrDefault(Scale.MINOR)
        into.gate = f("gate", into.gate); into.saturation = f("saturation", into.saturation)
        into.comp = f("comp", into.comp); into.eqLow = f("eqLow", into.eqLow)
        into.eqMid = f("eqMid", into.eqMid); into.eqHigh = f("eqHigh", into.eqHigh)
        into.deesser = f("deesser", into.deesser); into.echoMix = f("echoMix", into.echoMix)
        into.echoMs = f("echoMs", into.echoMs); into.reverbMix = f("reverbMix", into.reverbMix)
        into.voiceVol = f("voiceVol", into.voiceVol); into.beatVol = f("beatVol", into.beatVol)
    }

    fun delete(id: String) { runCatching { File(base, id).deleteRecursively() } }

    fun displayName(uri: Uri): String {
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c ->
                    if (c.moveToFirst()) {
                        val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (i >= 0) c.getString(i)?.takeIf { it.isNotBlank() }?.let { return it }
                    }
                }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "file"
    }

    fun copyUriTo(uri: Uri, dest: File): Long {
        dest.parentFile?.mkdirs()
        val tmp = File(dest.parentFile, dest.name + ".tmp")
        var total = 0L
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("File non leggibile")
        input.use { ins ->
            tmp.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val r = ins.read(buf); if (r < 0) break
                    total += r
                    require(total <= 300L * 1024 * 1024) { "File troppo grande" }
                    out.write(buf, 0, r)
                }
            }
        }
        require(total > 0) { "File vuoto" }
        if (!tmp.renameTo(dest)) { tmp.copyTo(dest, overwrite = true); tmp.delete() }
        return total
    }

    fun readTextUri(uri: Uri): String {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Testo non leggibile")
        return input.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    /**
     * Import zip progetto: dentro cerca un .txt (testo) e un audio (beat).
     * Accetta anche nomi ZENO: blocco-note.txt + beat.*.
     */
    fun importZip(uri: Uri): StudioProject {
        val p = create("Importato")
        var foundText = false; var foundBeat = false
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Zip non leggibile")
        ZipInputStream(input).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val name = entry.name.substringAfterLast('/').lowercase()
                val bytes = zip.readBytes()
                when {
                    !entry.isDirectory && (name.endsWith(".txt") || name == "blocco-note.txt") && !foundText -> {
                        p.lyrics = bytes.toString(Charsets.UTF_8); foundText = true
                        p.title = p.lyrics.lines().firstOrNull { it.isNotBlank() }?.trim()?.take(60)
                            ?: p.title
                    }
                    !entry.isDirectory && isAudioName(name) && !foundBeat -> {
                        beatFile(p.id).writeBytes(bytes)
                        p.beatName = entry.name.substringAfterLast('/')
                        foundBeat = true
                    }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        require(foundText || foundBeat) { "Nello zip non c'è testo né beat" }
        save(p, FxParams())
        return p
    }

    fun isAudioName(name: String): Boolean =
        listOf(".mp3", ".m4a", ".wav", ".ogg", ".flac", ".aac", ".bin")
            .any { name.lowercase().endsWith(it) }

    /** Unisci take registrato nel layer alla posizione (sovrascrive da lì). */
    fun mergeTake(existing: ShortArray?, startFrame: Long, take: ShortArray): ShortArray {
        if (take.isEmpty()) return existing ?: ShortArray(0)
        val end = startFrame + take.size
        val size = max(existing?.size?.toLong() ?: 0L, end).toInt()
        val out = ShortArray(size)
        if (existing != null) System.arraycopy(existing, 0, out, 0, existing.size)
        System.arraycopy(take, 0, out, startFrame.toInt(), take.size)
        return out
    }
}
