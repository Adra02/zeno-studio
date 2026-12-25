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
    var hasLyrics: Boolean = false,
)

class ProjectStore(context: Context) {
    private val context: Context = context.applicationContext
    private val base = File(context.filesDir, "projects").apply { mkdirs() }
    // Progetti eliminati: un autosave in coda non deve resuscitarli.
    private val deleted = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val saveExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "studio-save").apply { isDaemon = true }
    }

    fun dir(id: String) = File(base, id).apply { mkdirs() }
    fun beatFile(id: String) = File(dir(id), "beat.bin")
    fun beatCacheFile(id: String) = File(dir(id), "beat.pcm")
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
        if (id in deleted) return null
        // Senza meta non è un progetto (cartella residua): niente fantasmi.
        if (!File(File(base, id), "meta.properties").isFile) return null
        val meta = readMeta(id)
        return StudioProject(
            id = id,
            title = meta.getProperty("title", "Traccia"),
            beatName = meta.getProperty("beatName", ""),
            updatedAt = meta.getProperty("updatedAt", "0").toLongOrNull() ?: 0L,
            hasLyrics = File(File(base, id), "lyrics.txt")
                .let { it.isFile && it.length() > 0 },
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
        if (p.id in deleted) return
        mix.sanitize()
        val d = dir(p.id)
        // Mai azzerare il testo su disco con un salvataggio vuoto:
        // la lista progetti e' leggera (lyrics="") e un autosave in
        // gara con il caricamento non deve cancellare il testo vero.
        val existing = runCatching {
            File(d, "lyrics.txt").readText(Charsets.UTF_8)
        }.getOrDefault("")
        val toWrite = Logic.lyricsToSave(p.lyrics, existing)
        val tmp = File(d, "lyrics.txt." + System.nanoTime() + ".tmp")
        tmp.writeText(toWrite, Charsets.UTF_8)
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
            meta.setProperty("layerLock$i", mix.layerLock[i].toString())
            meta.setProperty("layerSolo$i", mix.layerSolo[i].toString())
        }
        meta.setProperty("beatMute", mix.beatMute.toString())
        meta.setProperty("monitorOn", mix.monitorOn.toString())
        meta.setProperty("monitorVol", mix.monitorVol.toString())
        meta.setProperty("countIn", mix.countIn.toString())
        meta.setProperty("selectedLayer", mix.selectedLayer.toString())
        meta.setProperty("voiceCount", mix.voiceCount.toString())
        val mtmp = File(d, "meta.properties." + System.nanoTime() + ".tmp")
        mtmp.outputStream().use { meta.store(it, "studio") }
        if (!mtmp.renameTo(File(d, "meta.properties"))) {
            mtmp.copyTo(File(d, "meta.properties"), overwrite = true); mtmp.delete()
        }
    }

    /** Autosave: accodato, il main thread non aspetta mai. */
    fun saveAsync(p: StudioProject, mix: MixSettings,
                  onDone: ((Boolean, String?) -> Unit)? = null) {
        val snapshot = StudioProject(p.id, p.title, p.lyrics, p.beatName)
        val mixCopy = MixSettings().apply { copyFrom(mix) }
        saveExecutor.execute {
            val result = runCatching { save(snapshot, mixCopy) }
            onDone?.invoke(result.isSuccess,
                result.exceptionOrNull()?.let { friendlyIo(it) })
        }
    }

    /** Spazio libero vero sul telefono, per errori chiari prima di partire. */
    fun freeBytes(): Long = runCatching {
        android.os.StatFs(context.filesDir.absolutePath).availableBytes
    }.getOrDefault(Long.MAX_VALUE)

    fun friendlyIo(e: Throwable): String =
        if ((e.message ?: "").contains("No space", ignoreCase = true))
            "Memoria del telefono piena: libera spazio e riprova"
        else e.message ?: "errore di salvataggio" 

    fun loadMix(id: String, into: MixSettings) {
        into.copyFrom(MixSettings()) // default puliti: niente mix del progetto prima
        val meta = readMeta(id)
        fun f(k: String, cur: Float) = meta.getProperty(k)?.toFloatOrNull() ?: cur
        into.beatVol = f("beatVol", into.beatVol)
        for (i in 0 until Logic.LAYERS) {
            into.layerVol[i] = f("layerVol$i", into.layerVol[i])
            into.layerMute[i] = meta.getProperty("layerMute$i")
                ?.toBooleanStrictOrNull() ?: into.layerMute[i]
            into.layerLock[i] = meta.getProperty("layerLock$i")
                ?.toBooleanStrictOrNull() ?: into.layerLock[i]
            into.layerSolo[i] = meta.getProperty("layerSolo$i")
                ?.toBooleanStrictOrNull() ?: into.layerSolo[i]
        }
        into.beatMute = meta.getProperty("beatMute")?.toBooleanStrictOrNull()
            ?: into.beatMute
        into.monitorOn = meta.getProperty("monitorOn")?.toBooleanStrictOrNull()
            ?: into.monitorOn
        into.monitorVol = f("monitorVol", into.monitorVol)
        into.countIn = meta.getProperty("countIn")?.toBooleanStrictOrNull() ?: into.countIn
        into.selectedLayer = meta.getProperty("selectedLayer")?.toIntOrNull()
            ?.coerceIn(0, Logic.LAYERS - 1) ?: into.selectedLayer
        into.voiceCount = meta.getProperty("voiceCount")?.toIntOrNull()
            ?: if ((2 until Logic.LAYERS).any { layerFile(id, it).isFile &&
                    layerFile(id, it).length() > 44 }) {
                (2 until Logic.LAYERS).last { layerFile(id, it).isFile &&
                    layerFile(id, it).length() > 44 } + 1
            } else Logic.DEFAULT_VOICES
        into.sanitize()
    }

    /** Eliminazione accodata dopo gli autosave pendenti, con tombstone. */
    fun delete(id: String, onDone: (() -> Unit)? = null) {
        deleted += id
        saveExecutor.execute {
            runCatching { File(base, id).deleteRecursively() }
            onDone?.invoke()
        }
    }

    // --- Checkpoint take: se l'app muore registrando (chiamata, batteria,
    // crash) il pezzo catturato fin qui si recupera alla riapertura. ---
    private val checkpointExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "studio-checkpoint").apply { isDaemon = true }
    }
    private fun checkpointFiles(id: String, layer: Int): List<File> =
        dir(id).listFiles { f ->
            f.name.startsWith("layer$layer.cp") && f.name.endsWith(".wav")
        }?.toList() ?: emptyList()

    /** Scrittura checkpoint in coda seriale: clear dopo write, mai prima. */
    fun checkpointAsync(id: String, layer: Int, start: Long,
                        samples: ShortArray) {
        if (samples.isEmpty() || id in deleted) return
        checkpointExecutor.execute {
            runCatching {
                val dest = File(dir(id), "layer$layer.cp$start.wav")
                Wav.writeMono(dest, samples)
                checkpointFiles(id, layer)
                    .filter { it.name != dest.name }.forEach { it.delete() }
            }
        }
    }

    fun clearCheckpointAsync(id: String, layer: Int) {
        checkpointExecutor.execute {
            runCatching { checkpointFiles(id, layer).forEach { it.delete() } }
        }
    }

    /** Checkpoint da recuperare (start, campioni) o null. Solo IO. */
    fun readCheckpoint(id: String, layer: Int): Pair<Long, ShortArray>? {
        val file = checkpointFiles(id, layer)
            .maxByOrNull { it.lastModified() } ?: return null
        val start = file.name.removePrefix("layer$layer.cp")
            .removeSuffix(".wav").toLongOrNull() ?: return null
        val samples = runCatching { Wav.readMono(file) }
            .getOrDefault(ShortArray(0))
        return if (samples.isEmpty()) null else start to samples
    }

    fun clearCheckpoint(id: String, layer: Int) {
        runCatching { checkpointFiles(id, layer).forEach { it.delete() } }
    }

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
        return when (kind) {
            "file" -> {
                val restored = runCatching { Wav.readMono(layerBackup(id, layer)) }
                    .getOrDefault(ShortArray(0))
                if (restored.isEmpty()) {
                    // Backup mancante/rovinato: mai cancellare il take attuale.
                    marker.delete()
                    runCatching { Wav.readMono(layerFile(id, layer)) }
                        .getOrDefault(ShortArray(0)).takeIf { it.isNotEmpty() }
                } else {
                    marker.delete(); layerBackup(id, layer).delete()
                    Wav.writeMono(layerFile(id, layer), restored); restored
                }
            }
            "empty" -> { marker.delete(); layerFile(id, layer).delete(); null }
            // Marker corrotto/sconosciuto: non toccare niente.
            else -> runCatching { Wav.readMono(layerFile(id, layer)) }
                .getOrDefault(ShortArray(0)).takeIf { it.isNotEmpty() }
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
        require(freeBytes() > 16L * 1024 * 1024) {
            "Memoria del telefono piena: libera spazio e riprova"
        }
        dest.parentFile?.mkdirs()
        val tmp = File(dest.parentFile, dest.name + "." + System.nanoTime() + ".tmp")
        var total = 0L
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("File non leggibile")
        try {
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
        } catch (e: java.io.IOException) {
            tmp.delete(); throw IllegalStateException(friendlyIo(e))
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
            Logic.decodeTextBytes(out.toByteArray())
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
                (runCatching { context.contentResolver.getType(it) }.getOrNull() ?: "")
                    .contains("zip")
        }
        if (zip != null) return importZip(zip)
        val p = create(subject?.takeIf { it.isNotBlank() }?.take(60) ?: "Importato")
        try {
            var found = false
            var beatFound = false
            // Testo dichiarato da ZENO (EXTRA_TEXT o un file testo):
            // se alla fine non c'e', l'import deve FALLIRE a voce alta,
            // mai aprire un progetto col beat e il placeholder vuoto.
            var textExpected = !extraText.isNullOrBlank()
            // EXTRA_TEXT di ZENO e' il testo vero: mai farlo sparire
            // dietro un file vuoto/illeggibile o una classificazione URI.
            if (!extraText.isNullOrBlank()) {
                p.lyrics = extraText.take(MAX_TEXT_BYTES); found = true
            }
            for (uri in uris) {
                val name = displayName(uri)
                val pathName = uri.lastPathSegment?.substringAfterLast('/').orEmpty()
                val type = runCatching { context.contentResolver.getType(uri) }
                    .getOrNull() ?: ""
                when (Logic.classifyImport(name, pathName, type)) {
                    Logic.ImportKind.TEXT -> {
                        textExpected = true
                        // Due tentativi: un provider lento/occupato non
                        // deve far sparire il testo in silenzio.
                        val fromFile = runCatching { readTextUri(uri) }
                            .recoverCatching { readTextUri(uri) }
                            .getOrDefault("")
                        // Vince la copia piu' completa (file o EXTRA_TEXT).
                        p.lyrics = Logic.mergeLyrics(p.lyrics, fromFile)
                        if (p.lyrics.isNotBlank()) found = true
                    }
                    Logic.ImportKind.AUDIO -> {
                        // Il primo beat vince: un secondo audio condiviso
                        // per sbaglio non deve sostituire il beat vero.
                        if (!beatFound) {
                            copyUriTo(uri, beatFile(p.id))
                            p.beatName = name; found = true; beatFound = true
                        }
                    }
                    Logic.ImportKind.UNKNOWN -> {
                        // URI sconosciuto da ZENO (niente estensione/MIME):
                        // se e' testo vero si unisce al testo, altrimenti
                        // e' il beat. Mai scartarlo in silenzio solo
                        // perche' EXTRA_TEXT e' gia' arrivato.
                        val fromFile = runCatching { readTextUri(uri) }
                            .getOrDefault("")
                        if (Logic.looksLikeText(fromFile)) {
                            p.lyrics = Logic.mergeLyrics(p.lyrics, fromFile)
                            textExpected = true; found = true
                        } else if (!beatFound) {
                            copyUriTo(uri, beatFile(p.id))
                            p.beatName = name; found = true; beatFound = true
                        }
                    }
                }
            }
            require(found) { "Nella condivisione non c'è testo né beat" }
            require(!textExpected || p.lyrics.isNotBlank()) {
                "Il testo da ZENO non è arrivato: riprova con Apri in Studio"
            }
            if (subject.isNullOrBlank()) {
                p.title = Logic.deriveTitle(p.lyrics) ?: p.title
            }
            // Stesso progetto scelto di nuovo da ZENO: aggiorna quello
            // esistente (testo compreso, voci registrate intatte),
            // niente doppione col solo beat da aprire per sbaglio.
            val existing = list().firstOrNull { other ->
                other.id != p.id && other.beatName.isNotBlank() &&
                    other.beatName == p.beatName &&
                    (other.title == p.title ||
                        load(other.id)?.lyrics.isNullOrBlank())
            }
            if (existing != null) {
                val full = load(existing.id) ?: existing
                full.lyrics = Logic.mergeLyrics(full.lyrics, p.lyrics)
                if (p.title.isNotBlank()) full.title = p.title
                full.beatName = p.beatName
                val newBeat = beatFile(p.id)
                if (newBeat.isFile && newBeat.length() > 0) {
                    newBeat.copyTo(beatFile(full.id), overwrite = true)
                    beatCacheFile(full.id).delete()
                }
                val mix = MixSettings(); loadMix(full.id, mix)
                save(full, mix)
                delete(p.id)
                if (full.lyrics.isNotBlank()) {
                    val check = load(full.id)
                    require(check != null &&
                        check.lyrics.length >= full.lyrics.length) {
                        "Testo importato ma non salvato"
                    }
                }
                return full
            }
            save(p, MixSettings())
            if (p.lyrics.isNotBlank()) {
                val check = load(p.id)
                require(check != null && check.lyrics == p.lyrics) {
                    "Testo importato ma non salvato"
                }
            }
            return p
        } catch (e: Exception) {
            delete(p.id); throw e
        }
    }

    /** Zip progetto: un .txt (testo) + un audio (beat). Solo IO. */
    fun importZip(uri: Uri): StudioProject {
        val p = create("Importato")
        try {
            var foundText = false; var foundBeat = false; var textSeen = false
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("Zip non leggibile")
            ZipInputStream(input).use { zip ->
                var entry = zip.nextEntry
                var entries = 0; var skippedBytes = 0L
                while (entry != null && !(foundText && foundBeat)) {
                    require(++entries <= 100) { "Zip con troppi file" }
                    val name = entry.name.substringAfterLast('/').lowercase()
                    when {
                        !entry.isDirectory && name.endsWith(".txt") && !foundText -> {
                            textSeen = true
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
                            val fromZip = Logic.decodeTextBytes(out.toByteArray())
                            // Un .txt vuoto non chiude la ricerca: un
                            // secondo .txt con il testo vero deve vincere.
                            if (fromZip.isNotBlank()) {
                                p.lyrics = Logic.mergeLyrics(p.lyrics, fromZip)
                                foundText = true
                                p.title = Logic.deriveTitle(p.lyrics) ?: p.title
                            }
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
                            // Tetto anti zip-bomb anche sulle entry ignorate.
                            val buf = ByteArray(32 * 1024)
                            while (true) {
                                val r = zip.read(buf); if (r < 0) break
                                skippedBytes += r
                                require(skippedBytes <= 50L * 1024 * 1024) {
                                    "Zip troppo grande"
                                }
                            }
                        }
                    }
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
            }
            require(foundText || foundBeat) { "Nello zip non c'è testo né beat" }
            require(!textSeen || foundText) {
                "Nello zip il file testo è vuoto: riprova con Apri in Studio"
            }
            save(p, MixSettings())
            return p
        } catch (e: Exception) {
            delete(p.id); throw e
        }
    }

    fun isAudioName(name: String): Boolean =
        Logic.classifyImport(name, name, "") == Logic.ImportKind.AUDIO

    companion object {
        const val MAX_TEXT_BYTES = 512 * 1024
        const val MAX_BEAT_BYTES = 300L * 1024 * 1024
    }
}
