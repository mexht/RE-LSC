package com.emi.tuyeasie.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import com.alibaba.fastjson.JSON
import com.alibaba.fastjson.JSONException
import com.emi.tuyeasie.BuildConfig
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

data class AppRelease(
    val version: String,
    val apkUrl: String,
    val apkName: String,
    // Null when GitHub omits the asset size and the download response has no Content-Length.
    val apkSizeBytes: Long?,
    // Null when the GitHub release has no release notes body.
    val notes: String?
)

class AppUpdateException(message: String, cause: Throwable? = null) : IOException(message, cause)

object AppUpdateProtocol {
    const val LATEST_RELEASE_URL = "https://api.github.com/repos/esauvisky/Tuyeasie/releases/latest"

    private data class ParsedVersion(val numbers: List<Int>, val preRelease: Boolean)

    private fun parseVersion(raw: String): ParsedVersion? {
        val trimmed = raw.trim().removePrefix("v").removePrefix("V")
        if (trimmed.isEmpty()) return null
        val coreEnd = trimmed.indexOfFirst { it == '-' || it == '+' }
        val core = if (coreEnd == -1) trimmed else trimmed.substring(0, coreEnd)
        val preRelease = coreEnd != -1 && trimmed[coreEnd] == '-'
        val parts = core.split('.')
        val numbers = parts.map { it.toIntOrNull() ?: return null }
        return ParsedVersion(numbers, preRelease)
    }

    fun isNewerVersion(candidate: String, current: String): Boolean {
        val target = parseVersion(candidate) ?: return false
        val installed = requireNotNull(parseVersion(current)) { "Invalid installed version: $current" }
        val count = maxOf(target.numbers.size, installed.numbers.size)
        for (i in 0 until count) {
            val a = target.numbers.getOrElse(i) { 0 }
            val b = installed.numbers.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return !target.preRelease && installed.preRelease
    }

    /**
     * Parses GitHub's `/releases/latest` JSON payload and returns an [AppRelease] only when the release is
     * non-draft, non-prerelease, newer than [currentVersion], and already has an HTTPS `.apk` asset attached.
     */
    fun parseLatestRelease(json: String, currentVersion: String): AppRelease? {
        val root = try {
            JSON.parseObject(json)
        } catch (e: JSONException) {
            throw AppUpdateException("GitHub release response was not valid JSON", e)
        } catch (e: ClassCastException) {
            throw AppUpdateException("GitHub release response was not a JSON object", e)
        } ?: throw AppUpdateException("GitHub release response was empty")

        if (root.getBooleanValue("draft") || root.getBooleanValue("prerelease")) return null
        val tagName = root.getString("tag_name") ?: return null
        val version = tagName.trim().removePrefix("v").removePrefix("V")
        if (!isNewerVersion(version, currentVersion)) return null

        val assets = root.getJSONArray("assets") ?: return null
        val apkAsset = (0 until assets.size)
            .map { assets.getJSONObject(it) }
            .firstOrNull { asset ->
                val name = asset.getString("name")
                name != null && name.endsWith(".apk", ignoreCase = true)
            } ?: return null

        val apkName = File(checkNotNull(apkAsset.getString("name"))).name
        val apkUrl = apkAsset.getString("browser_download_url")
            ?: throw AppUpdateException("Release asset $apkName has no download URL")
        if (!apkUrl.startsWith("https://")) {
            throw AppUpdateException("Refusing non-HTTPS update URL: $apkUrl")
        }
        val size = apkAsset.getLong("size")?.takeIf { it > 0L }
        val notes = root.getString("body")?.trim()?.takeIf { it.isNotEmpty() }
        return AppRelease(
            version = version,
            apkUrl = apkUrl,
            apkName = apkName,
            apkSizeBytes = size,
            notes = notes
        )
    }
}

class AppUpdater(context: Context) {
    private val appContext = context.applicationContext
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        // GitHub asset downloads redirect HTTPS-to-HTTPS; disallowing cross-scheme redirects prevents cleartext downgrade.
        .followSslRedirects(false)
        .build()

    fun cachedApk(apkName: String): File = File(File(appContext.cacheDir, "updates"), File(apkName).name)

    suspend fun checkLatestRelease(currentVersion: String = BuildConfig.VERSION_NAME): AppRelease? =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url(AppUpdateProtocol.LATEST_RELEASE_URL)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "RE-LSC/$currentVersion")
                .build()
            val call = client.newCall(request)
            val handle = currentCoroutineContext().job.invokeOnCompletion { if (it != null) call.cancel() }
            try {
                call.execute().use { response ->
                    if (!response.isSuccessful) {
                        throw AppUpdateException("GitHub returned HTTP ${response.code}")
                    }
                    val body = checkNotNull(response.body) { "Empty response body from GitHub" }.string()
                    AppUpdateProtocol.parseLatestRelease(body, currentVersion)
                }
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                throw e
            } finally {
                handle.dispose()
            }
        }

    suspend fun downloadApk(
        release: AppRelease,
        onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val updatesDir = File(appContext.cacheDir, "updates")
        if (!updatesDir.exists() && !updatesDir.mkdirs()) {
            throw AppUpdateException("Unable to create update cache directory")
        }
        updatesDir.listFiles()?.forEach { it.delete() }

        val targetFile = cachedApk(release.apkName)
        val partFile = File(updatesDir, "${targetFile.name}.part")
        val request = Request.Builder()
            .url(release.apkUrl)
            .header("User-Agent", "RE-LSC/${BuildConfig.VERSION_NAME}")
            .build()
        val call = client.newCall(request)
        val handle = currentCoroutineContext().job.invokeOnCompletion { if (it != null) call.cancel() }
        try {
            var downloaded = 0L
            var contentLength: Long? = null
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    throw AppUpdateException("Download failed with HTTP ${response.code}")
                }
                val body = checkNotNull(response.body) { "Empty APK response body" }
                contentLength = body.contentLength().takeIf { it > 0L }
                val progressTotal = contentLength ?: release.apkSizeBytes
                onProgress(0L, progressTotal)

                var lastReportedBytes = 0L
                val buffer = ByteArray(8 * 1024)
                body.byteStream().use { input ->
                    partFile.outputStream().use { output ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            if (downloaded - lastReportedBytes >= PROGRESS_STEP_BYTES) {
                                lastReportedBytes = downloaded
                                onProgress(downloaded, progressTotal)
                            }
                        }
                        output.flush()
                    }
                }
                onProgress(downloaded, progressTotal)
            }
            if (downloaded <= 0L) {
                throw AppUpdateException("Downloaded APK was empty")
            }
            val expectedContentLength = contentLength
            if (expectedContentLength != null && downloaded != expectedContentLength) {
                throw AppUpdateException("Download was incomplete ($downloaded of $expectedContentLength bytes)")
            }
            val expectedReleaseSize = release.apkSizeBytes
            if (expectedReleaseSize != null && downloaded != expectedReleaseSize) {
                throw AppUpdateException("Downloaded APK size ($downloaded bytes) did not match GitHub release ($expectedReleaseSize bytes)")
            }
            if (!partFile.renameTo(targetFile)) {
                throw AppUpdateException("Unable to finalize downloaded APK")
            }
            targetFile
        } catch (t: Throwable) {
            partFile.delete()
            if (t is IOException) currentCoroutineContext().ensureActive()
            throw t
        } finally {
            handle.dispose()
        }
    }

    fun installIntent(apkFile: File): Intent {
        val uri: Uri = FileProvider.getUriForFile(appContext, "${appContext.packageName}.fileprovider", apkFile)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private companion object {
        const val PROGRESS_STEP_BYTES = 64L * 1024L
    }
}
