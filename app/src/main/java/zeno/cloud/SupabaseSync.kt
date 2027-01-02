package zeno.cloud

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

const val APP_REC = "rec"
const val APP_START = "start"

/** A database pointer exists, but its Storage object does not. Sync repairs/continues instead of aborting. */
class MissingStorageObjectException(val objectPath: String) :
    IllegalStateException("Un file del progetto non è presente nel cloud. Il testo è stato conservato e la sincronizzazione continua.")

/** How a sync line must be coloured: green success, amber warning, red error. */
enum class SyncSeverity { SUCCESS, WARNING, ERROR, INFO }

data class SyncMessageLine(val text: String, val severity: SyncSeverity)

/**
 * Why an upload/commit failed, decided from the raw error the user never sees.
 * The 0.37 screenshot ("Riprova tra poco" for everything) hid the real cause:
 * downloads worked, so auth/network were fine; the upload error fell into the
 * generic bucket, which means a deterministic Storage/RPC rejection such as
 * 409 Duplicate on a content-addressed object that already exists, an RLS
 * update denial on upsert (HTTP 400 with a 403 body), a bucket MIME
 * restriction, or an RPC 400 for a legacy storage pointer echoed back.
 * Each kind now has its own recovery (skip existing object, MIME fallback,
 * pointer sanitisation) and its own clear Italian message.
 */
enum class SyncErrorKind {
    TRANSIENT, DUPLICATE, MIME, PERMISSION, VALIDATION,
    NOT_FOUND, AUTH, TOO_LARGE, QUOTA, LOCAL_FILE, UNKNOWN,
}

fun classifySyncError(error: Throwable): SyncErrorKind {
    val raw = error.message.orEmpty()
    val lower = raw.lowercase()
    return when {
        error is MissingStorageObjectException -> SyncErrorKind.NOT_FOUND
        "duplicate" in lower || "already exists" in lower ||
            "http 409" in lower || "23505" in lower -> SyncErrorKind.DUPLICATE
        "invalidmimetype" in lower || "invalid mime" in lower ||
            "mime type" in lower && "not allowed" in lower -> SyncErrorKind.MIME
        "row-level security" in lower || "row level security" in lower ||
            "accessdenied" in lower || "access denied" in lower ||
            "permission denied for" in lower -> SyncErrorKind.PERMISSION
        "nosuchbucket" in lower || "bucket not found" in lower -> SyncErrorKind.NOT_FOUND
        "object not found" in lower || "nosuchkey" in lower ||
            "not_found" in lower -> SyncErrorKind.NOT_FOUND
        "http 413" in lower || "payload too large" in lower ||
            "entitytoolarge" in lower || "file troppo grande" in lower ||
            "oltre la dimensione" in lower -> SyncErrorKind.TOO_LARGE
        "http 507" in lower || "quota" in lower ||
            "storage limit" in lower -> SyncErrorKind.QUOTA
        "http 401" in lower || "http 403" in lower ||
            "jwt expired" in lower || "invalid jwt" in lower ||
            "accedi prima" in lower -> SyncErrorKind.AUTH
        "invalid beat storage path" in lower ||
            "invalid snapshot storage path" in lower ||
            "must be supplied together" in lower ||
            "invalid source app" in lower ||
            "not owned by current user" in lower ||
            "http 400" in lower || "http 422" in lower ||
            "pgrst" in lower -> SyncErrorKind.VALIDATION
        "file sync non valido" in lower ||
            "non contiene dati sincronizzabili" in lower ||
            (error is java.io.FileNotFoundException) -> SyncErrorKind.LOCAL_FILE
        "unknownhost" in lower || "unable to resolve host" in lower ||
            "connectexception" in lower || "failed to connect" in lower ||
            "timeout" in lower || "timed out" in lower ||
            "http 408" in lower || "http 429" in lower ||
            Regex("http 5\\d\\d").containsMatchIn(lower) ||
            "broken pipe" in lower || "connection reset" in lower ||
            "sslhandshake" in lower || "caricamento cloud non confermato" in lower ||
            error is java.io.IOException -> SyncErrorKind.TRANSIENT
        else -> SyncErrorKind.UNKNOWN
    }
}

/** Total attempts for one project inside a single sync (storage/commit retry below this). */
fun syncProjectMaxAttempts(error: Throwable): Int = when (classifySyncError(error)) {
    // A fresh remote head + skip-existing storage can fix these on a re-try.
    SyncErrorKind.TRANSIENT, SyncErrorKind.DUPLICATE,
    SyncErrorKind.MIME, SyncErrorKind.PERMISSION -> 3
    // Pointer sanitisation/refresh may fix it once; then stop hammering.
    SyncErrorKind.VALIDATION, SyncErrorKind.UNKNOWN -> 2
    else -> 1
}

/** Simple Italian only: never expose raw Supabase/HTTP/JSON errors to Alessandro. */
fun friendlySyncError(error: Throwable): String {
    val raw = error.message.orEmpty()
    return when {
        raw.contains("UnknownHost", true) || raw.contains("Unable to resolve host", true) ||
            raw.contains("ConnectException", true) || raw.contains("Failed to connect", true) ->
            "Nessuna connessione: riprova quando internet torna."
        raw.contains("timeout", true) || raw.contains("timed out", true) ->
            "Ci ha messo troppo: riprovo da solo tra poco."
        // A few messages are already written for Alessandro: keep them.
        raw.startsWith("Questo progetto") || raw.startsWith("Salvataggi REC") -> raw
        else -> when (classifySyncError(error)) {
            SyncErrorKind.NOT_FOUND ->
                if (raw.contains("bucket", true)) "Lo spazio cloud dei progetti non è pronto."
                else "Un file manca nel cloud. Il testo è salvo sul telefono."
            SyncErrorKind.AUTH -> "Accedi di nuovo con Google."
            SyncErrorKind.TOO_LARGE -> "Un file è troppo grande per il cloud gratuito."
            SyncErrorKind.QUOTA -> "Spazio cloud pieno."
            SyncErrorKind.DUPLICATE -> "Era già nel cloud: controllo e riprovo da solo."
            SyncErrorKind.MIME -> "Il cloud non accetta questo tipo di file: riprovo in un altro modo."
            SyncErrorKind.PERMISSION ->
                "Il cloud non dà il permesso di salvare questo progetto."
            SyncErrorKind.VALIDATION ->
                "Il cloud ha rifiutato il salvataggio di questo progetto: riprovo da solo."
            SyncErrorKind.LOCAL_FILE ->
                "Un file del progetto non si legge sul telefono."
            SyncErrorKind.TRANSIENT ->
                if (raw.contains("HTTP 429", true)) "Troppe richieste al cloud: riprovo da solo tra poco."
                else "Il cloud è momentaneamente non disponibile: riprovo da solo tra poco."
            SyncErrorKind.UNKNOWN -> "Riprova tra poco: sul telefono è tutto salvo."
        }
    }
}

/**
 * Headline + detail lines with their own colours. A partial sync (some
 * projects saved, one waiting) is green + amber, never all red: the 0.37
 * home coloured every "Fatto: ..." red because it only knew the old
 * "Sincronizzazione completata" prefix.
 */
fun syncResultLines(
    uploaded: Int,
    downloaded: Int,
    conflicts: Int,
    tombstones: Int,
    infoMessages: Collection<String>,
    warningMessages: Collection<String>,
): List<SyncMessageLine> {
    val headline = buildString {
        if (uploaded == 0 && downloaded == 0 && tombstones == 0 && warningMessages.isEmpty()) {
            append("Fatto: tutto già aggiornato.")
        } else {
            append("Fatto: $uploaded ${if (uploaded == 1) "salvato" else "salvati"} nel cloud, ")
            append("$downloaded ${if (downloaded == 1) "aggiornato" else "aggiornati"}.")
        }
        if (conflicts > 0) append(" Copia di sicurezza conservata: niente è stato perso.")
        if (tombstones > 0) append(" $tombstones ${if (tombstones == 1) "eliminazione salvata" else "eliminazioni salvate"}.")
        if (warningMessages.isNotEmpty()) append(" Riprovo da solo tra poco.")
    }
    val headlineSeverity = when {
        warningMessages.isEmpty() -> SyncSeverity.SUCCESS
        uploaded > 0 || downloaded > 0 || conflicts > 0 || tombstones > 0 -> SyncSeverity.SUCCESS
        else -> SyncSeverity.WARNING
    }
    return listOf(SyncMessageLine(headline, headlineSeverity)) +
        infoMessages.map { SyncMessageLine(it, SyncSeverity.SUCCESS) } +
        warningMessages.map { SyncMessageLine(it, SyncSeverity.WARNING) }
}

fun syncLinesSeverity(lines: List<SyncMessageLine>): SyncSeverity = when {
    lines.any { it.severity == SyncSeverity.ERROR } -> SyncSeverity.ERROR
    lines.any { it.severity == SyncSeverity.WARNING } -> SyncSeverity.WARNING
    lines.any { it.severity == SyncSeverity.SUCCESS } -> SyncSeverity.SUCCESS
    else -> SyncSeverity.INFO
}

/** Must match the server hash input: trimmed title, blank becomes the server default. */
internal fun normalizedSyncTitle(title: String): String = title.trim().ifBlank { "Nuovo progetto" }

/**
 * The commit RPC rejects a storage path without its SHA-256 (and vice versa).
 * A head row can already hold such an unpaired pointer (older client, partial
 * repair): echoing it back would make every later commit fail, so outbound
 * pointers are normalized to a complete pair or to no pointer at all. With no
 * pointer the server keeps the current head lane instead of erroring.
 */
internal fun pairedStoragePointer(path: String?, hash: String?): Pair<String?, String?> =
    if (!path.isNullOrBlank() && !hash.isNullOrBlank()) path to hash else null to null

/**
 * The commit RPC also rejects a pointer outside
 * `<user>/<project>/shared/` (beat) or `<user>/<project>/<app>/` (snapshot).
 * A legacy/foreign head pointer echoed back therefore poisoned every later
 * commit with an HTTP 400 the user only saw as "Riprova tra poco". Sending
 * no pointer keeps the current head lane instead of erroring forever.
 */
internal fun sanitizedStoragePointer(
    path: String?,
    hash: String?,
    expectedPrefix: String,
): Pair<String?, String?> {
    val (pairedPath, pairedHash) = pairedStoragePointer(path, hash)
    return if (pairedPath != null && pairedPath.startsWith(expectedPrefix)) {
        pairedPath to pairedHash
    } else {
        null to null
    }
}

/** Bucket MIME restrictions must not block a project forever: same bytes, other label. */
internal fun storageMimeFallbacks(mime: String): List<String> =
    listOf(mime, "application/octet-stream", "application/zip").distinct()

/** Our object names embed the content SHA-256, so an existing object is the same bytes. */
internal fun isContentAddressedPath(path: String, sha256: String): Boolean =
    sha256.isNotBlank() && path.contains(sha256)

/** Pure testable cleanup for nullable server fields. */
internal fun cleanNullableSyncText(value: String?): String =
    value?.takeUnless { it.isBlank() || it.equals("null", ignoreCase = true) }
        ?.trim().orEmpty()

/**
 * A cloud placeholder with no shared text and no usable beat is not a real
 * competing edit: without a local base it must not count as a conflict, or a
 * brand-new local track gets archived as the loser against an empty shell.
 * The beat counts as unusable when its pointer is absent, when the pointed
 * object has disappeared from Storage, or when it is byte-identical to the
 * local beat (nothing of the cloud version would be lost by uploading).
 */
internal fun isEmptyRemoteWithoutBase(
    hasBase: Boolean,
    remoteText: String,
    remoteBeatPath: String?,
    remoteBeatSha256: String?,
    localBeatHash: String?,
    remoteBeatObjectMissing: Boolean,
): Boolean = !hasBase && remoteText.isBlank() &&
    (remoteBeatPath == null || remoteBeatObjectMissing ||
        (localBeatHash != null && localBeatHash == remoteBeatSha256))

/**
 * The local beat is deleted only when the cloud explicitly has no beat:
 * no pointer, no beat name and no beat hash. A null pointer with a name or
 * a hash means "beat expected but its object/pointer is missing": deleting
 * the local bytes would destroy the only copy that can repair the cloud.
 */
internal fun shouldClearLocalBeat(beatPath: String?, beatName: String, beatSha256: String?): Boolean =
    beatPath == null && beatName.isBlank() && beatSha256 == null

/** A known hash with a null pointer, or a pointer whose object is gone, needs repair/reporting. */
internal fun storagePointerNeedsRepair(path: String?, hash: String?, objectExists: Boolean): Boolean =
    hash != null && (path == null || !objectExists)

/**
 * Re-keys a held (already archived, losing) shared branch after the cloud
 * winner has been applied locally. Applying overwrites title/text/beat name
 * but preserves a local beat whose cloud object is missing, so the local
 * shared hash changes: keeping the old held hash would no longer match the
 * local project, the branch would look like a fresh edit on the next sync
 * and would be promoted over the winner. Returns the held hash to store,
 * or null when nothing held remains locally (beat applied/cleared/identical).
 */
internal fun rekeyedHeldSharedHash(
    priorHeldHash: String?,
    preApplyLocalHash: String?,
    appliedRemote: Boolean,
    preservedBeatHash: String?,
    remoteTitle: String,
    remoteText: String,
    remoteBeatName: String,
    effectiveSharedHash: String,
): String? {
    if (priorHeldHash == null || priorHeldHash != preApplyLocalHash) return null
    val candidate = when {
        !appliedRemote -> preApplyLocalHash
        preservedBeatHash != null -> SupabaseProjectSync.sha256(
            listOf(normalizedSyncTitle(remoteTitle), remoteText, remoteBeatName, preservedBeatHash)
                .joinToString("\u001F")
        )
        else -> effectiveSharedHash
    }
    return candidate.takeIf { it != effectiveSharedHash }
}

/** Same anti-promotion guard for the independent snapshot lane (REC voices). */
internal fun rekeyedHeldSnapshotHash(
    priorHeldHash: String?,
    preApplyLocalHash: String?,
    snapshotApplied: Boolean,
    effectiveSnapshotHash: String?,
): String? {
    if (priorHeldHash == null || priorHeldHash != preApplyLocalHash || snapshotApplied) return null
    return priorHeldHash.takeIf { it != effectiveSnapshotHash }
}

data class SyncProject(
    val localId: String,
    val syncId: String,
    val title: String,
    val sharedText: String,
    val beatName: String,
    val beatFile: File?,
    val snapshotFile: File,
    val updatedAt: Long,
)

data class SyncTombstone(val localId: String, val syncId: String)

data class RemoteProject(
    val id: String,
    val title: String,
    val sharedText: String,
    val beatName: String,
    val beatPath: String?,
    val beatSha256: String?,
    val recSnapshotPath: String?,
    val recSnapshotSha256: String?,
    val startSnapshotPath: String?,
    val startSnapshotSha256: String?,
    val sharedHash: String,
    val revision: Long,
    val deleted: Boolean,
    val updatedAt: String,
)

interface ProjectSyncPort {
    /** REC has an independent recording/mix lane; Start's snapshot mirrors the shared text/beat lane. */
    val hasIndependentSnapshot: Boolean
    /** Flushes pending autosaves before reading; snapshot generation must run off the UI thread. */
    fun listForSync(userId: String): List<SyncProject>
    fun findBySyncId(userId: String, syncId: String): SyncProject?
    /** Imports a remote common project; if appSnapshot belongs to this app, restore it first. */
    fun applyRemote(userId: String, remote: RemoteProject, beatFile: File?, appSnapshot: File?)
    fun deleteRemote(userId: String, syncId: String)
    fun tombstones(userId: String): List<SyncTombstone>
    fun acknowledgeTombstone(userId: String, syncId: String)
    /** Preserve a local snapshot before applying a remote winner. */
    fun preserveConflict(userId: String, project: SyncProject, remoteRevision: Long)
}

/** Account-scoped stable local-id -> canonical UUID mapping. Mapping survives logout/re-login, never crosses users. */
class SyncIdentityStore(context: Context) {
    // Kept with app data so Android backup can preserve project-to-cloud IDs where the app allows backup.
    private val file = File(context.filesDir, "zeno-sync/identity-v1.json").apply { parentFile?.mkdirs() }
    private val lock = processLock

    private fun root(): JSONObject = synchronized(lock) {
        runCatching { if (file.isFile) JSONObject(file.readText(Charsets.UTF_8)) else JSONObject() }.getOrElse { JSONObject() }
    }
    private fun write(root: JSONObject) = synchronized(lock) {
        val tmp = File(file.parentFile, "identity.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(root.toString().toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        if (!tmp.renameTo(file)) { tmp.copyTo(file, true); tmp.delete() }
    }
    private fun account(root: JSONObject, userId: String): JSONObject =
        root.optJSONObject(userId) ?: JSONObject().also { root.put(userId, it) }

    fun isDeleted(userId: String, localId: String): Boolean =
        root().optJSONObject(userId)?.optJSONObject(localId)?.optBoolean("deleted", false) ?: false

    fun findSyncId(userId: String, localId: String): String? {
        val item = root().optJSONObject(userId)?.optJSONObject(localId) ?: return null
        if (item.optBoolean("deleted")) return null
        return item.optString("syncId").takeIf { it.isNotBlank() }
    }

    /** Projects linked to another profile stay on disk but are excluded from the current profile's list. */
    fun isVisibleTo(userId: String?, localId: String): Boolean {
        val r = root()
        val owners = mutableListOf<Pair<String, Boolean>>()
        val keys = r.keys()
        while (keys.hasNext()) {
            val accountId = keys.next()
            val item = r.optJSONObject(accountId)?.optJSONObject(localId) ?: continue
            if (item.optString("syncId").isNotBlank()) owners += accountId to item.optBoolean("deleted", false)
        }
        if (owners.isEmpty()) return true // legacy/local-only project not claimed by any account
        return userId != null && owners.size == 1 && owners[0].first == userId && !owners[0].second
    }

    /** Prevents a local project already claimed by another account being uploaded to this account. */
    fun isOwnedByAnotherAccount(userId: String, localId: String): Boolean {
        val r = root(); val keys = r.keys()
        while (keys.hasNext()) {
            val accountId = keys.next()
            if (accountId == userId) continue
            val item = r.optJSONObject(accountId)?.optJSONObject(localId) ?: continue
            if (!item.optBoolean("deleted") && item.optString("syncId").isNotBlank()) return true
        }
        return false
    }

    fun getOrCreate(userId: String, localId: String): String = synchronized(lock) {
        findSyncId(userId, localId)?.let { return@synchronized it }
        check(!isOwnedByAnotherAccount(userId, localId)) {
            "Questo progetto locale è associato a un altro account Zeno. Accedi con quell'account per sincronizzarlo."
        }
        val r = root(); val a = account(r, userId); val item = a.optJSONObject(localId)
        val id = item?.optString("syncId")?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val entry = item ?: JSONObject()
        entry.put("syncId", id).put("deleted", false).put("tombstonePending", false); a.put(localId, entry); write(r)
        id
    }

    fun bind(userId: String, localId: String, syncId: String) = synchronized(lock) {
        require(runCatching { UUID.fromString(syncId); true }.getOrDefault(false)) { "ID sincronizzazione non valido" }
        check(!isOwnedByAnotherAccount(userId, localId)) {
            "Questo progetto locale appartiene già a un altro account Zeno. Collegamento annullato."
        }
        val r = root(); val a = account(r, userId)
        val existing = a.optJSONObject(localId)
        existing?.optString("syncId")?.takeIf { it.isNotBlank() && it != syncId }?.let {
            throw IllegalStateException("Il progetto è già collegato a un altro ID cloud; collegamento annullato per evitare fusioni.")
        }
        val keys = a.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key == localId) continue
            val other = a.optJSONObject(key) ?: continue
            if (!other.optBoolean("deleted") && other.optString("syncId") == syncId) {
                throw IllegalStateException("Questo progetto cloud è già presente sul dispositivo: non creo un duplicato.")
            }
        }
        a.put(localId, (existing ?: JSONObject()).put("syncId", syncId)
            .put("deleted", false).put("tombstonePending", false)); write(r)
    }

    fun localIdFor(userId: String, syncId: String): String? {
        val a = root().optJSONObject(userId) ?: return null
        val keys = a.keys()
        while (keys.hasNext()) {
            val key = keys.next(); val item = a.optJSONObject(key) ?: continue
            if (item.optString("syncId") == syncId && !item.optBoolean("deleted")) return key
        }
        return null
    }

    fun allMappings(userId: String): Map<String, String> {
        val a = root().optJSONObject(userId) ?: return emptyMap()
        val result = linkedMapOf<String, String>(); val keys = a.keys()
        while (keys.hasNext()) { val key = keys.next(); val item = a.optJSONObject(key) ?: continue
            if (item.optString("syncId").isNotBlank()) result[key] = item.optString("syncId") }
        return result
    }

    fun markDeleted(userId: String, localId: String) = synchronized(lock) {
        val r = root(); val a = account(r, userId); val item = a.optJSONObject(localId) ?: return@synchronized
        item.put("deleted", true).put("tombstonePending", true); a.put(localId, item); write(r)
    }
    fun markRemoteDeleted(userId: String, syncId: String) = synchronized(lock) {
        val r = root(); val a = r.optJSONObject(userId) ?: return@synchronized; val keys = a.keys()
        while (keys.hasNext()) { val key = keys.next(); val item = a.optJSONObject(key) ?: continue
            if (item.optString("syncId") == syncId) item.put("deleted", true).put("tombstonePending", false) }
        write(r)
    }
    fun tombstones(userId: String): List<SyncTombstone> {
        val a = root().optJSONObject(userId) ?: return emptyList()
        val out = mutableListOf<SyncTombstone>(); val keys = a.keys()
        while (keys.hasNext()) { val key = keys.next(); val item = a.optJSONObject(key) ?: continue
            if (item.optBoolean("tombstonePending")) out += SyncTombstone(key, item.optString("syncId")) }
        return out.filter { it.syncId.isNotBlank() }
    }
    fun acknowledgeTombstone(userId: String, syncId: String) = synchronized(lock) {
        val r = root(); val a = r.optJSONObject(userId) ?: return@synchronized; val keys = a.keys()
        while (keys.hasNext()) { val key = keys.next(); val item = a.optJSONObject(key) ?: continue
            if (item.optString("syncId") == syncId) item.put("deleted", true).put("tombstonePending", false) }
        write(r)
    }

    companion object { private val processLock = Any() }
}

/** Stores last observed cloud revision per account/project so stale offline edits become explicit versions. */
private class SyncState(context: Context) {
    /** Held hashes mark a losing offline branch already stored as an immutable conflict version. */
    data class Entry(
        val revision: Long,
        val sharedHash: String?,
        val snapshotHash: String?,
        val heldSharedHash: String?,
        val heldSnapshotHash: String?,
    )
    private val file = File(context.noBackupFilesDir, "zeno-sync/state.json").apply { parentFile?.mkdirs() }
    private val lock = processLock
    private fun read() = synchronized(lock) {
        runCatching { if (file.isFile) JSONObject(file.readText()) else JSONObject() }.getOrElse { JSONObject() }
    }
    private fun write(j: JSONObject) = synchronized(lock) {
        val tmp = File(file.parentFile, "state.tmp")
        FileOutputStream(tmp).use { out -> out.write(j.toString().toByteArray(Charsets.UTF_8)); out.fd.sync() }
        if (!tmp.renameTo(file)) { tmp.copyTo(file, true); tmp.delete() }
    }
    fun entry(user: String, id: String): Entry = synchronized(lock) {
        val p = read().optJSONObject(user)?.optJSONObject(id)
            ?: return@synchronized Entry(0, null, null, null, null)
        Entry(
            p.optLong("revision", 0),
            p.optString("sharedHash").takeIf { it.isNotBlank() },
            p.optString("snapshotHash").takeIf { it.isNotBlank() },
            p.optString("heldSharedHash").takeIf { it.isNotBlank() },
            p.optString("heldSnapshotHash").takeIf { it.isNotBlank() },
        )
    }
    fun set(
        user: String, id: String, rev: Long, sharedHash: String?, snapshotHash: String?,
        heldSharedHash: String? = null, heldSnapshotHash: String? = null,
    ) = synchronized(lock) {
        val r=read(); val a=r.optJSONObject(user)?:JSONObject().also{r.put(user,it)}
        val item = JSONObject().put("revision",rev).put("sharedHash",sharedHash ?: "")
            .put("snapshotHash",snapshotHash ?: "").put("heldSharedHash",heldSharedHash ?: "")
            .put("heldSnapshotHash",heldSnapshotHash ?: "")
        a.put(id, item); write(r)
    }
    companion object { private val processLock = Any() }
}

class SupabaseProjectSync(
    private val context: Context,
    private val auth: SupabaseAuth,
    private val port: ProjectSyncPort,
    private val appType: String,
) {
    init { require(appType == APP_REC || appType == APP_START) }
    private val state = SyncState(context)
    private val cacheDir = File(context.noBackupFilesDir, "zeno-sync/cache").apply { mkdirs() }
    private val CHUNK_BYTES = 16L * 1024L * 1024L
    private val MAX_CHUNKS = 128
    private val MAX_PROJECT_ASSET_BYTES = 1024L * 1024L * 1024L

    data class Result(
        val uploaded: Int, val downloaded: Int, val conflicts: Int, val tombstones: Int,
        val message: String, val warnings: Int = 0,
        val lines: List<SyncMessageLine> = emptyList(),
        val severity: SyncSeverity = SyncSeverity.SUCCESS,
    )

    /**
     * One sync at a time per process, whichever instance asks: the UI and
     * the background worker each build their own SupabaseProjectSync, and
     * two overlapping runs deleted each other's staging snapshots and raced
     * the same content-addressed uploads/commits.
     */
    fun syncNow(): Result = synchronized(processSyncLock) { syncNowLocked() }

    private fun syncNowLocked(): Result {
        storageExistsCache.clear()
        val session = auth.validSession() ?: throw IllegalStateException("Accedi prima di sincronizzare.")
        val token = session.accessToken
        var remoteBefore = fetchProjects(token).associateBy { it.id }
        val local = port.listForSync(session.userId)
        var uploaded = 0
        var conflicts = 0
        var tombstonesSent = 0
        val warningMessages = linkedSetOf<String>()
        val infoMessages = linkedSetOf<String>()
        // Projects whose local changes failed to upload: the download phase
        // must never overwrite them with the older cloud head.
        val failedIds = mutableSetOf<String>()

        // Tombstones are durable until the server confirms the version. A tombstone is never silently resurrected.
        for (tombstone in port.tombstones(session.userId)) {
          try {
            val remote = remoteBefore[tombstone.syncId]
            val saved = state.entry(session.userId, tombstone.syncId)
            if (remote == null || !remote.deleted) {
                val baseRevision = saved.revision.takeIf { it > 0 } ?: (remote?.revision ?: 0L)
                val stableHash = remote?.sharedHash ?: sha256("deleted:${tombstone.syncId}")
                val operationId = stableOperationId(
                    session.userId, tombstone.syncId, baseRevision, appType, stableHash, "deleted", true,
                )
                val result = commit(
                    token, session.userId, tombstone.syncId, baseRevision, operationId, appType,
                    remote?.title ?: "Progetto eliminato", remote?.sharedText ?: "", remote?.beatName ?: "",
                    remote?.beatPath, remote?.beatSha256, null, null, stableHash,
                    updateShared = false, updateBeat = false, clearBeat = false, conflictOnly = false, deleted = true,
                )
                state.set(session.userId, tombstone.syncId, result.first, result.third ?: remote?.sharedHash, null)
                tombstonesSent++
                if (result.second) conflicts++
            }
            port.acknowledgeTombstone(session.userId, tombstone.syncId)
          } catch (e: Exception) {
            // One failed deletion must not block every upload/download, and
            // the download phase must not resurrect the deleted project:
            // keep it out of this run and let the next sync retry it.
            if (isFatalSyncError(e)) throw e
            failedIds += tombstone.syncId
            warningMessages += "Un'eliminazione non è ancora salvata nel cloud. ${friendlySyncError(e)}"
          }
        }

        // Projects whose conflict branch was archived in THIS run and whose
        // local version must still be promoted by the main commit below.
        // A project retry recomputes lane state from the held hashes, which
        // would otherwise silently demote that promotion to "held forever".
        val promoteAfterConflictIds = mutableSetOf<String>()
        for (item in local) {
          var attempt = 0
          var countedUpload = false
          attemptLoop@ while (true) {
          try {
            val remote = remoteBefore[item.syncId]
            val last = state.entry(session.userId, item.syncId)
            val beatHash = item.beatFile?.takeIf { it.isFile && it.length() > 0 }?.let(::sha256)
            // Missing local beat bytes are not interpreted as a deletion: keep the current cloud beat hash.
            val effectiveBeatHash = beatHash ?: remote?.beatSha256
            val localSharedHash = sha256(
                listOf(normalizedTitle(item.title), item.sharedText, item.beatName, effectiveBeatHash.orEmpty())
                    .joinToString("\u001F")
            )
            val localSnapshotHash = sha256(item.snapshotFile)
            val remoteSnapshotHash = if (appType == APP_REC) remote?.recSnapshotSha256 else remote?.startSnapshotSha256
            val hasBase = last.revision > 0 && last.sharedHash != null

            // A remote tombstone wins. Save the complete local project to a conflict archive before deleting its local copy.
            if (remote?.deleted == true) {
                port.preserveConflict(session.userId, item, remote.revision)
                port.deleteRemote(session.userId, item.syncId)
                state.set(session.userId, item.syncId, remote.revision, remote.sharedHash, remoteSnapshotHash)
                conflicts++
                break@attemptLoop
            }

            // The database can point at a beat/snapshot object that is no
            // longer in Storage (screenshot 0.36: "beat mancante nel cloud"
            // while hashes matched, so nothing ever re-uploaded it). If this
            // phone holds the exact same bytes, put the object back now,
            // before the already-in-sync shortcut below.
            var headRevision = remote?.revision ?: last.revision
            val remoteSnapshotPath = if (appType == APP_REC) remote?.recSnapshotPath else remote?.startSnapshotPath
            if (remote != null && beatHash != null &&
                beatHash == remote.beatSha256 && item.beatFile != null &&
                storagePointerNeedsRepair(
                    remote.beatPath, remote.beatSha256,
                    remote.beatPath?.let { storageObjectExists(token, "zeno-private", it) } ?: false,
                )) {
                try {
                    val stored = uploadStorage(
                        token, "zeno-private",
                        "${session.userId}/${item.syncId}/shared/beat-$beatHash.bin",
                        item.beatFile, "application/octet-stream",
                    )
                    if (stored != remote.beatPath) {
                        val repaired = commit(
                            token, session.userId, item.syncId, headRevision,
                            stableOperationId(session.userId, item.syncId, headRevision, appType,
                                "repair-beat:${remote.sharedHash}", remoteSnapshotHash.orEmpty(), false),
                            appType, remote.title, remote.sharedText, remote.beatName,
                            stored, beatHash, null, null, remote.sharedHash,
                            updateShared = false, updateBeat = true, clearBeat = false,
                            conflictOnly = false, deleted = false,
                        )
                        headRevision = repaired.first
                    }
                    infoMessages += "Beat di \u201C${item.title}\u201D rimesso nel cloud."
                } catch (e: Exception) {
                    if (isFatalSyncError(e)) throw e
                    warningMessages += "Beat di \u201C${item.title}\u201D è sul telefono, ma non è ancora tornato nel cloud. ${friendlySyncError(e)}"
                }
            }
            if (remote != null && remoteSnapshotHash != null &&
                localSnapshotHash == remoteSnapshotHash &&
                storagePointerNeedsRepair(
                    remoteSnapshotPath, remoteSnapshotHash,
                    remoteSnapshotPath?.let { storageObjectExists(token, "zeno-private", it) } ?: false,
                )) {
                try {
                    val stored = uploadStorage(
                        token, "zeno-private",
                        "${session.userId}/${item.syncId}/$appType/snapshot-$localSnapshotHash.zip",
                        item.snapshotFile, "application/zip",
                    )
                    if (stored != remoteSnapshotPath) {
                        val repaired = commit(
                            token, session.userId, item.syncId, headRevision,
                            stableOperationId(session.userId, item.syncId, headRevision, appType,
                                "repair-snapshot:${remote.sharedHash}", localSnapshotHash, false),
                            appType, remote.title, remote.sharedText, remote.beatName,
                            null, null, stored, localSnapshotHash, remote.sharedHash,
                            updateShared = false, updateBeat = false, clearBeat = false,
                            conflictOnly = false, deleted = false,
                        )
                        headRevision = repaired.first
                    }
                    infoMessages += if (appType == APP_REC)
                        "Voci di \u201C${item.title}\u201D rimesse nel cloud."
                    else "Dati di \u201C${item.title}\u201D rimessi nel cloud."
                } catch (e: Exception) {
                    if (isFatalSyncError(e)) throw e
                    warningMessages += "Dati di \u201C${item.title}\u201D sono sul telefono, ma non sono ancora tornati nel cloud. ${friendlySyncError(e)}"
                }
            }

            if (remote != null && remote.sharedHash == localSharedHash &&
                remoteSnapshotHash == localSnapshotHash) {
                state.set(session.userId, item.syncId, headRevision, localSharedHash, remoteSnapshotHash)
                // A retry that finds the project already in the cloud means
                // the first attempt did save it (lost response/state write).
                if (attempt > 0 && !countedUpload) { uploaded++; countedUpload = true }
                break@attemptLoop
            }

            // Compare each lane independently against the last acknowledged base.
            // With no baseline, an existing cloud head is authoritative; only a missing app snapshot may be seeded.
            // A conflict branch already archived before a crash is not a new edit to upload again.
            val heldShared = if (attempt > 0 && item.syncId in promoteAfterConflictIds) null
                else last.heldSharedHash?.takeIf { it == localSharedHash }
            val heldSnapshot = last.heldSnapshotHash?.takeIf { it == localSnapshotHash }
            val localCommonChanged = if (hasBase) heldShared == null && localSharedHash != last.sharedHash else remote == null
            val remoteCommonChanged = hasBase && remote != null && remote.sharedHash != last.sharedHash
            val localAppSnapshotChanged = if (last.snapshotHash != null) {
                heldSnapshot == null && localSnapshotHash != last.snapshotHash
            } else remoteSnapshotHash == null
            val remoteAppSnapshotChanged = hasBase && remoteSnapshotHash != null &&
                remoteSnapshotHash != last.snapshotHash

            val commonConflict = hasBase && localCommonChanged && remoteCommonChanged &&
                remote != null && localSharedHash != remote.sharedHash
            val snapshotConflict = port.hasIndependentSnapshot && hasBase &&
                localAppSnapshotChanged && remoteAppSnapshotChanged &&
                remoteSnapshotHash != null && localSnapshotHash != remoteSnapshotHash
            // Empty cloud shell without a base is not a conflict (see
            // isEmptyRemoteWithoutBase): also when its beat object has
            // disappeared or is identical to the local beat.
            val remoteBeatObjectMissing = remote != null && !hasBase && remote.sharedText.isBlank() &&
                remote.beatPath != null && beatHash != remote.beatSha256 &&
                !storageObjectExists(token, "zeno-private", remote.beatPath)
            val emptyRemote = remote != null && isEmptyRemoteWithoutBase(
                hasBase, remote.sharedText, remote.beatPath, remote.beatSha256, beatHash,
                remoteBeatObjectMissing,
            )
            val unbasedCommonConflict = remote != null && !hasBase && !emptyRemote &&
                localSharedHash != remote.sharedHash
            val unbasedSnapshotConflict = port.hasIndependentSnapshot && remote != null && !hasBase &&
                remoteSnapshotHash != null && localSnapshotHash != remoteSnapshotHash
            val preserveCommonConflict = commonConflict || unbasedCommonConflict
            val preserveSnapshotConflict = snapshotConflict || unbasedSnapshotConflict

            var revisionAfterConflictArchive = headRevision
            if (preserveCommonConflict || preserveSnapshotConflict) {
                if (preserveCommonConflict) promoteAfterConflictIds += item.syncId
                // Preserve both locally and as an immutable cloud version. The conflict-only RPC
                // never changes the canonical head; a losing offline version is still recoverable.
                port.preserveConflict(session.userId, item, remote?.revision ?: 0L)
                val conflictTitle = if (preserveCommonConflict) item.title else remote!!.title
                val conflictText = if (preserveCommonConflict) item.sharedText else remote!!.sharedText
                val conflictBeatName = if (preserveCommonConflict) item.beatName else remote!!.beatName
                val conflictUpdateBeat = beatHash != null && beatHash != remote?.beatSha256
                val conflictBeatPath: String?
                val conflictBeatSha: String?
                if (conflictUpdateBeat) {
                    val desiredBeatPath = "${session.userId}/${item.syncId}/shared/beat-$beatHash.bin"
                    conflictBeatPath = uploadStorage(token, "zeno-private", desiredBeatPath, item.beatFile!!, "application/octet-stream")
                    conflictBeatSha = beatHash
                } else {
                    conflictBeatPath = remote?.beatPath
                    conflictBeatSha = remote?.beatSha256
                }
                val conflictSharedHash = sha256(
                    listOf(normalizedTitle(conflictTitle), conflictText, conflictBeatName, conflictBeatSha.orEmpty())
                        .joinToString("\u001F")
                )
                val conflictSnapshotPath = "${session.userId}/${item.syncId}/$appType/snapshot-$localSnapshotHash.zip"
                val storedConflictSnapshot = uploadStorage(
                    token, "zeno-private", conflictSnapshotPath, item.snapshotFile, "application/zip",
                )
                val conflictOperationId = stableOperationId(
                    session.userId, item.syncId, last.revision, appType,
                    "conflict:$conflictSharedHash", localSnapshotHash, false,
                )
                val conflictResult = commit(
                    token, session.userId, item.syncId, headRevision,
                    conflictOperationId, appType, conflictTitle, conflictText, conflictBeatName,
                    conflictBeatPath, conflictBeatSha, storedConflictSnapshot, localSnapshotHash,
                    conflictSharedHash, updateShared = preserveCommonConflict, updateBeat = conflictUpdateBeat,
                    clearBeat = false, conflictOnly = true, deleted = false,
                )
                revisionAfterConflictArchive = conflictResult.first
                state.set(
                    session.userId, item.syncId, conflictResult.first,
                    conflictResult.third ?: remote?.sharedHash, remoteSnapshotHash,
                    heldSharedHash = if (preserveCommonConflict) localSharedHash else last.heldSharedHash?.takeIf { it == localSharedHash },
                    heldSnapshotHash = if (preserveSnapshotConflict) localSnapshotHash else last.heldSnapshotHash?.takeIf { it == localSnapshotHash },
                )
                conflicts++
            }

            val updateShared = remote == null ||
                (emptyRemote && (item.sharedText.isNotBlank() || beatHash != null ||
                    item.beatName.isNotBlank())) ||
                (hasBase && localCommonChanged && !commonConflict &&
                    remote != null && localSharedHash != remote.sharedHash)
            val uploadSnapshot = if (port.hasIndependentSnapshot) {
                remote == null || remoteSnapshotHash == null ||
                    (hasBase && localAppSnapshotChanged && !snapshotConflict &&
                        remoteSnapshotHash != localSnapshotHash)
            } else {
                // Start's package is a portable representation of shared text/beat, not a second conflict lane.
                remote == null || remoteSnapshotHash == null || (updateShared && remoteSnapshotHash != localSnapshotHash)
            }

            if (!updateShared && !uploadSnapshot) {
                if (remote != null && headRevision != remote.revision) {
                    state.set(
                        session.userId, item.syncId, headRevision, remote.sharedHash, remoteSnapshotHash,
                        heldSharedHash = last.heldSharedHash?.takeIf { it == localSharedHash },
                        heldSnapshotHash = last.heldSnapshotHash?.takeIf { it == localSnapshotHash },
                    )
                }
                break@attemptLoop
            }

            // When only a REC lane changed, preserve the current cloud shared fields and beat pointer.
            val selectedTitle = if (updateShared || remote == null) item.title else remote.title
            val selectedText = if (updateShared || remote == null) item.sharedText else remote.sharedText
            val selectedBeatName = if (updateShared || remote == null) item.beatName else remote.beatName
            // The beat lane moves only together with the shared lane: a
            // snapshot-only upload must not replace the cloud beat pointer.
            // Narrow exception kept inside updateShared: an empty shell
            // pointing at a disappeared beat object, with no local beat or
            // beat name, has its dead pointer cleared instead of warning
            // about a missing beat on every sync.
            val clearMissingBeat = updateShared && emptyRemote && beatHash == null &&
                item.beatName.isBlank() && remoteBeatObjectMissing
            val updateBeat = updateShared &&
                ((beatHash != null && (remote == null || beatHash != remote.beatSha256)) ||
                    clearMissingBeat)
            val beatPathForCommit: String?
            val beatHashForCommit: String?
            if (clearMissingBeat) {
                beatPathForCommit = null
                beatHashForCommit = null
            } else if (updateBeat) {
                val desiredPath = "${session.userId}/${item.syncId}/shared/beat-$beatHash.bin"
                beatPathForCommit = uploadStorage(token, "zeno-private", desiredPath, item.beatFile!!, "application/octet-stream")
                beatHashForCommit = beatHash
            } else {
                beatPathForCommit = remote?.beatPath
                beatHashForCommit = remote?.beatSha256
            }
            val selectedSharedHash = sha256(
                listOf(normalizedTitle(selectedTitle), selectedText, selectedBeatName, beatHashForCommit.orEmpty())
                    .joinToString("\u001F")
            )

            val snapshotPathForCommit: String?
            val snapshotHashForCommit: String?
            if (uploadSnapshot) {
                val desiredPath = "${session.userId}/${item.syncId}/$appType/snapshot-$localSnapshotHash.zip"
                snapshotPathForCommit = uploadStorage(token, "zeno-private", desiredPath, item.snapshotFile, "application/zip")
                snapshotHashForCommit = localSnapshotHash
            } else {
                snapshotPathForCommit = null
                snapshotHashForCommit = null
            }

            // Use the acknowledged base, not a freshly fetched revision, for a stable retry key after a lost response.
            val operationBase = last.revision.takeIf { it > 0 } ?: (remote?.revision ?: 0L)
            val operationSnapshotHash = if (uploadSnapshot) localSnapshotHash else remoteSnapshotHash.orEmpty()
            val operationId = stableOperationId(
                session.userId, item.syncId, operationBase, appType, selectedSharedHash,
                operationSnapshotHash, false,
            )
            val result = commit(
                token, session.userId, item.syncId, revisionAfterConflictArchive, operationId, appType,
                selectedTitle, selectedText, selectedBeatName, beatPathForCommit, beatHashForCommit,
                snapshotPathForCommit, snapshotHashForCommit, selectedSharedHash,
                updateShared = updateShared || remote == null, updateBeat = updateBeat,
                clearBeat = clearMissingBeat, conflictOnly = false, deleted = false,
            )
            val selectedSnapshotHash = if (uploadSnapshot) localSnapshotHash else remoteSnapshotHash
            state.set(
                session.userId, item.syncId, result.first, result.third ?: selectedSharedHash, selectedSnapshotHash,
                heldSharedHash = last.heldSharedHash?.takeIf { it == localSharedHash } ,
                heldSnapshotHash = last.heldSnapshotHash?.takeIf { it == localSnapshotHash },
            )
            uploaded++; countedUpload = true
            if (result.second) conflicts++
            break@attemptLoop
          } catch (e: Exception) {
            // One broken project must not block every other project forever.
            // Auth/network failures still abort: retrying per project is pointless.
            if (isFatalSyncError(e)) throw e
            attempt++
            if (attempt < syncProjectMaxAttempts(e)) {
                // Automatic per-project retry: storage objects already in
                // the cloud are skipped and commits are idempotent, so a
                // second pass is cheap and fixes races/duplicates. Refresh
                // the cloud head first: the failed attempt may have moved it.
                Thread.sleep(1_000L * attempt)
                runCatching { remoteBefore = fetchProjects(token).associateBy { it.id } }
                continue@attemptLoop
            }
            failedIds += item.syncId
            warningMessages += "\u201C${item.title}\u201D non è ancora salvato nel cloud. Sul telefono è salvo. ${friendlySyncError(e)}"
            break@attemptLoop
          }
          }
        }

        // Re-read the canonical head after uploads; server-side lane-aware commits preserve disjoint concurrent edits.
        val remoteAfter = fetchProjects(token)
        var downloaded = 0
        for (remote in remoteAfter) {
            // Never overwrite a project whose local changes failed to upload.
            if (remote.id in failedIds) continue
          var downloadAttempt = 0
          downloadLoop@ while (true) {
          try {
            val existing = port.findBySyncId(session.userId, remote.id)
            if (remote.deleted) {
                if (existing != null) {
                    port.preserveConflict(session.userId, existing, remote.revision)
                    port.deleteRemote(session.userId, remote.id)
                    downloaded++
                }
                state.set(session.userId, remote.id, remote.revision, remote.sharedHash,
                    if (appType == APP_REC) remote.recSnapshotSha256 else remote.startSnapshotSha256)
                break@downloadLoop
            }

            val prior = state.entry(session.userId, remote.id)
            val localSharedHash = existing?.let {
                val localBeatHash = it.beatFile?.takeIf { f -> f.isFile && f.length() > 0 }?.let(::sha256)
                val effectiveBeat = localBeatHash ?: remote.beatSha256
                sha256(listOf(normalizedTitle(it.title), it.sharedText, it.beatName, effectiveBeat.orEmpty()).joinToString("\u001F"))
            }
            val localSnapshotHash = existing?.snapshotFile?.takeIf { it.isFile }?.let(::sha256)
            val remoteAppSnapshotHash = if (appType == APP_REC) remote.recSnapshotSha256 else remote.startSnapshotSha256
            val localCommonEdited = prior.sharedHash != null && localSharedHash != null &&
                localSharedHash != prior.sharedHash && localSharedHash != prior.heldSharedHash
            val remoteCommonEdited = prior.sharedHash != null && remote.sharedHash != prior.sharedHash
            val localSnapshotEdited = port.hasIndependentSnapshot && prior.snapshotHash != null &&
                localSnapshotHash != null && localSnapshotHash != prior.snapshotHash &&
                localSnapshotHash != prior.heldSnapshotHash
            val remoteSnapshotEdited = port.hasIndependentSnapshot && prior.snapshotHash != null &&
                remoteAppSnapshotHash != null && remoteAppSnapshotHash != prior.snapshotHash
            val pullConflict = (localCommonEdited && remoteCommonEdited && localSharedHash != remote.sharedHash) ||
                (localSnapshotEdited && remoteSnapshotEdited && localSnapshotHash != remoteAppSnapshotHash)
            if (existing != null && pullConflict) {
                port.preserveConflict(session.userId, existing, remote.revision)
                conflicts++
            } else if (existing != null && prior.revision == 0L &&
                ((localSharedHash != null && localSharedHash != remote.sharedHash) ||
                    (localSnapshotHash != null && remoteAppSnapshotHash != null && localSnapshotHash != remoteAppSnapshotHash))) {
                // No common base means we cannot identify the winning edit; archive before the cloud-first import.
                port.preserveConflict(session.userId, existing, remote.revision)
            }

            val localBeatFile = existing?.beatFile?.takeIf { it.isFile && it.length() > 0 }
            val existingBeatHash = localBeatFile?.let(::sha256)
            val localBeatMatches = existingBeatHash?.let { it == remote.beatSha256 } ?: (remote.beatPath == null)
            val remoteSnapshotPath = if (appType == APP_REC) remote.recSnapshotPath else remote.startSnapshotPath
            val expectedSnapshotHash = remoteAppSnapshotHash
            val localSnapshotFile = existing?.snapshotFile?.takeIf { it.isFile && it.length() > 0 }
            // A pointer whose object disappeared must not block text or other projects.
            // If this phone has the same/different local bytes, repair the pointer below.
            val beatObjectMissing = storagePointerNeedsRepair(
                remote.beatPath, remote.beatSha256,
                remote.beatPath?.let { storageObjectExists(token, "zeno-private", it) } ?: false,
            )
            val snapshotObjectMissing = storagePointerNeedsRepair(
                remoteSnapshotPath, expectedSnapshotHash,
                remoteSnapshotPath?.let { storageObjectExists(token, "zeno-private", it) } ?: false,
            )
            val shouldApplyCommon = existing == null || localSharedHash != remote.sharedHash || !localBeatMatches
            val shouldApplyAppSnapshot = remoteAppSnapshotHash != null &&
                (existing == null || localSnapshotHash != remoteAppSnapshotHash)
            var beat: File? = null
            var snapshot: File? = null
            var appliedRemote = false
            var missingBeat = beatObjectMissing
            var missingSnapshot = snapshotObjectMissing
            if (shouldApplyCommon || shouldApplyAppSnapshot) {
                // Do not download a beat already present byte-for-byte on this phone.
                if (!beatObjectMissing && remote.beatPath != null && !localBeatMatches) {
                    beat = try {
                        downloadStorage(token, "zeno-private", remote.beatPath, remote.beatSha256)
                    } catch (e: MissingStorageObjectException) {
                        missingBeat = true; null
                    }
                }
                if (!snapshotObjectMissing && shouldApplyAppSnapshot && remoteSnapshotPath != null) {
                    snapshot = try {
                        downloadStorage(token, "zeno-private", remoteSnapshotPath, expectedSnapshotHash)
                    } catch (e: MissingStorageObjectException) {
                        missingSnapshot = true; null
                    }
                }
                try {
                    // Null asset + non-null remote path preserves any local beat/voci in both ports.
                    port.applyRemote(session.userId, remote, beat, snapshot)
                    appliedRemote = true
                    downloaded++
                } finally {
                    beat?.delete()
                    snapshot?.delete()
                }
            }

            var effectiveRevision = remote.revision
            var effectiveSharedHash = remote.sharedHash
            var effectiveSnapshotHash = remoteAppSnapshotHash
            if (missingBeat) {
                // A held conflict branch must not replace the cloud winner
                // just because the winner's beat object is missing.
                val beatIsHeldBranch = existingBeatHash != null && existingBeatHash != remote.beatSha256 &&
                    prior.heldSharedHash != null && localSharedHash == prior.heldSharedHash
                if (localBeatFile != null && existingBeatHash != null && !beatIsHeldBranch) {
                    runCatching {
                        if (existing != null && existingBeatHash != remote.beatSha256) {
                            port.preserveConflict(session.userId, existing, remote.revision)
                        }
                        // Canonical path: uploadStorage derives the manifest
                        // path itself for large beats.
                        val desiredPath = "${session.userId}/${remote.id}/shared/beat-$existingBeatHash.bin"
                        val storedPath = uploadStorage(
                            token, "zeno-private", desiredPath, localBeatFile, "application/octet-stream",
                        )
                        if (storedPath != remote.beatPath || existingBeatHash != remote.beatSha256) {
                            val repairedHash = sha256(
                                listOf(normalizedTitle(remote.title), remote.sharedText, remote.beatName, existingBeatHash)
                                    .joinToString("\u001F")
                            )
                            val repaired = commit(
                                token, session.userId, remote.id, effectiveRevision,
                                stableOperationId(session.userId, remote.id, effectiveRevision, appType,
                                    "repair-beat:$repairedHash", effectiveSnapshotHash.orEmpty(), false),
                                appType, remote.title, remote.sharedText, remote.beatName,
                                storedPath, existingBeatHash, null, null, repairedHash,
                                updateShared = false, updateBeat = true, clearBeat = false,
                                conflictOnly = false, deleted = false,
                            )
                            effectiveRevision = repaired.first
                            effectiveSharedHash = repaired.third ?: repairedHash
                        }
                        infoMessages += "Beat di “${remote.title}” rimesso nel cloud."
                    }.onFailure {
                        if (isFatalSyncError(it)) throw it
                        warningMessages += "Beat di “${remote.title}” è sul telefono, ma non è ancora tornato nel cloud. ${friendlySyncError(it)}"
                    }
                } else {
                    warningMessages += "Il beat di “${remote.title}” manca nel cloud e non è su questo telefono. Apri l'altra app Zeno e sincronizza da lì: il testo è salvo."
                }
            }
            if (missingSnapshot) {
                val snapshotIsHeldBranch = localSnapshotHash != null &&
                    localSnapshotHash != expectedSnapshotHash &&
                    prior.heldSnapshotHash != null && localSnapshotHash == prior.heldSnapshotHash
                if (localSnapshotFile != null && localSnapshotHash != null && !snapshotIsHeldBranch) {
                    runCatching {
                        if (existing != null && localSnapshotHash != expectedSnapshotHash) {
                            port.preserveConflict(session.userId, existing, remote.revision)
                        }
                        val desiredPath = "${session.userId}/${remote.id}/$appType/snapshot-$localSnapshotHash.zip"
                        val storedPath = uploadStorage(
                            token, "zeno-private", desiredPath, localSnapshotFile, "application/zip",
                        )
                        if (storedPath != remoteSnapshotPath || localSnapshotHash != expectedSnapshotHash) {
                            val repaired = commit(
                                token, session.userId, remote.id, effectiveRevision,
                                stableOperationId(session.userId, remote.id, effectiveRevision, appType,
                                    "repair-snapshot:$effectiveSharedHash", localSnapshotHash, false),
                                appType, remote.title, remote.sharedText, remote.beatName,
                                null, null, storedPath, localSnapshotHash, effectiveSharedHash,
                                updateShared = false, updateBeat = false, clearBeat = false,
                                conflictOnly = false, deleted = false,
                            )
                            effectiveRevision = repaired.first
                            effectiveSharedHash = repaired.third ?: effectiveSharedHash
                            effectiveSnapshotHash = localSnapshotHash
                        }
                        infoMessages += if (appType == APP_REC)
                            "Voci di “${remote.title}” rimesse nel cloud."
                        else "Dati di “${remote.title}” rimessi nel cloud."
                    }.onFailure {
                        if (isFatalSyncError(it)) throw it
                        warningMessages += "Dati di “${remote.title}” sono sul telefono, ma non sono ancora tornati nel cloud. ${friendlySyncError(it)}"
                    }
                } else {
                    warningMessages += if (appType == APP_REC)
                        "Le voci di “${remote.title}” mancano nel cloud e non sono su questo telefono: il testo è salvo."
                    else "I dati di “${remote.title}” mancano nel cloud e non sono su questo telefono: il testo è salvo."
                }
            }
            // Re-key held branches to the post-apply local hashes: clearing
            // them here would let a preserved losing branch look like a new
            // edit next sync and be promoted over the cloud winner.
            val preservedBeatHash = if (appliedRemote && beat == null && localBeatFile != null &&
                existingBeatHash != null &&
                !shouldClearLocalBeat(remote.beatPath, remote.beatName, remote.beatSha256)
            ) existingBeatHash else null
            state.set(
                session.userId, remote.id, effectiveRevision, effectiveSharedHash, effectiveSnapshotHash,
                heldSharedHash = rekeyedHeldSharedHash(
                    prior.heldSharedHash, localSharedHash, appliedRemote, preservedBeatHash,
                    remote.title, remote.sharedText, remote.beatName, effectiveSharedHash,
                ),
                heldSnapshotHash = rekeyedHeldSnapshotHash(
                    prior.heldSnapshotHash, localSnapshotHash,
                    snapshotApplied = appliedRemote && snapshot != null,
                    effectiveSnapshotHash = effectiveSnapshotHash,
                ),
            )
            break@downloadLoop
          } catch (e: Exception) {
            if (isFatalSyncError(e)) throw e
            downloadAttempt++
            if (downloadAttempt < syncProjectMaxAttempts(e)) {
                Thread.sleep(1_000L * downloadAttempt)
                continue@downloadLoop
            }
            warningMessages += "\u201C${remote.title}\u201D non è ancora aggiornato. Sul telefono è salvo. ${friendlySyncError(e)}"
            break@downloadLoop
          }
          }
        }

        // Snapshot ZIPs are per-sync staging copies of the voice lanes: never
        // leave one behind per project per sync in the cache directory.
        local.forEach { runCatching { it.snapshotFile.delete() } }
        val lines = syncResultLines(
            uploaded, downloaded, conflicts, tombstonesSent, infoMessages, warningMessages,
        )
        return Result(
            uploaded, downloaded, conflicts, tombstonesSent,
            lines.joinToString(" ") { it.text },
            // Unique warning lines: a retried repair must not inflate the count.
            warningMessages.size,
            lines,
            syncLinesSeverity(lines),
        )
    }

    private fun isFatalSyncError(e: Throwable): Boolean {
        val raw = e.message.orEmpty()
        // PERMISSION (RLS body inside an HTTP 400) is per-project, not fatal:
        // other projects can still sync and the retry may skip the object.
        return classifySyncError(e) == SyncErrorKind.AUTH ||
            raw.contains("UnknownHost", true) || raw.contains("Unable to resolve host", true) ||
            raw.contains("Accedi di nuovo con Google", true) ||
            raw.contains("Nessuna connessione", true)
    }

    private fun normalizedTitle(title: String): String = normalizedSyncTitle(title)

    private fun stableOperationId(userId: String, projectId: String, baseRevision: Long,
                                  sourceApp: String, sharedHash: String, snapshotHash: String,
                                  deleted: Boolean): String = UUID.nameUUIDFromBytes(
        "$userId|$projectId|$baseRevision|$sourceApp|$sharedHash|$snapshotHash|$deleted".toByteArray(Charsets.UTF_8)
    ).toString()

    private fun fetchProjects(token: String): List<RemoteProject> {
        // PostgREST caps a response (1000 rows by default): page through every
        // project instead of silently never seeing the ones past the cap.
        val pageSize = 500
        val all = mutableListOf<RemoteProject>()
        var offset = 0
        while (true) {
            val raw = request(
                "/rest/v1/zeno_projects?select=*&order=updated_at.asc,id.asc&limit=$pageSize&offset=$offset",
                "GET", token = token,
            )
            val array = JSONArray(String(raw, Charsets.UTF_8))
            for (i in 0 until array.length()) {
                runCatching { array.getJSONObject(i).toRemote() }.getOrNull()?.let { all += it }
            }
            if (array.length() < pageSize) break
            offset += pageSize
        }
        return all
    }

    private fun JSONObject.cleanNullableString(key: String, fallback: String = ""): String =
        if (isNull(key)) fallback else optString(key, fallback)
            .takeUnless { it.isBlank() || it.equals("null", ignoreCase = true) }
            ?.trim()?.let { it } ?: fallback

    private fun JSONObject.toRemote() = RemoteProject(
        id = getString("id"), title = cleanNullableString("title", "Nuovo progetto"),
        sharedText = cleanNullableString("shared_text"), beatName = cleanNullableString("beat_name"),
        beatPath = cleanNullableString("beat_path").takeIf { it.isNotBlank() },
        beatSha256 = cleanNullableString("beat_sha256").takeIf { it.isNotBlank() },
        recSnapshotPath = cleanNullableString("rec_snapshot_path").takeIf { it.isNotBlank() },
        recSnapshotSha256 = cleanNullableString("rec_snapshot_sha256").takeIf { it.isNotBlank() },
        startSnapshotPath = cleanNullableString("start_snapshot_path").takeIf { it.isNotBlank() },
        startSnapshotSha256 = cleanNullableString("start_snapshot_sha256").takeIf { it.isNotBlank() },
        sharedHash = cleanNullableString("shared_hash"), revision = optLong("revision", 0),
        deleted = optBoolean("is_deleted", false), updatedAt = cleanNullableString("updated_at"),
    )

    /**
     * Commit with automatic retry. Transient/duplicate-key failures are
     * retried inside request() (the deterministic operation_id makes the
     * RPC idempotent). A validation rejection is retried once with no
     * storage pointers: the server keeps the current head lanes, so a
     * poisoned legacy pointer can never block the project forever.
     */
    private fun commit(

        token: String, userId: String, projectId: String, baseRevision: Long, operationId: String,
        sourceApp: String, title: String, text: String, beatName: String,
        beatPath: String?, beatHash: String?, snapshotPath: String?, snapshotHash: String?,
        sharedHash: String, updateShared: Boolean, updateBeat: Boolean, clearBeat: Boolean,
        conflictOnly: Boolean, deleted: Boolean,
    ): Triple<Long, Boolean, String?> {
        return try {
            commitOnce(token, userId, projectId, baseRevision, operationId, sourceApp, title, text, beatName, beatPath, beatHash, snapshotPath, snapshotHash, sharedHash, updateShared, updateBeat, clearBeat, conflictOnly, deleted)
        } catch (e: Exception) {
            if (classifySyncError(e) != SyncErrorKind.VALIDATION ||
                (beatPath == null && snapshotPath == null)) throw e
            commitOnce(token, userId, projectId, baseRevision, operationId, sourceApp, title, text, beatName, null, null, null, null, sharedHash, updateShared, updateBeat, clearBeat, conflictOnly, deleted)
        }
    }

    private fun commitOnce(
        token: String, userId: String, projectId: String, baseRevision: Long, operationId: String,
        sourceApp: String, title: String, text: String, beatName: String,
        beatPath: String?, beatHash: String?, snapshotPath: String?, snapshotHash: String?,
        sharedHash: String, updateShared: Boolean, updateBeat: Boolean, clearBeat: Boolean,
        conflictOnly: Boolean, deleted: Boolean,
    ): Triple<Long, Boolean, String?> {
        // Never send an unpaired or out-of-prefix pointer: the RPC rejects
        // it (HTTP 400) and the whole project would stay unsyncable forever,
        // because the same legacy head pointer is echoed on every retry.
        // No pointer = keep the current head lane instead of erroring.
        val (pairedBeatPath, pairedBeatHash) = sanitizedStoragePointer(
            beatPath, beatHash, "$userId/$projectId/shared/",
        )
        val (pairedSnapshotPath, pairedSnapshotHash) = sanitizedStoragePointer(
            snapshotPath, snapshotHash, "$userId/$projectId/$sourceApp/",
        )
        val body = JSONObject()
            .put("p_project_id", projectId).put("p_base_revision", baseRevision)
            .put("p_operation_id", operationId).put("p_device_id", deviceId())
            .put("p_source_app", sourceApp).put("p_title", normalizedTitle(title))
            .put("p_shared_text", text).put("p_beat_name", beatName)
            .put("p_beat_path", pairedBeatPath ?: JSONObject.NULL).put("p_beat_sha256", pairedBeatHash ?: JSONObject.NULL)
            .put("p_snapshot_path", pairedSnapshotPath ?: JSONObject.NULL).put("p_snapshot_sha256", pairedSnapshotHash ?: JSONObject.NULL)
            .put("p_shared_hash", sharedHash).put("p_update_shared", updateShared)
            .put("p_update_beat", updateBeat).put("p_clear_beat", clearBeat)
            .put("p_conflict_only", conflictOnly).put("p_is_deleted", deleted)
        val response = request("/rest/v1/rpc/zeno_commit_project_version", "POST", token, body)
        val result = JSONObject(String(response, Charsets.UTF_8))
        return Triple(
            result.optLong("revision", baseRevision + 1),
            result.optBoolean("conflict", false),
            result.optString("shared_hash").takeIf { it.isNotBlank() },
        )
    }

    /**
     * Supabase Free limits a single object to 50 MB. Large project snapshots are split into
     * immutable 16 MiB content-addressed chunks and a small JSON manifest. This keeps uploads
     * resumable/idempotent at object level without changing the app's project format.
     * The overall Free Storage quota is still finite; see the report.
     */
    private fun uploadStorage(token: String, bucket: String, path: String, file: File, mime: String): String {
        require(file.isFile && file.length() > 0) { "File sync non valido." }
        require(file.length() <= MAX_PROJECT_ASSET_BYTES) { "File troppo grande per la quota di sincronizzazione supportata." }
        val fullHash = sha256(file)
        if (file.length() <= CHUNK_BYTES) {
            uploadSingleObject(token, bucket, path, file, mime, fullHash)
            return path
        }

        val parent = path.substringBeforeLast('/', "")
        val chunkDir = if (parent.isBlank()) "chunks" else "$parent/chunks"
        val chunks = JSONArray()
        var index = 0
        FileInputStream(file).use { input ->
            while (true) {
                val chunk = File(cacheDir, "chunk-${UUID.randomUUID()}.part")
                var written = 0L
                FileOutputStream(chunk).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (written < CHUNK_BYTES) {
                        val wanted = minOf(buffer.size.toLong(), CHUNK_BYTES - written).toInt()
                        val read = input.read(buffer, 0, wanted)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        written += read
                    }
                    output.fd.sync()
                }
                if (written == 0L) { chunk.delete(); break }
                val chunkHash = sha256(chunk)
                val chunkPath = "$chunkDir/$chunkHash.part"
                try {
                    uploadSingleObject(token, bucket, chunkPath, chunk, "application/octet-stream", chunkHash)
                } finally { chunk.delete() }
                chunks.put(JSONObject().put("path", chunkPath).put("size_bytes", written).put("sha256", chunkHash))
                index++
            }
        }
        require(index > 0) { "Il file non contiene dati sincronizzabili." }
        val manifest = JSONObject()
            .put("format", "zeno-chunks-v1")
            .put("size_bytes", file.length())
            .put("sha256", fullHash)
            .put("chunks", chunks)
        val manifestFile = File(cacheDir, "manifest-${UUID.randomUUID()}.json")
        manifestFile.writeText(manifest.toString(), Charsets.UTF_8)
        val manifestPath = path.substringBeforeLast('.') + ".manifest.json"
        try {
            uploadSingleObject(token, bucket, manifestPath, manifestFile, "application/json", fullHash)
        } finally { manifestFile.delete() }
        return manifestPath
    }

    private val storageExistsCache = mutableMapOf<String, Boolean>()

    private fun storageObjectExists(token: String, bucket: String, path: String): Boolean {
        // Unknown answer = assume present: never report a beat as missing
        // (and never re-upload over it) on a transient info-endpoint error.
        return storageObjectExistsOrNull(token, bucket, path) ?: true
    }

    /** Definitive existence only: true/false, or null when Storage did not answer clearly. */
    private fun storageObjectExistsOrNull(token: String, bucket: String, path: String): Boolean? {
        storageExistsCache[path]?.let { return it }
        val result = storageObjectExistsUncached(token, bucket, path) ?: return null
        storageExistsCache[path] = result
        return result
    }

    /** True/false only on a definitive answer; null = unknown, assume present. */
    private fun storageObjectExistsUncached(token: String, bucket: String, path: String): Boolean? {
        val encoded = path.split('/').joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
        val conn = (URL(auth.projectUrl("storage/v1/object/info/$bucket/$encoded")).openConnection() as HttpURLConnection).apply {
            // GET is the documented info route. The old HEAD could be answered
            // 400, which was then misread as "object missing".
            requestMethod = "GET"; connectTimeout = 20_000; readTimeout = 30_000
            setRequestProperty("apikey", auth.publicKey()); setRequestProperty("Authorization", "Bearer $token")
        }
        return try {
            when (conn.responseCode) {
                in 200..299 -> { conn.inputStream?.readBytes(); true }
                400, 404 -> {
                    val err = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                    if (err.contains("Object not found", true) || err.contains("not_found", true) ||
                        err.contains("NoSuchKey", true)) false else null
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        } finally { conn.disconnect() }
    }

    private fun uploadSingleObject(
        token: String, bucket: String, path: String, file: File, mime: String,
        expectedSha256: String? = null,
    ) {
        // Content-addressed name: if the object is already there it holds
        // the same bytes. Re-uploading it anyway was the fragile step:
        // upsert-over-existing can be rejected (409 Duplicate, or an RLS
        // update denial when only the insert policy is live) even though
        // the file is safely in the cloud. The conflict-archive upload and
        // the main upload of the same project hit this in a single sync.
        if (expectedSha256 != null && isContentAddressedPath(path, expectedSha256) &&
            storageObjectExistsOrNull(token, bucket, path) == true) {
            return
        }
        storageExistsCache.remove(path)
        val mimeOptions = storageMimeFallbacks(mime)
        for ((index, mimeOption) in mimeOptions.withIndex()) {
            try {
                uploadSingleObjectOnce(token, bucket, path, file, mimeOption)
                break
            } catch (e: Exception) {
                when (classifySyncError(e)) {
                    // Bucket MIME restriction: same bytes under another label.
                    SyncErrorKind.MIME -> if (index == mimeOptions.lastIndex) throw e
                    // Already there (409) or update denied by RLS while the
                    // object exists: the bytes are in the cloud, proceed.
                    SyncErrorKind.DUPLICATE, SyncErrorKind.PERMISSION -> {
                        storageExistsCache.remove(path)
                        if (storageObjectExistsOrNull(token, bucket, path) == true) {
                            storageExistsCache[path] = true
                            return
                        }
                        throw e
                    }
                    else -> throw e
                }
            }
        }
        // Never let a database commit point at an object Storage did not retain.
        storageExistsCache.remove(path)
        if (!storageObjectExists(token, bucket, path)) {
            uploadSingleObjectOnce(token, bucket, path, file, mime)
            storageExistsCache.remove(path)
            check(storageObjectExists(token, bucket, path)) {
                "Caricamento cloud non confermato. Il progetto sul telefono è conservato: riprova."
            }
        }
    }

    private fun isRetryable(error: Throwable): Boolean =
        classifySyncError(error) == SyncErrorKind.TRANSIENT

    private fun uploadSingleObjectOnce(token: String, bucket: String, path: String, file: File, mime: String) {
        var lastError: Exception? = null
        for (attempt in 0..2) {
            try {
                uploadSingleObjectAttempt(token, bucket, path, file, mime)
                return
            } catch (e: Exception) {
                lastError = e
                if (!isRetryable(e) || attempt == 2) throw e
                Thread.sleep(1_000L * (attempt + 1))
            }
        }
        throw lastError ?: IllegalStateException("Upload Supabase HTTP 500")
    }

    private fun uploadSingleObjectAttempt(token: String, bucket: String, path: String, file: File, mime: String) {
        val encoded = path.split('/').joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
        val conn = (URL(auth.projectUrl("storage/v1/object/$bucket/$encoded")).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; doOutput = true; connectTimeout = 30_000; readTimeout = 120_000
            // Fixed length: chunked transfer encoding is rejected by some
            // Storage setups and surfaced only as a generic sync failure.
            setFixedLengthStreamingMode(file.length())
            setRequestProperty("apikey", auth.publicKey()); setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Content-Type", mime); setRequestProperty("x-upsert", "true")
        }
        try {
            FileInputStream(file).use { input -> conn.outputStream.use { output -> input.copyTo(output, 64 * 1024) } }
            val status = conn.responseCode
            if (status !in 200..299) {
                val err = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                throw IllegalStateException("Upload Supabase HTTP $status: ${err.take(400)}")
            }
            conn.inputStream?.readBytes()
        } finally { conn.disconnect() }
    }

    private fun downloadStorage(token: String, bucket: String, path: String, expectedHash: String?): File {
        val downloaded = downloadSingleObject(token, bucket, path)
        var assembled: File? = null
        try {
            val result = if (path.endsWith(".manifest.json")) {
                val manifest = JSONObject(downloaded.readText(Charsets.UTF_8))
                require(manifest.optString("format") == "zeno-chunks-v1") { "Manifest sync non riconosciuto." }
                val totalSize = manifest.optLong("size_bytes", -1L)
                require(totalSize in 1..MAX_PROJECT_ASSET_BYTES) { "Dimensione snapshot cloud non valida." }
                val chunks = manifest.optJSONArray("chunks") ?: throw IllegalStateException("Manifest senza chunk.")
                require(chunks.length() in 1..MAX_CHUNKS) { "Numero chunk non valido." }
                val parent = path.substringBeforeLast('/', "")
                val allowedPrefix = if (parent.isBlank()) "chunks/" else "$parent/chunks/"
                val out = File(cacheDir, "assembled-${UUID.randomUUID()}.bin")
                assembled = out
                var actualSize = 0L
                try {
                    FileOutputStream(out).use { output ->
                        for (i in 0 until chunks.length()) {
                            val entry = chunks.getJSONObject(i)
                            val chunkPath = entry.getString("path")
                            require(chunkPath.startsWith(allowedPrefix) && !chunkPath.split('/').any { it == ".." }) {
                                "Percorso chunk non valido."
                            }
                            val chunk = downloadSingleObject(token, bucket, chunkPath)
                            try {
                                val declaredSize = entry.optLong("size_bytes", -1L)
                                val declaredHash = entry.optString("sha256")
                                require(declaredSize == chunk.length() && declaredHash == sha256(chunk)) {
                                    "Verifica integrità chunk non riuscita."
                                }
                                actualSize += chunk.length()
                                require(actualSize <= totalSize) { "Snapshot cloud oltre la dimensione dichiarata." }
                                FileInputStream(chunk).use { it.copyTo(output, 64 * 1024) }
                            } finally { chunk.delete() }
                        }
                        output.fd.sync()
                    }
                    require(actualSize == totalSize) { "Snapshot cloud incompleto." }
                    val manifestHash = manifest.optString("sha256")
                    require(manifestHash.isNotBlank() && sha256(out) == manifestHash) { "Hash snapshot non valido." }
                    out
                } catch (e: Exception) {
                    out.delete()
                    assembled = null
                    throw e
                }
            } else downloaded

            if (!expectedHash.isNullOrBlank() && sha256(result) != expectedHash) {
                throw IllegalStateException("Verifica del file cloud non riuscita: download scartato, dati locali conservati.")
            }
            // The old finally deleted a non-manifest result before applyRemote could read it.
            if (result !== downloaded) downloaded.delete()
            return result
        } catch (e: Exception) {
            assembled?.delete()
            downloaded.delete()
            throw e
        }
    }

    private fun downloadSingleObject(token: String, bucket: String, path: String): File {
        var lastError: Exception? = null
        for (attempt in 0..2) {
            try {
                return downloadSingleObjectAttempt(token, bucket, path)
            } catch (e: MissingStorageObjectException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                if (!isRetryable(e) || attempt == 2) throw e
                Thread.sleep(1_000L * (attempt + 1))
            }
        }
        throw lastError ?: IllegalStateException("Download Supabase HTTP 500")
    }

    private fun downloadSingleObjectAttempt(token: String, bucket: String, path: String): File {
        val encoded = path.split('/').joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
        val conn = (URL(auth.projectUrl("storage/v1/object/authenticated/$bucket/$encoded")).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"; connectTimeout = 30_000; readTimeout = 120_000
            setRequestProperty("apikey", auth.publicKey()); setRequestProperty("Authorization", "Bearer $token")
        }
        try {
            val status = conn.responseCode
            if (status !in 200..299) {
                val err = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                if (status == 400 || status == 404 ||
                    err.contains("Object not found", true) || err.contains("NoSuchKey", true)) {
                    throw MissingStorageObjectException(path)
                }
                throw IllegalStateException("Download Supabase HTTP $status: ${err.take(300)}")
            }
            val out = File(cacheDir, "download-${UUID.randomUUID()}.bin")
            conn.inputStream.use { input -> FileOutputStream(out).use { output -> input.copyTo(output, 64 * 1024); output.fd.sync() } }
            return out
        } finally { conn.disconnect() }
    }

    private fun request(path: String, method: String, token: String, body: JSONObject? = null): ByteArray {
        // Safe to retry: GETs are reads and the commit RPC is idempotent
        // through its deterministic operation_id. A duplicate-key/unique
        // violation from a concurrent commit of the same project is also
        // retried: the re-run either finds the operation already recorded
        // or commits cleanly on the new head.
        var lastError: Exception? = null
        for (attempt in 0..3) {
            try {
                return requestAttempt(path, method, token, body)
            } catch (e: Exception) {
                lastError = e
                val kind = classifySyncError(e)
                if ((kind != SyncErrorKind.TRANSIENT && kind != SyncErrorKind.DUPLICATE) ||
                    attempt == 3) throw e
                Thread.sleep(800L * (attempt + 1))
            }
        }
        throw lastError ?: IllegalStateException("Supabase HTTP 500")
    }

    private fun requestAttempt(path: String, method: String, token: String, body: JSONObject? = null): ByteArray {
        val payload = body?.toString()?.toByteArray(Charsets.UTF_8)
        val conn = (URL(auth.projectUrl(path.removePrefix("/"))).openConnection() as HttpURLConnection).apply {
            requestMethod = method; connectTimeout = 20_000; readTimeout = 60_000
            setRequestProperty("apikey", auth.publicKey()); setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/json")
            if (payload != null) {
                doOutput = true; setFixedLengthStreamingMode(payload.size)
                setRequestProperty("Content-Type", "application/json")
            }
        }
        try {
            if (payload != null) conn.outputStream.use { it.write(payload) }
            val code = conn.responseCode; val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val result = stream?.readBytes() ?: ByteArray(0)
            if (code !in 200..299) throw IllegalStateException("Supabase HTTP $code: ${String(result).take(500)}")
            return result
        } finally { conn.disconnect() }
    }

    private fun deviceId(): String {
        val prefs = context.getSharedPreferences("zeno-sync-device", Context.MODE_PRIVATE)
        return prefs.getString("id", null) ?: UUID.randomUUID().toString().also { prefs.edit().putString("id", it).apply() }
    }

    companion object {
        private val processSyncLock = Any()
        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input -> val buffer = ByteArray(64 * 1024); while (true) { val n=input.read(buffer); if(n<0)break; digest.update(buffer,0,n) } }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
        fun sha256(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}

/** Deterministic ZIP: stable entry order and timestamps make content hashes repeatable. */
object StableSnapshot {
    fun zip(source: File, destination: File) {
        require(source.exists())
        destination.parentFile?.mkdirs()
        val files = if (source.isFile) listOf(source) else source.walkTopDown().filter { it.isFile }.sortedBy { it.relativeTo(source).invariantSeparatorsPath }.toList()
        ZipOutputStream(FileOutputStream(destination)).use { zip ->
            for (file in files) {
                val name = if (source.isFile) file.name else file.relativeTo(source).invariantSeparatorsPath
                val entry = ZipEntry(name).apply { time = 0L }
                zip.putNextEntry(entry); FileInputStream(file).use { it.copyTo(zip, 64 * 1024) }; zip.closeEntry()
            }
        }
    }
}
