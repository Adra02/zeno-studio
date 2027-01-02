package zeno.cloud

import app.zeno.studio.BuildConfig

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Supabase PKCE login. Only the public anon key is embedded; sessions are encrypted with AndroidKeyStore. */
class SupabaseAuth(private val context: Context, private val redirectUri: String) {
    private val app = context.applicationContext
    private val vault = SessionVault(app)
    private val baseUrl = BuildConfig.SUPABASE_URL.trim().trimEnd('/')
    private val anonKey = BuildConfig.SUPABASE_ANON_KEY.trim()

    private class SupabaseHttpException(val statusCode: Int, message: String) : IllegalStateException(message)

    data class Session(
        val accessToken: String,
        val refreshToken: String,
        val expiresAt: Long,
        val userId: String,
        val email: String? = null,
    )

    fun configured(): Boolean = baseUrl.startsWith("https://") &&
        !baseUrl.contains("YOUR_PROJECT") && anonKey.isNotBlank() &&
        !anonKey.contains("YOUR_SUPABASE")

    fun currentSession(): Session? = vault.readSession()

    fun beginGoogleOAuth(activity: Activity) = synchronized(sessionLock) {
        check(configured()) { "Configura SUPABASE_URL e SUPABASE_ANON_KEY in local.properties." }
        val verifier = randomUrlSafe(64)
        vault.writePending(verifier)
        val challenge = Base64.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.UTF_8)),
            Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP,
        )
        val query = listOf(
            "provider" to "google",
            // Always let Alessandro pick the account: REC and Start must use
            // the same Google user, and a silently auto-selected different
            // account in one app makes projects "not sync" with no way out.
            "prompt" to "select_account",
            "redirect_to" to redirectUri,
            "code_challenge" to challenge,
            "code_challenge_method" to "s256",
        ).joinToString("&") { (k, v) -> "$k=${enc(v)}" }
        activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("$baseUrl/auth/v1/authorize?$query")))
    }

    /** Call on an IO thread when an OAuth deep link is received. */
    fun finishOAuth(intent: Intent?): Session? = synchronized(sessionLock) {
        val uri = intent?.data ?: return@synchronized null
        if (uri.scheme != Uri.parse(redirectUri).scheme || uri.host != "auth-callback") return@synchronized null
        val fragment = Uri.parse("https://callback.invalid/?${uri.fragment.orEmpty()}")
        (uri.getQueryParameter("error_description") ?: fragment.getQueryParameter("error_description"))
            ?.let { throw IllegalStateException(it) }
        (uri.getQueryParameter("error") ?: fragment.getQueryParameter("error"))
            ?.let { throw IllegalStateException("OAuth: $it") }
        val code = uri.getQueryParameter("code") ?: fragment.getQueryParameter("code") ?: return@synchronized null
        val verifier = vault.readPending() ?: throw IllegalStateException("Accesso scaduto: riprova.")
        val response = requestJson(
            "$baseUrl/auth/v1/token?grant_type=pkce", "POST",
            JSONObject().put("auth_code", code).put("code_verifier", verifier),
            authenticated = null,
        )
        val session = parseSession(response)
        vault.writeSession(session)
        vault.clearPending()
        session
    }

    fun validSession(): Session? = synchronized(sessionLock) {
        val current = vault.readSession() ?: return@synchronized null
        if (current.expiresAt > System.currentTimeMillis() / 1000L + 60) return@synchronized current
        try {
            val response = requestJson(
                "$baseUrl/auth/v1/token?grant_type=refresh_token", "POST",
                JSONObject().put("refresh_token", current.refreshToken), authenticated = null,
            )
            parseSession(response).also(vault::writeSession)
        } catch (e: SupabaseHttpException) {
            // Offline, timeout, and server errors must not erase the refresh token.
            // A 401 is definitive only for the refresh operation: the access
            // session is not cleared while it is still unexpired.
            if (e.statusCode == 400 || e.statusCode == 401) {
                vault.clearSession()
                null
            } else throw e
        }
    }

    fun logout() {
        val session = synchronized(sessionLock) {
            val current = vault.readSession()
            // Clear local credentials first. Remote revocation is best-effort and must not block logout.
            vault.destroy()
            current
        }
        if (session != null && configured()) {
            runCatching { requestJson("$baseUrl/auth/v1/logout", "POST", JSONObject(), session.accessToken) }
        }
    }

    fun accessTokenOrThrow(): String = validSession()?.accessToken
        ?: throw IllegalStateException("Accedi prima di sincronizzare.")

    fun projectUrl(path: String): String = "$baseUrl/$path"
    fun publicKey(): String = anonKey

    fun requestJson(path: String, method: String, body: JSONObject?, authenticated: String? = null): JSONObject {
        val url = if (path.startsWith("https://")) path else projectUrl(path.removePrefix("/"))
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 20_000
            readTimeout = 45_000
            setRequestProperty("apikey", anonKey)
            if (authenticated != null) setRequestProperty("Authorization", "Bearer $authenticated")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
        }
        try {
            if (body != null) conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val raw = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (status !in 200..299) throw SupabaseHttpException(status, friendlySyncError(IllegalStateException("Supabase HTTP $status: ${raw.take(500)}")))
            return if (raw.isBlank()) JSONObject() else JSONObject(raw)
        } finally { conn.disconnect() }
    }

    private fun parseSession(json: JSONObject): Session {
        val user = json.optJSONObject("user") ?: throw IllegalStateException("Supabase non ha restituito l'utente.")
        val userId = user.optString("id").takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("ID utente Supabase mancante.")
        return Session(
            accessToken = json.getString("access_token"),
            refreshToken = json.getString("refresh_token"),
            expiresAt = System.currentTimeMillis() / 1000L + json.optLong("expires_in", 3600),
            userId = userId,
            email = user.optString("email").takeIf { it.isNotBlank() },
        )
    }

    private fun randomUrlSafe(bytes: Int): String {
        val data = ByteArray(bytes); SecureRandom().nextBytes(data)
        return Base64.encodeToString(data, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }
    private fun enc(value: String) = URLEncoder.encode(value, "UTF-8")

    private class SessionVault(context: Context) {
        private val file = File(context.noBackupFilesDir, "zeno-auth/session.bin").apply { parentFile?.mkdirs() }
        private val alias = "zeno.supabase.session.v1"
        private val lock = processLock

        private fun key(): SecretKey {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (ks.getKey(alias, null) as? SecretKey)?.let { return it }
            val gen = KeyGenerator.getInstance("AES", "AndroidKeyStore")
            gen.init(android.security.keystore.KeyGenParameterSpec.Builder(
                alias, android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or
                    android.security.keystore.KeyProperties.PURPOSE_DECRYPT,
            ).setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).build())
            return gen.generateKey()
        }

        private fun read(): JSONObject? = synchronized(lock) {
            if (!file.isFile) return null
            try {
                val bytes = file.readBytes(); require(bytes.size > 12)
                val iv = bytes.copyOfRange(0, 12); val encrypted = bytes.copyOfRange(12, bytes.size)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
                JSONObject(String(cipher.doFinal(encrypted), Charsets.UTF_8))
            } catch (_: Exception) {
                // A restored/invalidated AndroidKeyStore key must not leave an unreadable token blob behind.
                file.delete()
                deleteKey()
                null
            }
        }

        private fun write(json: JSONObject) = synchronized(lock) {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val cipherText = cipher.doFinal(json.toString().toByteArray(Charsets.UTF_8))
            val out = cipher.iv + cipherText
            val tmp = File(file.parentFile, "session.tmp")
            tmp.writeBytes(out)
            java.io.FileOutputStream(tmp, true).use { it.fd.sync() }
            if (!tmp.renameTo(file)) { tmp.copyTo(file, true); tmp.delete() }
        }

        fun readSession(): Session? = read()?.optJSONObject("session")?.let {
            runCatching { Session(
                accessToken = it.getString("access"), refreshToken = it.getString("refresh"),
                expiresAt = it.getLong("expiresAt"), userId = it.getString("userId"),
                email = it.optString("email").takeIf { it.isNotBlank() },
            ) }.getOrNull()
        }
        fun writeSession(s: Session) = synchronized(lock) {
            val root = read() ?: JSONObject()
            root.put("session", JSONObject().put("access", s.accessToken).put("refresh", s.refreshToken)
                .put("expiresAt", s.expiresAt).put("userId", s.userId).put("email", s.email ?: ""))
            write(root)
        }
        fun writePending(verifier: String) = synchronized(lock) {
            val root = read() ?: JSONObject()
            root.put("pending", JSONObject().put("verifier", verifier))
            write(root)
        }
        fun readPending(): String? = read()?.optJSONObject("pending")?.optString("verifier")
            ?.takeIf { it.isNotBlank() }
        fun clearPending() = synchronized(lock) {
            val root = read() ?: return@synchronized
            root.remove("pending"); if (root.length() == 0) file.delete() else write(root)
        }
        fun clearSession() = synchronized(lock) {
            val root = read() ?: return@synchronized
            root.remove("session"); if (root.length() == 0) file.delete() else write(root)
        }
        fun destroy() = synchronized(lock) {
            file.delete()
            deleteKey()
        }
        private fun deleteKey() {
            runCatching {
                val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                if (ks.containsAlias(alias)) ks.deleteEntry(alias)
            }
        }
        companion object { private val processLock = Any() }
    }

    companion object { private val sessionLock = Any() }
}
