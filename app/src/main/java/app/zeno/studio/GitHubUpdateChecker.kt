package app.zeno.studio

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Aggiornamento automatico ZENO da GitHub Releases (Adra02/zeno-studio),
 * stessa logica di `sedici/src/update.ts`:
 *
 *  - [check] legge /releases/latest, ignora draft/prerelease e tag non
 *    semver, accetta solo asset `studio.apk` (+ `studio.apk.sha256` se presente)
 *    scaricabili da github.com/Adra02/zeno-studio/releases/download/...
 *  - [download] scarica in filesDir/updates con progresso, verifica
 *    dimensione e SHA-256 (dal file .sha256 e/o dal digest GitHub, se
 *    presenti), poi package, versionCode più nuovo e stessa firma
 *    dell'app installata. Qualsiasi mismatch: file scartato, niente install.
 *  - [install] apre l'installer Android (ultimo tocco dell'utente: un'app
 *    non può installarsi in silenzio). Se manca il permesso "installa app
 *    sconosciute" apre le impostazioni giuste e ritorna NEEDS_PERMISSION.
 *
 * Throttle/snooze come prima: controllo all'avvio al massimo ogni 10 min,
 * al ritorno in primo piano ogni 30 min, "Più tardi" rimanda quella
 * versione di 24 ore (il download può comunque avvenire: si nasconde
 * solo l'avviso). Vedi [shouldCheck]/[snoozeVersion]/[isSnoozed].
 *
 * Chiamate di rete/disco BLOCCANTI: fuori dal main thread ([install] invece
 * va bene ovunque, lancia solo intent). Richiede nel manifest:
 * INTERNET, REQUEST_INSTALL_PACKAGES e il provider [ApkFileProvider]
 * (vedi README-DATA.md).
 */
data class StudioUpdateInfo(val versionName: String, val downloadUrl: String, val notes: String = "")

class GitHubUpdateChecker(context: Context) {

    private val executor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "studio-update").apply { isDaemon = true }
    }
    @Volatile private var lastRelease: ReleaseInfo? = null
    private val installInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Interfaccia UI: asincrono, null se nessun aggiornamento, offline,
     * controllo troppo recente (throttle) o versione rimandata con "Dopo".
     */
    fun checkForUpdate(
        force: Boolean = false,
        onResult: (StudioUpdateInfo?) -> Unit,
        onError: ((String) -> Unit)? = null,
    ) {
        executor.execute {
            var error: String? = null
            val info = try {
                if (!force && !shouldCheck(CheckReason.STARTUP)) {
                    null
                } else {
                    check().also { lastRelease = it }
                        ?.takeUnless { !force && isSnoozed(it.version) }
                        ?.let {
                            StudioUpdateInfo(
                                versionName = it.version,
                                downloadUrl = it.apkUrl,
                                notes = it.notes,
                            )
                        }
                }
            } catch (e: Exception) {
                // Controllo automatico: silenzio. Manuale: errore chiaro.
                error = "Controllo aggiornamenti non riuscito: " +
                    "controlla la connessione e riprova"
                null
            }
            // Callback sul thread principale: la UI aggiorna lo stato da li'.
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (error != null && onError != null) onError(error)
                else onResult(info)
            }
        }
    }

    /** Interfaccia UI: scarica, verifica e apre l'installer (o le impostazioni permesso). */
    fun downloadAndInstall(
        info: StudioUpdateInfo,
        onProgress: ((Int) -> Unit)? = null,
        onError: ((String) -> Unit)? = null,
    ) {
        // Doppio tocco su "Installa": un solo download/installer, mai due in coda.
        if (!installInFlight.compareAndSet(false, true)) return
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        executor.execute {
            try {
                val release = lastRelease?.takeIf { it.version == info.versionName }
                    ?: check().also { lastRelease = it }
                    ?: throw UpdateException("not_newer",
                        "Nessun aggiornamento disponibile: sei già aggiornato")
                val free = runCatching {
                    android.os.StatFs(appContext.filesDir.absolutePath)
                        .availableBytes
                }.getOrDefault(Long.MAX_VALUE)
                if (free < release.apkSize + 16L * 1024 * 1024) {
                    throw UpdateException("no_space",
                        "Memoria del telefono piena: libera spazio " +
                            "per scaricare l'aggiornamento")
                }
                val apk = download(release) { percent ->
                    main.post { onProgress?.invoke(percent) }
                }
                when (install(apk)) {
                    InstallResult.NEEDS_PERMISSION -> main.post {
                        onError?.invoke(
                            "Consenti l'installazione da Zeno Baby Studio " +
                                "nelle impostazioni aperte, poi tocca " +
                                "di nuovo Aggiorna")
                    }
                    InstallResult.INSTALLER_OPENED -> main.post {
                        onProgress?.invoke(100)
                    }
                }
            } catch (e: Exception) {
                // Mai silenzio dopo un tocco su Aggiorna: errore chiaro.
                val text = (e as? UpdateException)?.message
                    ?: "Aggiornamento non riuscito: controlla la " +
                        "connessione e riprova"
                main.post { onError?.invoke(text) }
            } finally {
                installInFlight.set(false)
            }
        }
    }

    fun snooze(versionName: String) = snoozeVersion(versionName)


    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("studio-update", Context.MODE_PRIVATE)

    class UpdateException(val code: String, message: String) : Exception(message)

    data class ReleaseInfo(
        val version: String,
        val tag: String,
        val apkUrl: String,
        val apkSize: Long,
        /** SHA-256 dal campo digest GitHub, se presente. */
        val apkSha256: String? = null,
        /** URL asset studio.apk.sha256, se presente nella release. */
        val checksumUrl: String? = null,
        val publishedAt: String? = null,
        val notes: String = "",
    )

    enum class InstallResult { INSTALLER_OPENED, NEEDS_PERMISSION }

    /** Versione installata (versionName, versionCode) dal PackageManager. */
    fun currentVersion(): Pair<String, Long> {
        val info = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode
            else @Suppress("DEPRECATION") info.versionCode.toLong()
        return (info.versionName ?: "0.0.0") to code
    }

    fun canInstall(): Boolean =
        Build.VERSION.SDK_INT < 26 || appContext.packageManager.canRequestPackageInstalls()

    // -------------------------------------------------------------- check

    /**
     * Controlla l'ultima release. Ritorna le info solo se è più nuova della
     * versione installata, altrimenti null. Errori di rete/rate-limit:
     * eccezione [UpdateException] code "check_failed" (il chiamante in
     * genere la ignora in silenzio e riprova al prossimo giro).
     * Aggiorna il timestamp per [shouldCheck] solo a risposta valida.
     */
    fun check(): ReleaseInfo? {
        val json = try {
            val conn = open(API_URL, accept = "application/vnd.github+json")
            val status = conn.responseCode
            val text = readCapped(
                if (status in 200..299) conn.inputStream else conn.errorStream,
                1_000_000,
            )
            conn.disconnect()
            if (status !in 200..299) throw UpdateException("check_failed", "GitHub non disponibile ($status)")
            JSONObject(text)
        } catch (e: UpdateException) {
            throw e
        } catch (e: Exception) {
            throw UpdateException("check_failed", "Controllo aggiornamenti non riuscito: ${e.message}")
        }
        prefs.edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()
        val release = parseLatestRelease(json) ?: return null
        return if (isNewerVersion(release.version, currentVersion().first)) release else null
    }

    enum class CheckReason { STARTUP, INTERVAL, VISIBLE, MANUAL }

    /** Throttle anti rate-limit GitHub (60/ora/IP), come update.ts. */
    fun shouldCheck(reason: CheckReason): Boolean {
        val last = prefs.getLong(KEY_LAST_CHECK, 0)
        if (reason == CheckReason.MANUAL || reason == CheckReason.INTERVAL || last <= 0) return true
        val throttle = if (reason == CheckReason.STARTUP) STARTUP_THROTTLE_MS else VISIBLE_THROTTLE_MS
        return System.currentTimeMillis() - last >= throttle
    }

    /** "Più tardi": nasconde l'avviso per questa versione (o più vecchie) 24 ore. */
    fun snoozeVersion(version: String) {
        prefs.edit().putString(KEY_SNOOZE_VERSION, version)
            .putLong(KEY_SNOOZE_UNTIL, System.currentTimeMillis() + SNOOZE_MS).apply()
    }

    fun isSnoozed(version: String): Boolean {
        val snoozedVersion = prefs.getString(KEY_SNOOZE_VERSION, null) ?: return false
        if (System.currentTimeMillis() >= prefs.getLong(KEY_SNOOZE_UNTIL, 0)) return false
        val cmp = compareSemver(version, snoozedVersion) ?: return false
        return cmp <= 0
    }

    fun clearSnooze() {
        prefs.edit().remove(KEY_SNOOZE_VERSION).remove(KEY_SNOOZE_UNTIL).apply()
    }

    // ----------------------------------------------------------- download

    /**
     * Scarica e verifica l'APK. Ritorna il file pronto per [install].
     * Se un APK già scaricato e verificato per la stessa versione esiste,
     * lo riusa senza riscaricare. [onProgress] percento 0..100 (thread chiamante).
     * Lancia [UpdateException] con code: download_failed, size_mismatch,
     * checksum_mismatch, package_mismatch, not_newer, signature_mismatch.
     */
    fun download(release: ReleaseInfo, onProgress: (percent: Int) -> Unit = {}): File {
        val dir = File(appContext.filesDir, "updates").apply { mkdirs() }
        // Via APK di versioni vecchie: non accumulare file da 11 MB a ogni aggiornamento.
        runCatching {
            dir.listFiles()?.forEach { f ->
                if (f.name != "studio-${release.version}.apk") f.delete()
            }
        }
        val dest = File(dir, "studio-${release.version}.apk")
        if (dest.isFile && dest.length() == release.apkSize) {
            val hashOk = release.apkSha256 == null ||
                sha256Of(dest) == release.apkSha256
            if (hashOk) {
                runCatching { verifyApk(dest) }.onSuccess {
                    onProgress(100); return dest
                }
            }
            dest.delete()
        }

        // SHA-256 atteso: file .sha256 se presente, altrimenti digest GitHub.
        // Se ci sono entrambi devono coincidere.
        var expectedSha = release.apkSha256
        if (release.checksumUrl != null) {
            val fromFile = parseChecksumFile(fetchText(release.checksumUrl))
                ?: throw UpdateException("checksum_mismatch",
                    "File di controllo integrità non valido: aggiornamento scartato.")
            if (expectedSha != null && expectedSha != fromFile)
                throw UpdateException("checksum_mismatch",
                    "Controlli di integrità discordanti: aggiornamento scartato.")
            expectedSha = fromFile
        }

        val part = File(dir, dest.name + ".part")
        try {
            val conn = open(release.apkUrl)
            val status = conn.responseCode
            if (status !in 200..299) {
                conn.disconnect()
                throw UpdateException("download_failed", "Download aggiornamento non riuscito ($status)")
            }
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            var lastPercent = -1
            conn.inputStream.use { input ->
                FileOutputStream(part).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        // Oltre la dimensione dichiarata: stop subito, niente disco pieno.
                        if (total > release.apkSize) {
                            throw UpdateException("size_mismatch", "Download aggiornamento non valido: lo scarto.")
                        }
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        if (release.apkSize > 0) {
                            val pct = (total * 100 / release.apkSize).toInt().coerceIn(0, 100)
                            if (pct != lastPercent) { lastPercent = pct; onProgress(pct) }
                        }
                    }
                    out.fd.sync()
                }
            }
            conn.disconnect()
            if (total != release.apkSize)
                throw UpdateException("size_mismatch", "Download incompleto: riproverò da solo più tardi.")
            if (expectedSha != null) {
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                if (actual != expectedSha)
                    throw UpdateException("checksum_mismatch",
                        "Il file scaricato non supera il controllo di integrità: lo scarto e riproverò più tardi.")
            }
            if (dest.exists()) dest.delete()
            if (!part.renameTo(dest)) { part.copyTo(dest, overwrite = true); part.delete() }
        } catch (e: Exception) {
            part.delete()
            if (e is UpdateException) throw e
            throw UpdateException("download_failed",
                "Download dell’aggiornamento non riuscito: riproverò da solo più tardi.")
        }

        try {
            verifyApk(dest)
        } catch (e: UpdateException) {
            dest.delete()
            throw e
        }
        onProgress(100)
        return dest
    }

    /** Package uguale, versionCode più nuovo, stessa firma dell'installata. */
    private fun verifyApk(apk: File) {
        val pm = appContext.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28)
            PackageManager.GET_SIGNING_CERTIFICATES else @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
        val archive = pm.getPackageArchiveInfo(apk.absolutePath, flags)
            ?: throw UpdateException("package_mismatch", "Il file scaricato non è Zeno Baby Studio: non lo installo.")
        if (archive.packageName != appContext.packageName)
            throw UpdateException("package_mismatch", "Il file scaricato non è Zeno Baby Studio: non lo installo.")
        val archiveCode = if (Build.VERSION.SDK_INT >= 28) archive.longVersionCode
            else @Suppress("DEPRECATION") archive.versionCode.toLong()
        if (archiveCode <= currentVersion().second)
            throw UpdateException("not_newer",
                "Il file scaricato non è più nuovo di Zeno Baby Studio installata: non serve installarlo.")
        val installed = pm.getPackageInfo(appContext.packageName, flags)
        if (signaturesOf(archive) != signaturesOf(installed) || signaturesOf(archive).isEmpty())
            throw UpdateException("signature_mismatch",
                "Questo aggiornamento non ha la stessa firma di Zeno Baby Studio installata: per sicurezza non lo installo. Progetti e dati restano come sono.")
    }

    private fun signaturesOf(info: android.content.pm.PackageInfo): Set<String> {
        @Suppress("DEPRECATION")
        val sigs = if (Build.VERSION.SDK_INT >= 28)
            info.signingInfo?.apkContentsSigners?.toList() ?: emptyList()
        else info.signatures?.toList() ?: emptyList()
        return sigs.map { sig ->
            MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    // ------------------------------------------------------------ install

    /**
     * Apre l'installer Android per [apk] (già verificato da [download]).
     * Se manca il permesso "installa app sconosciute" apre la schermata
     * impostazioni di ZENO e ritorna NEEDS_PERMISSION: dopo il consenso,
     * richiamare [install].
     */
    fun install(apk: File): InstallResult {
        require(apk.isFile) { "APK aggiornamento non trovato" }
        if (!canInstall()) {
            val settings = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${appContext.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            appContext.startActivity(settings)
            return InstallResult.NEEDS_PERMISSION
        }
        val uri = Uri.Builder()
            .scheme("content")
            .authority(ApkFileProvider.authority(appContext))
            .appendPath(apk.name)
            .build()
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        appContext.startActivity(intent)
        return InstallResult.INSTALLER_OPENED
    }

    // ------------------------------------------------------------ interno

    private fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Legge al massimo [maxChars] caratteri: risposte enormi non devono riempire la RAM. */
    private fun readCapped(stream: java.io.InputStream?, maxChars: Int): String {
        if (stream == null) return ""
        return stream.bufferedReader(Charsets.UTF_8).use { reader ->
            val out = StringBuilder()
            val buf = CharArray(4096)
            while (out.length < maxChars) {
                val n = reader.read(buf, 0, minOf(buf.size, maxChars - out.length))
                if (n < 0) break
                out.append(buf, 0, n)
            }
            out.toString()
        }
    }

    private fun fetchText(url: String): String {
        val conn = open(url)
        val status = conn.responseCode
        // Il file .sha256 è una riga: oltre 4 KB è spazzatura.
        val text = readCapped(
            if (status in 200..299) conn.inputStream else conn.errorStream, 4096,
        )
        conn.disconnect()
        if (status !in 200..299)
            throw UpdateException("download_failed", "Download aggiornamento non riuscito ($status)")
        return text
    }

    private fun open(url: String, accept: String? = null): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 30_000
            readTimeout = 180_000
            useCaches = false
            setRequestProperty("User-Agent", "ZenoBabyStudio-Android")
            if (accept != null) setRequestProperty("Accept", accept)
        }

    companion object {
        const val REPO = "Adra02/zeno-studio"
        const val API_URL = "https://api.github.com/repos/$REPO/releases/latest"
        const val CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000
        private const val STARTUP_THROTTLE_MS = 10L * 60 * 1000
        private const val VISIBLE_THROTTLE_MS = 30L * 60 * 1000
        private const val SNOOZE_MS = 24L * 60 * 60 * 1000
        private const val KEY_LAST_CHECK = "last-check-at"
        private const val KEY_SNOOZE_VERSION = "snooze-version"
        private const val KEY_SNOOZE_UNTIL = "snooze-until"

        private fun assetUrlOk(url: String?): Boolean {
            if (url == null) return false
            return try {
                val u = URL(url)
                u.protocol == "https" && u.host == "github.com" &&
                    u.path.startsWith("/$REPO/releases/download/")
            } catch (_: Exception) { false }
        }

        /**
         * Valida la risposta di /releases/latest: niente draft (le
     * release -prova di Studio sono ammesse),
         * tag semver stabile, asset esattamente studio.apk di questo repo
         * (studio.apk.sha256 opzionale). Altro = null, in silenzio.
         */
        fun parseLatestRelease(json: JSONObject): ReleaseInfo? {
            if (json.optBoolean("draft")) return null // -prova ammesse: sono le release Studio
            val version = parseSemver(json.optString("tag_name")) ?: return null
            val assets = json.optJSONArray("assets") ?: return null
            val byName = HashMap<String, JSONObject>()
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                val name = a.optString("name")
                if (name.isNotEmpty()) byName[name] = a
            }
            fun readAsset(name: String): Triple<String, Long, String?>? {
                val a = byName[name] ?: return null
                val url = a.optString("browser_download_url").ifEmpty { null }
                if (!assetUrlOk(url)) return null
                val size = a.optLong("size", 0)
                if (size <= 0) return null
                val digest = Regex("^sha256:([0-9a-fA-F]{64})$")
                    .find(a.optString("digest"))?.groupValues?.get(1)?.lowercase()
                return Triple(url!!, size, digest)
            }
            val apk = readAsset("studio.apk") ?: return null
            val checksum = readAsset("studio.apk.sha256")
            return ReleaseInfo(
                version = version.toString(),
                tag = json.optString("tag_name"),
                apkUrl = apk.first,
                apkSize = apk.second,
                apkSha256 = apk.third,
                checksumUrl = checksum?.first,
                publishedAt = json.optString("published_at").ifEmpty { null },
                notes = json.optString("body").lineSequence()
                    .map { it.trim().trimStart('#', '-', '*', ' ') }
                    .firstOrNull { it.isNotEmpty() }
                    ?.take(160) ?: "",
            )
        }

        /** Contenuto di studio.apk.sha256: "<sha256>  studio.apk" (formato sha256sum). */
        fun parseChecksumFile(text: String?): String? {
            if (text == null) return null
            val m = Regex("^([0-9a-fA-F]{64})(?:[ \\t]+\\*?(\\S+))?").find(text.trim()) ?: return null
            val name = m.groupValues.getOrNull(2)?.ifEmpty { null }
            if (name != null && name != "studio.apk") return null
            return m.groupValues[1].lowercase()
        }

        // ---------------------------------------------------------- semver

        data class SemVer(val major: Int, val minor: Int, val patch: Int,
                          val prerelease: List<String> = emptyList()) {
            override fun toString(): String =
                "$major.$minor.$patch" +
                    if (prerelease.isEmpty()) "" else "-" + prerelease.joinToString(".")
        }

        fun parseSemver(value: String?): SemVer? {
            if (value == null) return null
            val m = Regex("^v?(\\d+)\\.(\\d+)\\.(\\d+)(?:-([0-9A-Za-z.-]+))?(?:\\+[0-9A-Za-z.-]+)?$")
                .find(value.trim()) ?: return null
            val major = m.groupValues[1].toIntOrNull() ?: return null
            val minor = m.groupValues[2].toIntOrNull() ?: return null
            val patch = m.groupValues[3].toIntOrNull() ?: return null
            return SemVer(
                major, minor, patch,
                m.groupValues[4].split(".").filter { it.isNotEmpty() },
            )
        }

        /** -1/0/1, o null se non parsabili. Una prerelease è più vecchia della release. */
        fun compareSemver(a: String, b: String): Int? {
            val va = parseSemver(a) ?: return null
            val vb = parseSemver(b) ?: return null
            for ((x, y) in listOf(va.major to vb.major, va.minor to vb.minor, va.patch to vb.patch)) {
                if (x != y) return if (x < y) -1 else 1
            }
            if (va.prerelease.isEmpty() && vb.prerelease.isEmpty()) return 0
            if (va.prerelease.isEmpty()) return 1
            if (vb.prerelease.isEmpty()) return -1
            for (i in 0 until maxOf(va.prerelease.size, vb.prerelease.size)) {
                val pa = va.prerelease.getOrNull(i) ?: return -1
                val pb = vb.prerelease.getOrNull(i) ?: return 1
                val na = pa.toLongOrNull()
                val nb = pb.toLongOrNull()
                when {
                    na != null && nb != null -> if (na != nb) return if (na < nb) -1 else 1
                    na != null -> return -1
                    nb != null -> return 1
                    pa != pb -> return if (pa < pb) -1 else 1
                }
            }
            return 0
        }

        fun isNewerVersion(candidate: String, current: String): Boolean =
            (compareSemver(candidate, current) ?: 0) > 0
    }
}
