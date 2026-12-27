package app.zeno.studio.cloud

import android.content.Context
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.ByteArrayOutputStream
import java.util.Properties
import java.util.UUID
import java.util.zip.ZipInputStream
import zeno.cloud.*
import app.zeno.studio.ProjectStore
import app.zeno.studio.StudioProject
import app.zeno.studio.MixSettings

/** Bridges the complete Zeno REC project folder (beat, vocal lanes, cuts, mix, lyrics) to account sync. */
class RecProjectSyncPort(context: Context, private val store: ProjectStore) : ProjectSyncPort {
    override val hasIndependentSnapshot: Boolean = true
    private val app = context.applicationContext
    private val identities = SyncIdentityStore(app)
    private val staging = File(app.cacheDir, "zeno-sync-rec").apply { mkdirs() }
    private val cache = mutableMapOf<String, SyncProject>()
    private var cacheUser = ""
    private var cacheReady = false

    override fun listForSync(userId: String): List<SyncProject> {
        check(store.flushPendingWrites()) { "Salvataggi REC ancora in corso: riprova la sincronizzazione." }
        val projects = store.list()
        // Staging ZIPs from the previous run are copies of the voice lanes:
        // delete them instead of accumulating one full copy per sync.
        cache.values.forEach { runCatching { it.snapshotFile.delete() } }
        staging.listFiles()?.filter { it.name.startsWith("snapshot-") && it.name.endsWith(".zip") }
            ?.forEach { runCatching { it.delete() } }
        cache.clear(); cacheUser = userId; cacheReady = true
        return projects.mapNotNull { meta ->
            val p = store.load(meta.id) ?: return@mapNotNull null
            if (identities.isDeleted(userId, p.id)) return@mapNotNull null
            if (identities.findSyncId(userId, p.id) == null && identities.isOwnedByAnotherAccount(userId, p.id)) {
                return@mapNotNull null
            }
            val syncId = identities.getOrCreate(userId, p.id)
            val beat = store.beatFile(p.id).takeIf { it.isFile && it.length() > 0 }
            val snapshot = createRecordingSnapshot(p.id)
            SyncProject(p.id, syncId, p.title, p.lyrics, p.beatName, beat, snapshot, p.updatedAt)
                .also { cache[syncId] = it }
        }
    }

    override fun findBySyncId(userId: String, syncId: String): SyncProject? {
        // A cache miss means "not a local project" (new remote project).
        // Re-listing on every miss re-zipped every voice lane once per new
        // remote project: first sync with many projects effectively hung.
        if (!cacheReady || cacheUser != userId) listForSync(userId)
        return cache[syncId]
    }

    override fun applyRemote(userId: String, remote: RemoteProject, beatFile: File?, appSnapshot: File?) {
        var localId = identities.localIdFor(userId, remote.id)
        if (localId == null) {
            // REC project IDs accept a UUID; using the canonical ID makes
            // later recovery deterministic (previously a random id was
            // created, so identity loss produced a fresh duplicate).
            localId = store.createWithId(remote.id, remote.title).id
            identities.bind(userId, localId, remote.id)
        }

        if (appSnapshot != null && appSnapshot.isFile) restoreRecSnapshot(appSnapshot, localId)
        val project = store.load(localId) ?: StudioProject(localId, remote.title)
        project.title = remote.title.take(60).ifBlank { "Nuova traccia" }
        project.lyrics = remote.sharedText
        project.beatName = remote.beatName
        val beat = store.beatFile(localId)
        if (beatFile != null && beatFile.isFile && beatFile.length() > 0) {
            beatFile.copyTo(beat, overwrite = true)
            // Decoded-PCM cache belongs to the previous beat bytes.
            runCatching { store.beatCacheFile(localId).delete() }
        } else if (shouldClearLocalBeat(remote.beatPath, remote.beatName, remote.beatSha256)) {
            runCatching { beat.delete() }; runCatching { store.beatCacheFile(localId).delete() }
        }
        val mix = MixSettings(); store.loadMix(localId, mix)
        store.save(project, mix)
        // ProjectStore protects user lyrics against accidental empty autosaves; cloud apply is explicit and authoritative.
        store.applySyncedLyrics(localId, remote.sharedText)
        cache.remove(remote.id)
    }

    override fun deleteRemote(userId: String, syncId: String) {
        val localId = identities.localIdFor(userId, syncId) ?: return
        store.delete(localId)
        identities.markRemoteDeleted(userId, syncId)
        cache.remove(syncId)
    }

    override fun tombstones(userId: String): List<SyncTombstone> = identities.tombstones(userId)
    override fun acknowledgeTombstone(userId: String, syncId: String) = identities.acknowledgeTombstone(userId, syncId)

    override fun preserveConflict(userId: String, project: SyncProject, remoteRevision: Long) {
        val dir = File(app.noBackupFilesDir, "zeno-sync/conflicts/${project.syncId.replace('-', '_')}").apply { mkdirs() }
        val dest = File(dir, "rec-full-r$remoteRevision-${System.currentTimeMillis()}.zip")
        // Conflict recovery must retain shared lyrics/beat as well as recording lanes and mix settings.
        runCatching {
            StableSnapshot.zip(store.dir(project.localId), dest)
            // Same content already kept: do not pile up identical copies.
            val hash = SupabaseProjectSync.sha256(dest)
            val duplicate = dir.listFiles()?.any {
                it.isFile && it != dest && it.length() == dest.length() &&
                    SupabaseProjectSync.sha256(it) == hash
            } == true
            if (duplicate) dest.delete()
        }
    }

    /** Only independent REC data is in this lane; lyrics and beat are synced once in the shared lane. */
    private fun createRecordingSnapshot(localId: String): File {
        val source = store.dir(localId)
        val temp = File(staging, "lane-${UUID.randomUUID()}").apply { mkdirs() }
        val destination = File(staging, "snapshot-${UUID.randomUUID()}.zip")
        try {
            source.listFiles()?.filter { it.isFile }?.forEach { file ->
                // Only the real REC lane: meta + voice WAV/cuts. Undo/redo
                // backups, checkpoints and import temps used to be uploaded
                // too, bloating every snapshot and resurrecting checkpoints.
                if (file.name != "meta.properties" &&
                    !Regex("layer[0-7]\\.(wav|cuts)").matches(file.name)) return@forEach
                val target = File(temp, file.name)
                if (file.name == "meta.properties") {
                    val properties = Properties()
                    FileInputStream(file).use { input -> properties.load(input) }
                    properties.remove("title")
                    properties.remove("beatName")
                    properties.remove("updatedAt")
                    val bytes = ByteArrayOutputStream()
                    properties.store(bytes, null)
                    val stableLines = String(bytes.toByteArray(), Charsets.ISO_8859_1)
                        .lineSequence().filter { it.isNotBlank() && !it.startsWith("#") }
                        .sorted().joinToString("\n")
                    target.writeText(stableLines, Charsets.ISO_8859_1)
                } else {
                    file.copyTo(target, overwrite = true)
                }
            }
            // A snapshot without meta would restore as "delete every lane":
            // always carry a meta entry, even for a brand-new project.
            if (!File(temp, "meta.properties").isFile) {
                File(temp, "meta.properties").writeText("beatVol=1.0\n", Charsets.ISO_8859_1)
            }
            StableSnapshot.zip(temp, destination)
            return destination
        } finally { temp.deleteRecursively() }
    }

    /** Secure extraction: restores only REC settings/lanes and leaves the shared beat/text files untouched. */
    private fun restoreRecSnapshot(zip: File, localId: String) {
        val root = File(staging, "restore-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            ZipInputStream(FileInputStream(zip)).use { zin ->
                while (true) {
                    val entry = zin.nextEntry ?: break
                    val path = entry.name.replace('\\', '/')
                    if (entry.isDirectory || path.startsWith('/') || path.split('/').any { it == ".." } || path.contains(':')) {
                        zin.closeEntry(); continue
                    }
                    val out = File(root, path).canonicalFile
                    if (!out.path.startsWith(root.canonicalPath + File.separator)) { zin.closeEntry(); continue }
                    out.parentFile?.mkdirs(); FileOutputStream(out).use { zin.copyTo(it) }; zin.closeEntry()
                }
            }
            val dest = store.dir(localId)
            // Remove only the previous REC-specific lane. Shared lyrics/beat and PCM cache are not touched.
            dest.listFiles()?.filter { it.name == "meta.properties" || it.name.startsWith("layer") }
                ?.forEach { it.deleteRecursively() }
            root.listFiles()?.forEach { child ->
                if (child.isDirectory || (child.name != "meta.properties" &&
                    !Regex("layer[0-7]\\.(wav|cuts)").matches(child.name))) return@forEach
                val target = File(dest, child.name)
                child.copyTo(target, overwrite = true)
            }
        } finally { root.deleteRecursively() }
    }
}
