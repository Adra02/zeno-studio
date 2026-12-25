package app.zeno.studio

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.util.Properties
import java.util.concurrent.Executors
import java.util.zip.ZipInputStream

/**
 * Progetti locali, nessun account, nessuna rete.
 * Import automatico da ZENO ("Apri in Studio": SEND_MULTIPLE testo+beat),
 * zip testo+beat, file separati, Condividi.
 * Salvataggi su executor singolo: mai blocchi sul main thread, mai gare.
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
    private val saveExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "studio-save").apply { isDaemon = true }
    }

    fun dir(id: String) = File(base, id).apply { mkdirs() }
    fun beatFile(id: String) = File(dir(id), "beat.bin")
    fun layerFile(id: String, layer: Int) = File(dir(id), "layer$layer.wav")
    fun layerBackup(id: String, layer: Int) = File(dir(id), "layer$layer.bak.wav")
    private fun undoMarker(id: String, layer: Int) = File(dir(id), "layer$layer.undo")

    /** Lista leggera: solo meta, il testo si carica aprendo il progetto. */
    fun list(): List<StudioProject> =
        base.listFiles()?.filter { it.isDirectory }?.mapNotNull { loadMeta(it.name) }
            ?.sortedByDescending { it.updatedAt } ?: emptyList()

    fun create(title: String = "Nuova traccia"): StudioProject {
        val id = "s" + System.currentTimeMillis().toString(36) +
            (0..9999).random().toString().padStart(4, '0')
        val p = StudioProject(id, title)
        save(p, MixSettings())
        return p
    }

    private fun readMeta(id: String): Properties {
        val meta = Properties()
        val mf = File(File(base, id), "meta.properties")
        if (mf.isFile) runCatching { mf.inputStream().use { meta.load(it) } }
        return meta
    }

    fun loadMeta(id: String): StudioProject? {
        if (!File(base, id).isDirectory) return null
        val meta = readMeta(id)
        return StudioProject(
            id = id,
            title = meta.getProperty("title", "Traccia"),
            beatName = meta.getProperty("beatName", ""),
            updatedAt = meta.getProperty("updatedAt", "0").toLongOrNull() ?: 0L,
        )
    }

    /** Progetto completo col testo. Chiamare da IO. */
    fun load(id: String): StudioProject? {
        val p = loadMeta(id) ?: return null
        p.lyrics = runCatching {
            File(File(base, id), "lyrics.txt").readText(Charsets.UTF_8)
        }.getOrDefault("")
        return p
    }

    /** Scrittura sincrona: solo da thread IO/executor, mai dal main. */
    fun save(p: StudioProject, mix: MixSettings) {
        val d = dir(p.id)
        val tmp = File(d, "lyrics.txt.tmp")
        tmp.writeText(p.lyrics, Charsets.UTF_8)
        if (!tmp.renameTo(File(d, "lyrics.txt"))) {
            tmp.copyTo(File(d, "lyrics.txt"), overwrite = true); tmp.delete()
        }
        val meta = Properties()
        meta.setProperty("title", p.title)
        meta.setProperty("beatName", p.beatName)
        meta.setProperty("updatedAt", System.currentTimeMillis().toString())
        meta.setProperty("beatVol", mix.beatVol.toString())
        for (i in 0 until Logic.LAYERS) {
            meta.setProperty("layerVol$i", mix.layerVol[i].toString())
            meta.setProperty("layerMute$i", mix.layerMute[i].toString())
        }
        meta.setProperty("monitorOn", mix.monitorOn.toString())
        meta.setProperty("monitorVol", mix.monitorVol.toString())
        meta.setProperty("countIn", mix.countIn.toString())
        meta.setProperty("selectedLayer", mix.selectedLayer.toString())
        val mtmp = File(d, "meta.properties.tmp")
        mtmp.outputStream().use { meta.store(it, "studio") }
        if (!mtmp.renameTo(File(d, "meta.properties"))) {
            mtmp.copyTo(File(d, "meta.properties"), overwrite = true); mtmp.delete()
        }
    }

    /** Autosave: accodato, il main thread non aspetta mai. */
    fun saveAsync(p: StudioProject, mix: MixSettings) {
        val snapshot = StudioProject(p.id, p.title, p.lyrics, p.beatName)
        val mixCopy = MixSettings().apply { copyFrom(mix) }
        saveExecutor.execute { runCatching { save(snapshot, mixCopy) } }
    }

    fun loadMix(id: String, into: MixSettings) {
        val meta = readMeta(id)
        fun f(k: String, cur: Float) = meta.getProperty(k)?.toFloatOrNull() ?: cur
        into.beatVol = f("beatVol", into.beatVol)
        for (i in 0 until Logic.LAYERS) {
            into.layerVol[i] = f("layerVol$i", into.layerVol[i])
            into.layerMute[i] = meta.getProperty("layerMute$i")
                ?.toBooleanStrictOrNull() ?: into.layerMute[i]
        }
        into.monitorOn = meta.getProperty("monitorOn")?.toBooleanStrictOrNull()
            ?: into.monitorOn
        into.monitorVol = f("monitorVol", into.monitorVol)
        into.countIn = meta.getProperty("countIn")?.toBooleanStrictOrNull() ?: into.countIn
        into.selectedLayer = meta.getProperty("selectedLayer")?.toIntOrNull()
            ?.coerceIn(0, Logic.LAYERS - 1) ?: into.selectedLayer
    }

    fun delete(id: String) { runCatching { File(base, id).deleteRecursively() } }

    // --- Annulla take: backup del layer prima dell'ultimo take/elimina ---
    fun hasUndo(id: String, layer: Int): Boolean = undoMarker(id, layer).isFile

    /** Da chiamare su IO prima di sovrascrivere/eliminare un layer. */
    fun stashUndo(id: String, layer: Int, previous: ShortArray?) {
        if (previous != null && previous.isNotEmpty()) {
            Wav.writeMono(layerBackup(id, layer), previous)
            undoMarker(id, layer).writeText("file")
        } else {
            layerBackup(id, layer).delete()
            undoMarker(id, layer).writeText("empty")
        }
    }

    /** Ripristina il layer com'era prima dell'ultimo take. Solo IO. */
    fun applyUndo(id: String, layer: Int): ShortArray? {
        val marker = undoMarker(id, layer)
        val kind = runCatching { marker.readText().trim() }.getOrDefault("")
        marker.delete()
        return if (kind == "file") {
            val restored = Wav.readMono(layerBackup(id, layer))
            layerBackup(id, layer).delete()
            if (restored.isEmpty()) {
                layerFile(id, layer).delete(); null
            } else {
                Wav.writeMono(layerFile(id, layer), restored); restored
            }
        } else {
            layerFile(id, layer).delete(); null
        }
    }

    fun displayName(uri: Uri): String {
        runCatching {
            context.contentResolver.query(uri,
                arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c ->
                    if (c.moveToFirst()) {
                        val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (i >= 0) c.getString(i)?.takeIf { it.isNotBlank() }
                            ?.let { return it }
                    }
                }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "file"
    }

    /** Copia in streaming con tetto, atomica. Solo IO. */
    fun copyUriTo(uri: Uri, dest: File): Long {
        dest.parentFile?.mkdirs()
        val tmp = File(dest.parentFile, dest.name + ".tmp")
        var total = 0L
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("File non leggibile")
        input.use { ins ->
            tmp.outputStream().buffered().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val r = ins.read(buf); if (r < 0) break
                    total += r
                    require(total <= MAX_BEAT_BYTES) { "File troppo grande" }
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
        return input.use { ins ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(32 * 1024); var total = 0
            while (true) {
                val r = ins.read(buf); if (r < 0) break
                total += r
                require(total <= MAX_TEXT_BYTES) { "Testo troppo grande" }
                out.write(buf, 0, r)
            }
            out.toString(Charsets.UTF_8.name())
        }
    }

    /**
     * Progetto automatico da condivisione ("Apri in Studio" da ZENO):
     * testo (.txt o EXTRA_TEXT) + beat audio insieme, o zip.
     * Se non c'è niente di valido non lascia un progetto vuoto orfano. Solo IO.
     */
    fun importShared(uris: List<Uri>, extraText: String?, subject: String?): StudioProject {
        val zip = uris.firstOrNull {
            displayName(it).lowercase().endsWith(".zip") ||
                (context.contentResolver.getType(it) ?: "").contains("zip")
        }
        if (zip != null) return importZip(zip)
        val p = create(subject?.takeIf { it.isNotBlank() }?.take(60) ?: "Importato")
        try {
            var found = false
            for (uri in uris) {
                val name = displayName(uri)
                val type = context.contentResolver.getType(uri) ?: ""
                when {
                    name.lowercase().endsWith(".txt") || type.startsWith("text/") -> {
                        p.lyrics = readTextUri(uri); found = true
                    }
                    isAudioName(name) || type.startsWith("audio/") -> {
                        copyUriTo(uri, beatFile(p.id)); p.beatName = name; found = true
                    }
                }
            }
            if (p.lyrics.isBlank() && !extraText.isNullOrBlank()) {
                p.lyrics = extraText.take(MAX_TEXT_BYTES); found = true
            }
            require(found) { "Nella condivisione non c'è testo né beat" }
            if (subject.isNullOrBlank()) {
                p.title = p.lyrics.lines().firstOrNull { it.isNotBlank() }
                    ?.trim()?.take(60) ?: p.title
            }
            save(p, MixSettings())
            return p
        } catch (e: Exception) {
            delete(p.id); throw e
        }
    }

    /** Zip progetto: un .txt (testo) + un audio (beat). Solo IO. */
    fun importZip(uri: Uri): StudioProject {
        val p = create("Importato")
        try {
            var foundText = false; var foundBeat = false
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("Zip non leggibile")
            ZipInputStream(input).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    val name = entry.name.substringAfterLast('/').lowercase()
                    when {
                        !entry.isDirectory && name.endsWith(".txt") && !foundText -> {
                            val out = java.io.ByteArrayOutputStream()
                            val buf = ByteArray(32 * 1024); var total = 0
                            while (true) {
                                val r = zip.read(buf); if (r < 0) break
                                total += r
                                require(total <= MAX_TEXT_BYTES) {
                                    "Testo nello zip troppo grande"
                                }
                                out.write(buf, 0, r)
                            }
                            p.lyrics = out.toString(Charsets.UTF_8.name())
                            foundText = true
                            p.title = p.lyrics.lines().firstOrNull { it.isNotBlank() }
                                ?.trim()?.take(60) ?: p.title
                        }
                        !entry.isDirectory && isAudioName(name) && !foundBeat -> {
                            val dest = beatFile(p.id)
                            var total = 0L
                            dest.outputStream().buffered().use { out ->
                                val buf = ByteArray(64 * 1024)
                                while (true) {
                                    val r = zip.read(buf); if (r < 0) break
                                    total += r
                                    require(total <= MAX_BEAT_BYTES) {
                                        "Beat nello zip troppo grande"
                                    }
                                    out.write(buf, 0, r)
                                }
                            }
                            require(total > 0) { "Beat nello zip vuoto" }
                            p.beatName = entry.name.substringAfterLast('/')
                            foundBeat = true
                        }
                        else -> {
                            val buf = ByteArray(32 * 1024)
                            while (zip.read(buf) >= 0) { }
                        }
                    }
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
            }
            require(foundText || foundBeat) { "Nello zip non c'è testo né beat" }
            save(p, MixSettings())
            return p
        } catch (e: Exception) {
            delete(p.id); throw e
        }
    }

    fun isAudioName(name: String): Boolean =
        listOf(".mp3", ".m4a", ".wav", ".ogg", ".flac", ".aac", ".bin")
            .any { name.lowercase().endsWith(it) }

    companion object {
        const val MAX_TEXT_BYTES = 2 * 1024 * 1024
        const val MAX_BEAT_BYTES = 300L * 1024 * 1024
    }
}
