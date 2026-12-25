package app.zeno.studio

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/**
 * Provider minimo per passare l'APK di aggiornamento all'installer Android
 * senza dipendere da androidx FileProvider. Serve SOLO file `.apk` dentro
 * filesDir/updates (dove [GitHubUpdateChecker.download] scrive), in sola lettura,
 * con controllo anti path-traversal sul percorso canonico.
 *
 * Da dichiarare nel manifest (authority = "<applicationId>.updateprovider"):
 *
 * ```xml
 * <provider
 *     android:name="app.zeno.data.ApkFileProvider"
 *     android:authorities="${applicationId}.updateprovider"
 *     android:exported="false"
 *     android:grantUriPermissions="true" />
 * ```
 */
class ApkFileProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("Sola lettura")
        val ctx = context ?: throw FileNotFoundException("Provider non pronto")
        val name = uri.lastPathSegment ?: throw FileNotFoundException("Nome file mancante")
        val dir = File(ctx.filesDir, "updates")
        val file = File(dir, name)
        // Niente ../ o sottocartelle: solo APK diretti in filesDir/updates.
        if (file.canonicalFile.parentFile != dir.canonicalFile ||
            !file.name.endsWith(".apk", ignoreCase = true) || !file.isFile
        ) throw FileNotFoundException("File non disponibile")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String = "application/vnd.android.package-archive"
    override fun query(uri: Uri, p: Array<out String>?, s: String?,
                       a: Array<out String>?, o: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, s: String?,
                        a: Array<out String>?): Int = 0
    override fun delete(uri: Uri, s: String?, a: Array<out String>?): Int = 0

    companion object {
        fun authority(context: Context): String =
            context.applicationContext.packageName + ".updateprovider"
    }
}
