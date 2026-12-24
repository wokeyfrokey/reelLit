package com.reellits.app.updater

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.reellits.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Zero-dependency GitHub rolling "latest" pre-release updater.
 *
 * Security rule for private repos: the first asset download request uses
 * `instanceFollowRedirects = false` so the `Authorization` header is NEVER
 * forwarded to the CDN URL returned in the 302 `Location` header.
 */
object GitHubUpdater {

    data class UpdateInfo(
        val remoteVersionCode: Int,
        val remoteSha: String,
        val downloadUrl: String,
        val assetApiUrl: String
    )

    suspend fun checkForUpdate(
        owner: String = BuildConfig.GITHUB_OWNER,
        repo: String = BuildConfig.GITHUB_REPO,
        token: String = BuildConfig.GITHUB_TOKEN
    ): UpdateInfo? = withContext(Dispatchers.IO) {
        runCatching {
            val url = URL("https://api.github.com/repos/$owner/$repo/releases/tags/latest")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = 8_000
                setRequestProperty("Accept", "application/vnd.github+json")
                if (token.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer $token")
                }
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return@runCatching null
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()

            val json = JSONObject(body)
            val releaseBody = json.optString("body", "")
            val remoteCode = VERSION_CODE_REGEX.find(releaseBody)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: return@runCatching null
            val remoteSha = SHA_REGEX.find(releaseBody)?.groupValues?.getOrNull(1)?.take(7) ?: ""

            val assets = json.optJSONArray("assets") ?: return@runCatching null
            var browserUrl = ""
            var apiUrl = ""
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                val name = a.optString("name", "")
                if (name.endsWith(".apk")) {
                    browserUrl = a.optString("browser_download_url", "")
                    apiUrl = a.optString("url", "")
                    break
                }
            }
            if (apiUrl.isBlank() && browserUrl.isBlank()) return@runCatching null

            if (remoteCode > BuildConfig.VERSION_CODE) {
                UpdateInfo(
                    remoteVersionCode = remoteCode,
                    remoteSha = remoteSha,
                    downloadUrl = browserUrl,
                    assetApiUrl = apiUrl.ifBlank { browserUrl }
                )
            } else {
                null
            }
        }.getOrNull()
    }

    suspend fun downloadAndInstall(
        context: Context,
        info: UpdateInfo,
        token: String = BuildConfig.GITHUB_TOKEN
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            // Step 1: Request asset with instanceFollowRedirects = false so Authorization
            // is never leaked to GitHub's S3/CDN redirect target.
            val firstConn = (URL(info.assetApiUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 30_000
                setRequestProperty("Accept", "application/octet-stream")
                if (token.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer $token")
                }
            }
            val code = firstConn.responseCode
            val streamConn: HttpURLConnection = if (code in 300..399) {
                val location = firstConn.getHeaderField("Location")
                    ?: error("Redirect $code missing Location header")
                firstConn.disconnect()
                // Step 2: Follow CDN redirect WITHOUT Authorization header
                (URL(location).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 10_000
                    readTimeout = 60_000
                }
            } else if (code == HttpURLConnection.HTTP_OK) {
                firstConn
            } else {
                firstConn.disconnect()
                error("Unexpected HTTP $code downloading APK")
            }

            val outFile = File(context.cacheDir, "reelLits-latest.apk")
            streamConn.inputStream.use { input ->
                outFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            streamConn.disconnect()

            if (!context.packageManager.canRequestPackageInstalls()) {
                val settingsIntent = Intent(
                    android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    android.net.Uri.parse("package:${context.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(settingsIntent)
                return@runCatching outFile
            }
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                outFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            outFile
        }
    }

    private val VERSION_CODE_REGEX = Regex("""versionCode`?\s*\)?\s*:\s*`?(\d+)""")
    private val SHA_REGEX = Regex("""commit\s+`?([0-9a-fA-F]{7,40})""")
}
