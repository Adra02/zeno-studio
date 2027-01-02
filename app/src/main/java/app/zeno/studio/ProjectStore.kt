package app.zeno.studio

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.util.Properties
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Progetti locali-first: l'account collega identità e sincronizzazione senza cambiare
 * il formato proprietario né i percorsi di salvataggio già usati dalla app.
 * Import automatico da ZENO ("Apri in Zeno REC": SEND_MULTIPLE testo+beat),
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

    fun dir(id: String): File {
        requireValidId(id)
        val root = base.canonicalFile
        val folder = File(root, id).canonicalFile
        require(folder.parentFile == root) { "Percorso progetto non valido" }
        if (!folder.exists()) check(folder.mkdirs()) { "Cartella progetto non creata" }
        return folder
    }
    fun beatFile(id: String) = File(dir(id), "beat.bin")
    fun beatCacheFile(id: String) = File(dir(id), "beat.pcm")
    private fun checkedLayer(layer: Int): Int {
        require(layer in 0 until Logic.LAYERS) { "Voce non valida" }
        return layer
    }
    fun layerFile(id: String, layer: Int) = File(dir(id), "layer${checkedLayer(layer)}.wav")
    fun layerBackup(id: String, layer: Int) = File(dir(id), "layer${checkedLayer(layer)}.bak.wav")
    private fun undoMarker(id: String, layer: Int) = File(dir(id), "layer${checkedLayer(layer)}.undo")
    private fun redoBackup(id: String, layer: Int) = File(dir(id), "layer${checkedLayer(layer)}.redo.wav")
    private fun redoMarker(id: String, layer: Int) = File(dir(id), "layer${checkedLayer(layer)}.redo")
    private fun cutsFile(id: String, layer: Int) = File(dir(id), "layer${checkedLayer(layer)}.cuts")
    private fun undoCutsFile(id: String, layer: Int) = File(dir(id), "layer${checkedLayer(layer)}.undo.cuts")
    private fun redoCutsFile(id: String, layer: Int) = File(dir(id), "layer${checkedLayer(layer)}.redo.cuts")

    // Compatibilità dati: accetta anche ID legacy, purché siano un solo
    // segmento sicuro. Il controllo canonicale sotto impedisce traversal.
    private fun validId(id: String): Boolean =
        id.length in 1..80 && id != "." && id != ".." &&
            id.all { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' }

    private fun requireValidId(id: String) {
        require(validId(id)) { "Identificativo progetto non valido" }
    }

    /** Lista leggera: solo meta, il testo si carica aprendo il progetto. */
    fun list(): List<StudioProject> {
        val userId = runCatching {
            zeno.cloud.SupabaseAuth(context, "app.zeno.studio://auth-callback").currentSession()?.userId
        }.getOrNull()
        val identities = zeno.cloud.SyncIdentityStore(context)
        return base.listFiles()?.filter { it.isDirectory && it.canonicalFile.parentFile == base.canonicalFile }
            ?.filter { identities.isVisibleTo(userId, it.name) }
            ?.mapNotNull { loadMeta(it.name) }
            ?.sortedByDescending { it.updatedAt } ?: emptyList()
    }

    /**
     * Create with a caller-chosen id (cloud import uses the canonical sync
     * UUID, so re-import after identity loss finds the same folder instead
     * of creating a duplicate project every time).
     */
    fun createWithId(id: String, title: String = "Nuova traccia"): StudioProject {
        requireValidId(id)
        val existing = load(id)
        if (existing != null) return existing
        val p = StudioProject(id, title.trim().take(60).ifBlank { "Nuova traccia" })
        save(p, MixSettings())
        return p
    }

    fun create(title: String = "Nuova traccia"): StudioProject {
        var id: String
        do {
            id = "s" + System.currentTimeMillis().toString(36) +
                (0..9999).random().toString().padStart(4, '0')
        } while (File(base, id).exists())
        val p = StudioProject(id, title.trim().take(60).ifBlank { "Nuova traccia" })
        save(p, MixSettings())
        return p
    }

    /** Duplica progetto, beat, voci, testo e impostazioni senza condividere file. Solo IO. */
    fun duplicate(id: String): StudioProject {
        requireValidId(id)
        val source = File(base, id).canonicalFile
        require(source.parentFile == base.canonicalFile && source.isDirectory) {
            "Progetto non trovato"
        }
        require(File(source, "meta.properties").isFile) { "Progetto non trovato" }
        var newId: String
        do {
            newId = "s" + System.currentTimeMillis().toString(36) +
                (0..9999).random().toString().padStart(4, '0')
        } while (File(base, newId).exists())
        val destination = File(base, newId)
        try {
            source.copyRecursively(destination, overwrite = false)
            destination.listFiles()?.filter { f ->
                f.name == "beat.pcm" ||
                f.name.endsWith(".undo") || f.name.endsWith(".redo") ||
                    f.name.endsWith(".bak.wav") || f.name.endsWith(".redo.wav") ||
                    f.name.endsWith(".undo.cuts") || f.name.endsWith(".redo.cuts") ||
                    (f.name.startsWith("layer") && f.name.contains(".cp") && f.name.endsWith(".wav"))
            }?.forEach { it.delete() }
            val copy = load(newId) ?: throw IllegalStateException("Copia progetto non leggibile")
            copy.title = (copy.title.removeSuffix(" (copia)").take(52) + " (copia)")
                .take(60)
            val mix = MixSettings()
            loadMix(newId, mix)
            save(copy, mix)
            return load(newId) ?: copy
        } catch (e: Exception) {
            destination.deleteRecursively()
            throw e
        }
    }

    private fun readMeta(id: String): Properties {
        requireValidId(id)
        val meta = Properties()
        val folder = File(base.canonicalFile, id).canonicalFile
        require(folder.parentFile == base.canonicalFile) { "Percorso progetto non valido" }
        val mf = File(folder, "meta.properties")
        if (mf.isFile) runCatching { mf.inputStream().use { meta.load(it) } }
        return meta
    }

    fun loadMeta(id: String): StudioProject? {
        if (!validId(id) || id in deleted) return null
        // Cartelle-symlink o percorsi non diretti non sono progetti validi.
        val folder = runCatching { File(base, id).canonicalFile }.getOrNull() ?: return null
        if (folder.parentFile != base.canonicalFile) return null
        // Senza meta non è un progetto (cartella residua): niente fantasmi.
        if (!File(folder, "meta.properties").isFile) return null
        val meta = readMeta(id)
        return StudioProject(
            id = id,
            title = meta.getProperty("title", "Traccia"),
            beatName = meta.getProperty("beatName", ""),
            updatedAt = meta.getProperty("updatedAt", "0").toLongOrNull() ?: 0L,
            hasLyrics = File(folder, "lyrics.txt")
                .let { it.isFile && it.length() > 0 },
        )
    }

    /** Progetto completo col testo. Chiamare da IO. */
    fun load(id: String): StudioProject? {
        if (!validId(id)) return null
        val p = loadMeta(id) ?: return null
        p.lyrics = runCatching {
            File(dir(id), "lyrics.txt").readText(Charsets.UTF_8)
        }.getOrDefault("")
        return p
    }

    /** Scrittura sincrona: solo da thread IO/executor, mai dal main. */
    fun save(p: StudioProject, mix: MixSettings) {
        if (p.id in deleted) return
        mix.sanitize()
        val d = dir(p.id)
        // Il testo importato è in sola lettura in Studio: un save vuoto
        // è una gara/caricamento parziale, mai una cancellazione voluta.
        val lyricsFile = File(d, "lyrics.txt")
        val existingLyrics = runCatching {
            if (lyricsFile.isFile) lyricsFile.readText(Charsets.UTF_8) else ""
        }.getOrDefault("")
        val lyricsToWrite = Logic.lyricsToSave(p.lyrics, existingLyrics)
        val tmp = File(d, "lyrics.txt." + System.nanoTime() + ".tmp")
        try {
            tmp.writeText(lyricsToWrite, Charsets.UTF_8)
            if (!tmp.renameTo(lyricsFile)) {
                tmp.copyTo(lyricsFile, overwrite = true)
                check(lyricsFile.length() == tmp.length()) { "Testo salvato in modo incompleto" }
            }
        } finally { tmp.delete() }
        val meta = Properties()
        meta.setProperty("title", p.title)
        meta.setProperty("beatName", p.beatName)
        meta.setProperty("updatedAt", System.currentTimeMillis().toString())
        meta.setProperty("beatVol", mix.beatVol.toString())
        for (i in 0 until Logic.LAYERS) {
            meta.setProperty("layerVol$i", mix.layerVol[i].toString())
            meta.setProperty("layerPan$i", mix.layerPan[i].toString())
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
        meta.setProperty("recordOffsetMs", mix.recordOffsetMs.toString())
        meta.setProperty("loopStartFrame", mix.loopStartFrame.toString())
        meta.setProperty("loopEndFrame", mix.loopEndFrame.toString())
        meta.setProperty("loopEnabled", mix.loopEnabled.toString())
        meta.setProperty("beatBpm", mix.beatBpm.toString())
        meta.setProperty("beatKey", mix.beatKey)
        meta.setProperty("exportName", mix.exportName)
        val metaFile = File(d, "meta.properties")
        val mtmp = File(d, "meta.properties." + System.nanoTime() + ".tmp")
        try {
            mtmp.outputStream().use { meta.store(it, "studio") }
            if (!mtmp.renameTo(metaFile)) {
                mtmp.copyTo(metaFile, overwrite = true)
                check(metaFile.length() == mtmp.length()) { "Impostazioni salvate in modo incompleto" }
            }
        } finally { mtmp.delete() }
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


    /** Wait for autosaves already queued before a sync snapshot is captured. Call only off the main thread. */
    fun flushPendingWrites(timeoutMs: Long = 20_000L): Boolean {
        val done = java.util.concurrent.CountDownLatch(2)
        return try {
            saveExecutor.execute { done.countDown() }
            checkpointExecutor.execute { done.countDown() }
            done.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: Exception) { false }
    }

    /** Cloud reconciliation is authoritative, including an intentionally empty lyric document. */
    fun applySyncedLyrics(id: String, text: String) {
        requireValidId(id)
        check(id !in deleted) { "Progetto eliminato" }
        val target = File(dir(id), "lyrics.txt")
        val temp = File(target.parentFile, "lyrics-sync-${System.nanoTime()}.tmp")
        try {
            temp.writeText(text, Charsets.UTF_8)
            java.io.FileOutputStream(temp, true).use { it.fd.sync() }
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                check(target.length() == temp.length()) { "Testo sincronizzato in modo incompleto" }
            }
        } finally { temp.delete() }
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
            into.layerPan[i] = f("layerPan$i", into.layerPan[i])
                .coerceIn(-1f, 1f)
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
        into.recordOffsetMs = meta.getProperty("recordOffsetMs")?.toIntOrNull() ?: 0
        into.voiceCount = meta.getProperty("voiceCount")?.toIntOrNull()
            ?: if ((2 until Logic.LAYERS).any { layerFile(id, it).isFile &&
                    layerFile(id, it).length() > 44 }) {
                (2 until Logic.LAYERS).last { layerFile(id, it).isFile &&
                    layerFile(id, it).length() > 44 } + 1
            } else Logic.DEFAULT_VOICES
        into.loopStartFrame = meta.getProperty("loopStartFrame")?.toLongOrNull() ?: -1L
        into.loopEndFrame = meta.getProperty("loopEndFrame")?.toLongOrNull() ?: -1L
        into.loopEnabled = meta.getProperty("loopEnabled")?.toBooleanStrictOrNull() ?: false
        into.beatBpm = meta.getProperty("beatBpm")?.toIntOrNull() ?: 0
        into.beatKey = meta.getProperty("beatKey", "")
        into.exportName = meta.getProperty("exportName", "")
        into.sanitize()
    }

    /** Eliminazione accodata dopo gli autosave pendenti, con tombstone. */
    fun delete(id: String, onDone: (() -> Unit)? = null) {
        if (!validId(id)) { onDone?.invoke(); return }
        deleted += id
        saveExecutor.execute {
            runCatching {
                val root = base.canonicalFile
                val target = File(root, id).canonicalFile
                if (target.parentFile == root) {
                    val archived = moveToTrashArchive(id)
                    check(archived) { "Cestino: copia di sicurezza non verificata" }
                }
            }
            runCatching {
                val userId = zeno.cloud.SupabaseAuth(context, "app.zeno.studio://auth-callback").currentSession()?.userId
                if (userId != null) zeno.cloud.SyncIdentityStore(context).markDeleted(userId, id)
            }
            onDone?.invoke()
        }
    }

    data class TrashItem(val file: File, val title: String, val deletedAt: Long)

    private fun trashDir(): File =
        File(context.noBackupFilesDir, "zeno-trash").apply { mkdirs() }

    /** Crea prima una copia verificata; originale cancellato solo dopo successo. */
    private fun moveToTrashArchive(id: String): Boolean {
        val source = dir(id)
        val archive = File(trashDir(), "$id-${System.currentTimeMillis()}.zeno-trash.zip")
        val ok = runCatching {
            java.util.zip.ZipOutputStream(java.io.FileOutputStream(archive)).use { zip ->
                source.listFiles()?.forEach { file ->
                    if (!file.isFile) return@forEach
                    val entry = java.util.zip.ZipEntry(file.name)
                    zip.putNextEntry(entry)
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
            archive.length() > 44
        }.getOrDefault(false)
        if (!ok) { archive.delete(); return false }
        val root = base.canonicalFile
        val target = File(root, id).canonicalFile
        if (target.parentFile != root) { archive.delete(); return false }
        if (!target.deleteRecursively()) { archive.delete(); return false }
        return true
    }

    fun listTrash(): List<TrashItem> =
        trashDir().listFiles()?.filter { it.isFile && it.name.endsWith(".zeno-trash.zip") }
            ?.mapNotNull { file ->
                val id = file.name.substringBeforeLast('-')
                val deletedAt = file.name.substringAfterLast('-').substringBefore(".zeno-trash.zip").toLongOrNull()
                    ?: file.lastModified()
                val title = runCatching {
                    java.util.zip.ZipInputStream(file.inputStream()).use { zip ->
                        var entry = zip.nextEntry
                        while (entry != null) {
                            if (entry.name == "meta.properties") {
                                val props = Properties()
                                props.load(zip)
                                return@use props.getProperty("title", "Progetto eliminato")
                            }
                            zip.closeEntry(); entry = zip.nextEntry
                        }
                        "Progetto eliminato"
                    }
                }.getOrDefault("Progetto eliminato")
                TrashItem(file, title, deletedAt)
            }?.sortedByDescending { it.deletedAt }.orEmpty()

    fun restoreFromTrash(item: TrashItem): StudioProject {
        val target = create()
        val ok = runCatching {
            java.util.zip.ZipInputStream(item.file.inputStream()).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    val name = entry.name.replace('\\', '/')
                    val isProjectFile = name == "meta.properties" ||
                        name == "lyrics.txt" ||
                        name == "beat.bin" ||
                        name.matches(Regex("layer[0-7]\\.(wav|cuts)"))
                    if (!entry.isDirectory && name.isNotBlank() && '/' !in name &&
                        name != "." && name != ".." && isProjectFile) {
                        val dest = File(dir(target.id), name)
                        dest.outputStream().use { zip.copyTo(it) }
                    }
                    zip.closeEntry(); entry = zip.nextEntry
                }
            }
            load(target.id) != null
        }.getOrDefault(false)
        if (!ok) { delete(target.id); throw IllegalStateException("Cestino non leggibile") }
        val restored = load(target.id)!!
        deleted.remove(target.id)
        item.file.delete()
        return restored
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
        if (samples.isEmpty() || id in deleted || !validId(id) ||
            layer !in 0 until Logic.LAYERS) return
        checkpointExecutor.execute {
            if (id in deleted) return@execute
            runCatching {
                val dest = File(dir(id), "layer$layer.cp$start.wav")
                Wav.writeMono(dest, samples)
                checkpointFiles(id, layer)
                    .filter { it.name != dest.name }.forEach { it.delete() }
            }
        }
    }

    fun clearCheckpointAsync(id: String, layer: Int) {
        if (!validId(id) || layer !in 0 until Logic.LAYERS || id in deleted) return
        checkpointExecutor.execute {
            if (id in deleted) return@execute
            runCatching { checkpointFiles(id, layer).forEach { it.delete() } }
        }
    }

    /** Checkpoint da recuperare (start, campioni) o null. Solo IO. */
    fun readCheckpoint(id: String, layer: Int): Pair<Long, ShortArray>? {
        if (!validId(id) || layer !in 0 until Logic.LAYERS) return null
        val file = checkpointFiles(id, layer)
            .maxByOrNull { it.lastModified() } ?: return null
        val start = file.name.removePrefix("layer$layer.cp")
            .removeSuffix(".wav").toLongOrNull() ?: return null
        val samples = runCatching { Wav.readMono(file) }
            .getOrDefault(ShortArray(0))
        return if (samples.isEmpty()) null else start to samples
    }

    fun clearCheckpoint(id: String, layer: Int) {
        if (!validId(id) || layer !in 0 until Logic.LAYERS) return
        runCatching { checkpointFiles(id, layer).forEach { it.delete() } }
    }

    /** Confini di clip creati dall'utente, separati dai campioni audio. */
    fun readCuts(id: String, layer: Int): List<Long> {
        checkLayer(layer)
        val file = cutsFile(id, layer)
        if (!file.isFile || file.length() > 64 * 1024) return emptyList()
        return runCatching {
            file.readLines().asSequence().mapNotNull { it.trim().toLongOrNull() }
                .filter { it > 0L }.distinct().sorted().take(2000).toList()
        }.getOrDefault(emptyList())
    }

    private fun writeCutFile(file: File, cuts: List<Long>) {
        if (cuts.isEmpty()) {
            check(!file.exists() || file.delete()) { "Metadati clip non eliminati" }
            return
        }
        val parent = file.parentFile ?: throw IllegalStateException("Cartella clip non valida")
        check(parent.isDirectory || parent.mkdirs()) { "Cartella clip non creata" }
        val tmp = File(parent, file.name + "." + System.nanoTime() + ".tmp")
        val bytes = cuts.joinToString("\n").toByteArray(Charsets.US_ASCII)
        try {
            java.io.FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                check(file.length() == bytes.size.toLong()) {
                    "Metadati clip salvati in modo incompleto"
                }
            }
        } finally { tmp.delete() }
    }

    fun writeCuts(id: String, layer: Int, cuts: List<Long>) {
        checkLayer(layer)
        val safe = cuts.asSequence().filter { it > 0L }.distinct().sorted()
            .take(2000).toList()
        writeCutFile(cutsFile(id, layer), safe)
    }

    private fun saveCutHistory(file: File, cuts: List<Long>) {
        writeCutFile(file, cuts.asSequence().filter { it > 0L }.distinct()
            .sorted().take(2000).toList())
    }

    private fun readCutHistory(file: File): List<Long> = runCatching {
        if (!file.isFile || file.length() > 64 * 1024) emptyList()
        else file.readLines().mapNotNull { it.trim().toLongOrNull() }
            .filter { it > 0L }.distinct().sorted().take(2000)
    }.getOrDefault(emptyList())

    // --- Undo/redo a un livello: backup atomico prima di ogni modifica. ---
    fun hasUndo(id: String, layer: Int): Boolean = undoMarker(id, layer).isFile
    fun hasRedo(id: String, layer: Int): Boolean = redoMarker(id, layer).isFile

    private fun checkLayer(layer: Int) {
        require(layer in 0 until Logic.LAYERS) { "Voce non valida" }
    }

    private fun writeHistoryState(backup: File, marker: File, samples: ShortArray?) {
        if (samples != null && samples.isNotEmpty()) {
            Wav.writeMono(backup, samples)
            marker.writeText("file")
        } else {
            backup.delete()
            marker.writeText("empty")
        }
    }

    /** Da chiamare su IO prima di sovrascrivere/eliminare un layer. */
    fun stashUndo(id: String, layer: Int, previous: ShortArray?) {
        checkLayer(layer)
        writeHistoryState(layerBackup(id, layer), undoMarker(id, layer), previous)
        saveCutHistory(undoCutsFile(id, layer), readCuts(id, layer))
        // Una nuova modifica invalida la diramazione redo precedente.
        redoBackup(id, layer).delete()
        redoMarker(id, layer).delete()
        redoCutsFile(id, layer).delete()
    }

    /** Ripristina il layer com'era prima dell'ultima modifica e prepara Redo. */
    fun applyUndo(id: String, layer: Int): ShortArray? {
        checkLayer(layer)
        val marker = undoMarker(id, layer)
        val kind = runCatching { marker.readText().trim() }.getOrDefault("")
        if (kind !in setOf("file", "empty")) {
            return runCatching { Wav.readMono(layerFile(id, layer)) }
                .getOrDefault(ShortArray(0)).takeIf { it.isNotEmpty() }
        }
        val restored = if (kind == "file")
            runCatching { Wav.readMono(layerBackup(id, layer)) }
                .getOrDefault(ShortArray(0)).takeIf { it.isNotEmpty() }
        else null
        if (kind == "file" && restored == null) {
            throw IllegalStateException("Backup Undo non leggibile: take attuale intatto")
        }
        val current = runCatching { Wav.readMono(layerFile(id, layer)) }
            .getOrDefault(ShortArray(0)).takeIf { it.isNotEmpty() }
        writeHistoryState(redoBackup(id, layer), redoMarker(id, layer), current)
        saveCutHistory(redoCutsFile(id, layer), readCuts(id, layer))
        writeCuts(id, layer, readCutHistory(undoCutsFile(id, layer)))
        if (restored == null) {
            layerFile(id, layer).delete()
        } else {
            Wav.writeMono(layerFile(id, layer), restored)
        }
        marker.delete(); layerBackup(id, layer).delete()
        undoCutsFile(id, layer).delete()
        return restored
    }

    /** Ripristina l'ultimo stato annullato e prepara nuovamente Undo. */
    fun applyRedo(id: String, layer: Int): ShortArray? {
        checkLayer(layer)
        val marker = redoMarker(id, layer)
        val kind = runCatching { marker.readText().trim() }.getOrDefault("")
        if (kind !in setOf("file", "empty")) {
            return runCatching { Wav.readMono(layerFile(id, layer)) }
                .getOrDefault(ShortArray(0)).takeIf { it.isNotEmpty() }
        }
        val restored = if (kind == "file")
            runCatching { Wav.readMono(redoBackup(id, layer)) }
                .getOrDefault(ShortArray(0)).takeIf { it.isNotEmpty() }
        else null
        if (kind == "file" && restored == null) {
            throw IllegalStateException("Backup Redo non leggibile: take attuale intatto")
        }
        val current = runCatching { Wav.readMono(layerFile(id, layer)) }
            .getOrDefault(ShortArray(0)).takeIf { it.isNotEmpty() }
        writeHistoryState(layerBackup(id, layer), undoMarker(id, layer), current)
        saveCutHistory(undoCutsFile(id, layer), readCuts(id, layer))
        writeCuts(id, layer, readCutHistory(redoCutsFile(id, layer)))
        if (restored == null) {
            layerFile(id, layer).delete()
        } else {
            Wav.writeMono(layerFile(id, layer), restored)
        }
        marker.delete(); redoBackup(id, layer).delete()
        redoCutsFile(id, layer).delete()
        return restored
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
        var committed = false
        try {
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
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                check(dest.length() == total) { "Copia file incompleta" }
                tmp.delete()
            }
            committed = true
            return total
        } catch (e: java.io.IOException) {
            throw IllegalStateException(friendlyIo(e), e)
        } finally {
            if (!committed) tmp.delete()
        }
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
     * Backup completo progetto in un ZIP scelto da utente:
     * testo, beat, voci, tagli e impostazioni. Niente cache PCM,
     * checkpoint o undo/redo: il backup resta pulito e ripristinabile.
     */
    fun writeBackup(id: String, out: java.io.OutputStream) {
        requireValidId(id)
        val folder = dir(id)
        require(File(folder, "meta.properties").isFile) { "Progetto non trovato" }
        val names = folder.listFiles().orEmpty()
            .filter { it.isFile && isBackupFile(it.name) }
            .sortedBy { it.name }
        ZipOutputStream(out.buffered()).use { zip ->
            zip.putNextEntry(ZipEntry(BACKUP_MARKER))
            zip.write("Zeno REC backup v1\n".toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            for (file in names) {
                zip.putNextEntry(ZipEntry("project/" + file.name))
                file.inputStream().buffered().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }

    private fun isBackupFile(name: String): Boolean =
        name == "meta.properties" || name == "lyrics.txt" ||
            name == "beat.bin" ||
            Regex("layer[0-7]\\.(wav|cuts)").matches(name)

    private fun isBackupZip(uri: Uri): Boolean {
        val input = context.contentResolver.openInputStream(uri) ?: return false
        return runCatching {
            ZipInputStream(input).use { zip ->
                var entry = zip.nextEntry
                var count = 0
                while (entry != null && ++count <= 100) {
                    if (entry.name == BACKUP_MARKER || entry.name == BACKUP_MARKER_LEGACY) return@use true
                    entry = zip.nextEntry
                }
                false
            }
        }.getOrDefault(false)
    }

    /** Ripristina un backup come progetto nuovo, senza toccare gli altri. */
    fun restoreBackup(uri: Uri): StudioProject {
        val p = create("Backup")
        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("Backup non leggibile")
            var marker = false
            var entries = 0
            var total = 0L
            ZipInputStream(input).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    require(++entries <= 100) { "Backup con troppi file" }
                    val name = entry.name.removePrefix("project/")
                    when {
                        entry.name == BACKUP_MARKER || entry.name == BACKUP_MARKER_LEGACY -> marker = true
                        !entry.isDirectory && isBackupFile(name) -> {
                            val dest = File(dir(p.id), name)
                            dest.outputStream().buffered().use { out ->
                                val buf = ByteArray(64 * 1024)
                                while (true) {
                                    val r = zip.read(buf); if (r < 0) break
                                    total += r
                                    require(total <= MAX_BACKUP_BYTES) {
                                        "Backup troppo grande"
                                    }
                                    out.write(buf, 0, r)
                                }
                            }
                        }
                        else -> {
                            val buf = ByteArray(32 * 1024)
                            while (true) {
                                val r = zip.read(buf); if (r < 0) break
                                total += r
                                require(total <= MAX_BACKUP_BYTES) {
                                    "Backup troppo grande"
                                }
                            }
                        }
                    }
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
            }
            require(marker) { "Questo ZIP non è un backup Zeno REC" }
            val restored = load(p.id)
                ?: throw IllegalStateException("Backup senza progetto valido")
            val mix = MixSettings(); loadMix(p.id, mix)
            save(restored, mix)
            return load(p.id) ?: restored
        } catch (e: Exception) {
            delete(p.id); throw e
        }
    }

    /**
     * Progetto automatico da condivisione ("Apri in Zeno REC" da ZENO):
     * testo (.txt o EXTRA_TEXT) + beat audio insieme, o zip.
     * Se non c'è niente di valido non lascia un progetto vuoto orfano. Solo IO.
     */
    fun importShared(uris: List<Uri>, extraText: String?, subject: String?): StudioProject {
        val zip = uris.firstOrNull {
            displayName(it).lowercase().endsWith(".zip") ||
                (runCatching { context.contentResolver.getType(it) }.getOrNull() ?: "")
                    .contains("zip")
        }
        if (zip != null) return importZip(zip, extraText, subject)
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
                "Il testo da ZENO non è arrivato: riprova con Apri in Zeno REC"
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
    fun importZip(uri: Uri, extraText: String? = null,
                  subject: String? = null): StudioProject {
        if (isBackupZip(uri)) return restoreBackup(uri)
        if (!extraText.isNullOrBlank()) {
            
        }
        val p = create(subject?.takeIf { it.isNotBlank() }?.take(60) ?: "Importato")
        try {
            var foundText = !extraText.isNullOrBlank()
            var foundBeat = false
            var textSeen = foundText
            var zipTextFound = false
            if (foundText) p.lyrics = extraText.orEmpty().take(MAX_TEXT_BYTES)
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("Zip non leggibile")
            ZipInputStream(input).use { zip ->
                var entry = zip.nextEntry
                var entries = 0; var skippedBytes = 0L
                // Scorriamo tutte le entry fino ai limiti dichiarati: un
                // EXTRA_TEXT può essere più corto del .txt nello ZIP e
                // l'ordine delle entry non deve far perdere la copia piena.
                while (entry != null) {
                    require(++entries <= 100) { "Zip con troppi file" }
                    val name = entry.name.substringAfterLast('/').lowercase()
                    when {
                        !entry.isDirectory && name.endsWith(".txt") && !zipTextFound -> {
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
                                zipTextFound = true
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
                "Nello zip il file testo è vuoto: riprova con Apri in Zeno REC"
            }
            if (p.lyrics.isNotBlank() && subject.isNullOrBlank()) {
                p.title = Logic.deriveTitle(p.lyrics) ?: p.title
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
        const val MAX_BACKUP_BYTES = 700L * 1024 * 1024
        const val BACKUP_MARKER = "zeno-rec-backup.txt"
        // Backup creati prima del cambio nome: restano ripristinabili.
        const val BACKUP_MARKER_LEGACY = "zeno-baby-studio-backup.txt"
    }
}
