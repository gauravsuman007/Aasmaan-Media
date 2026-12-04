package aasmaan.player.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.UserManager
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File

/**
 * Updates from this project's GitHub releases.
 *
 * Uses its OWN HTTP client: GitHub gets none of the server's cookies,
 * password or identity header. Android only installs the file over this app
 * when it is signed with the same key; that is checked here too, so a release
 * signed with another key is refused with a reason instead of by the installer.
 */
object Updater {
    private const val LATEST = "https://api.github.com/repos/gauravsuman007/Aasmaan-Media/releases/latest"

    @Serializable
    data class Asset(val name: String, val browser_download_url: String, val size: Long = 0)

    @Serializable
    data class Release(val tag_name: String, val assets: List<Asset> = emptyList()) {
        val version get() = tag_name.removePrefix("v")
        val apk get() = assets.firstOrNull { it.name.endsWith(".apk") && "throwaway" !in it.name }
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val client = OkHttpClient()

    fun parse(body: String): Release = json.decodeFromString(Release.serializer(), body)

    /** Numeric, part by part: 0.10.0 is newer than 0.9.1. */
    fun isNewer(candidate: String, current: String): Boolean {
        val a = candidate.split('.').map { it.toIntOrNull() ?: 0 }
        val b = current.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(a.size, b.size)) {
            val d = a.getOrElse(i) { 0 } - b.getOrElse(i) { 0 }
            if (d != 0) return d > 0
        }
        return false
    }

    /** Blocking. */
    fun latest(): Release {
        val request = Request.Builder().url(LATEST).header("Accept", "application/vnd.github+json").build()
        return client.newCall(request).execute().use { r ->
            if (!r.isSuccessful) error("GitHub answered ${r.code}")
            parse(r.body.string())
        }
    }

    /** Blocking. Downloads into the cache and checks the file before it is offered to the installer. */
    fun download(context: Context, release: Release, progress: (Int) -> Unit): File {
        val asset = release.apk ?: error("The release has no APK")
        val dir = File(context.cacheDir, "updates").apply { deleteRecursively(); mkdirs() }
        val file = File(dir, "update.apk")
        client.newCall(Request.Builder().url(asset.browser_download_url).build()).execute().use { r ->
            if (!r.isSuccessful) error("GitHub answered ${r.code}")
            val total = r.body.contentLength().takeIf { it > 0 } ?: asset.size
            r.body.byteStream().use { input ->
                file.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    var done = 0L
                    var shown = -1
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        done += n
                        val percent = if (total > 0) (done * 100 / total).toInt() else 0
                        if (percent != shown) { shown = percent; progress(percent) }
                    }
                }
            }
            if (asset.size > 0 && file.length() != asset.size) error("The download is incomplete")
        }
        verify(context, file)
        return file
    }

    private fun verify(context: Context, file: File) {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
        val theirs = pm.getPackageArchiveInfo(file.path, flags) ?: error("The download is not a readable APK")
        if (theirs.packageName != context.packageName) error("The release is a different app (${theirs.packageName})")
        val ours = pm.getPackageInfo(context.packageName, flags)
        fun certs(i: android.content.pm.PackageInfo) =
            (if (Build.VERSION.SDK_INT >= 28) i.signingInfo?.apkContentsSigners else @Suppress("DEPRECATION") i.signatures)
                ?.map { it.toCharsString() }?.toSet().orEmpty()
        // Some versions return no certificates for a file; the installer still checks.
        if (certs(theirs).isNotEmpty() && certs(theirs) != certs(ours)) error("The release is signed with a different key")
    }

    /** A device policy (a work profile, say) forbids installs by apps. Nothing here can or should change that. */
    fun blockedByAdmin(context: Context): Boolean {
        val users = context.getSystemService(UserManager::class.java)
        return users.hasUserRestriction(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES) ||
            (Build.VERSION.SDK_INT >= 29 && users.hasUserRestriction(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY))
    }

    /**
     * Hands the file to Android's installer, which asks the user to confirm.
     * False when "install unknown apps" has to be allowed first; that screen
     * is opened instead.
     */
    fun install(context: Context, file: File): Boolean {
        if (!context.packageManager.canRequestPackageInstalls()) {
            context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))
            return false
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        context.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
        )
        return true
    }
}
