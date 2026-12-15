package com.horizonlock.cam.update

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

object AppUpdater {

    private const val OWNER = "ppkhxi"
    private const val REPO = "HorizonLockCam"
    private const val LATEST_RELEASE_URL = "https://api.github.com/repos/$OWNER/$REPO/releases/latest"
    private const val APK_NAME = "HorizonLockCam.apk"
    private const val CONNECT_TIMEOUT_MS = 15000
    private const val READ_TIMEOUT_MS = 30000

    private val mainHandler = Handler(Looper.getMainLooper())

    fun checkAndDownload(
        context: Context,
        currentVersion: String,
        onProgress: (String) -> Unit,
        onNoUpdate: (String) -> Unit,
        onReady: (File) -> Unit,
        onError: (String) -> Unit
    ) {
        val appContext = context.applicationContext
        Thread {
            try {
                post { onProgress("CEK...") }
                val release = fetchLatestRelease()
                if (release == null) {
                    post { onNoUpdate("Belum ada rilis update") }
                    return@Thread
                }
                val tag = release.optString("tag_name").ifBlank { release.optString("name") }
                val remoteVersion = parseVersion(tag)
                val localVersion = parseVersion(currentVersion)
                if (remoteVersion.isEmpty() || compareVersions(remoteVersion, localVersion) <= 0) {
                    post { onNoUpdate("Sudah versi terbaru (v$currentVersion)") }
                    return@Thread
                }
                val apkUrl = findApkUrl(release)
                if (apkUrl.isNullOrBlank()) {
                    post { onError("Rilis $tag tidak berisi file APK") }
                    return@Thread
                }
                val dir = File(appContext.cacheDir, "update").apply { mkdirs() }
                val outFile = File(dir, APK_NAME)
                val tempFile = File(dir, "$APK_NAME.part")
                download(apkUrl, tempFile) { percent ->
                    post { onProgress("UNDUH $percent%") }
                }
                if (outFile.exists()) outFile.delete()
                if (!tempFile.renameTo(outFile)) {
                    tempFile.copyTo(outFile, overwrite = true)
                    tempFile.delete()
                }
                post { onReady(outFile) }
            } catch (t: Throwable) {
                post { onError("Gagal cek update: ${t.message ?: "tidak ada koneksi"}") }
            }
        }.start()
    }

    private fun post(block: () -> Unit) {
        mainHandler.post(block)
    }

    private fun fetchLatestRelease(): JSONObject? {
        val conn = openConnection(LATEST_RELEASE_URL)
        try {
            val code = conn.responseCode
            if (code == 404) return null
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            return JSONObject(body)
        } finally {
            conn.disconnect()
        }
    }

    private fun findApkUrl(release: JSONObject): String? {
        val assets = release.optJSONArray("assets") ?: return null
        for (i in 0 until assets.length()) {
            val asset = assets.getJSONObject(i)
            val name = asset.optString("name")
            if (name.endsWith(".apk", ignoreCase = true)) {
                val url = asset.optString("browser_download_url")
                if (url.isNotBlank()) return url
            }
        }
        return null
    }

    private fun download(urlStr: String, dest: File, onPercent: (Int) -> Unit) {
        var currentUrl = urlStr
        var redirects = 0
        while (true) {
            val conn = openConnection(currentUrl)
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank() || ++redirects > 5) {
                    throw IllegalStateException("Redirect gagal")
                }
                currentUrl = if (location.startsWith("http")) {
                    location
                } else {
                    URL(URL(currentUrl), location).toString()
                }
                continue
            }
            if (code !in 200..299) {
                conn.disconnect()
                throw IllegalStateException("HTTP $code")
            }
            val total = conn.contentLengthLong
            var downloaded = 0L
            var lastPercent = -1
            conn.inputStream.use { input ->
                FileOutputStream(dest).use { output ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        downloaded += n
                        if (total > 0) {
                            val percent = ((downloaded * 100) / total).toInt()
                            if (percent != lastPercent) {
                                lastPercent = percent
                                onPercent(percent)
                            }
                        }
                    }
                }
            }
            conn.disconnect()
            return
        }
    }

    private fun openConnection(url: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = CONNECT_TIMEOUT_MS
        conn.readTimeout = READ_TIMEOUT_MS
        conn.instanceFollowRedirects = false
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        conn.setRequestProperty("User-Agent", "HorizonLockCam")
        return conn
    }

    private fun parseVersion(text: String): List<Int> {
        val match = Regex("(\\d+(?:\\.\\d+)*)").find(text.trim()) ?: return emptyList()
        return match.groupValues[1].split('.').mapNotNull { part -> part.toIntOrNull() }
    }

    private fun compareVersions(a: List<Int>, b: List<Int>): Int {
        val size = maxOf(a.size, b.size)
        for (i in 0 until size) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x.compareTo(y)
        }
        return 0
    }
}
