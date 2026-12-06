package org.jormungandr.shell.update

import com.intellij.openapi.diagnostic.logger
import org.jormungandr.shell.offline.OfflineModeService
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

private val LOG = logger<UpdateDownloadManager>()

/**
 * Handles streaming download of update packages with HTTPS/domain validation,
 * SHA-256 verification, progress monitoring, and cancellation.
 */
class UpdateDownloadManager {

    private val isCancelled = AtomicBoolean(false)

    companion object {
        private val ALLOWED_HOSTS = setOf(
            "github.com",
            "api.github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
            "github-releases.githubusercontent.com"
        )

        fun isTrustedUpdateUri(uri: URI): Boolean {
            if (!uri.scheme.equals("https", ignoreCase = true)) return false
            val host = uri.host?.lowercase() ?: return false
            return host in ALLOWED_HOSTS || host.endsWith(".githubusercontent.com")
        }
    }

    fun cancel() {
        isCancelled.set(true)
    }

    /**
     * Downloads file from [downloadUrl] to a temporary `.zip` or `.exe` file.
     * Invokes [onProgress] with (bytesRead, totalBytes, percent).
     * Returns the downloaded File, or null if cancelled, untrusted, or failed.
     */
    fun download(
        downloadUrl: String,
        expectedSize: Long,
        expectedSha256: String? = null,
        onProgress: (bytesRead: Long, totalBytes: Long, percent: Int) -> Unit
    ): File? {
        if (downloadUrl.isBlank()) return null
        if (OfflineModeService.getInstance().isOfflineModeEnabled) {
            LOG.warn("Refusing update download while Offline Mode is enabled.")
            return null
        }

        isCancelled.set(false)
        val initialUri = runCatching { URI(downloadUrl) }.getOrNull() ?: return null
        if (!isTrustedUpdateUri(initialUri)) {
            LOG.error("Refusing update download from untrusted URL: $downloadUrl")
            return null
        }

        val isExe = initialUri.path.orEmpty().endsWith(".exe", ignoreCase = true)
        val ext = if (isExe) ".exe" else ".zip"
        val tempFile = File.createTempFile("jormungandr_update_", ext)

        var currentUri = initialUri
        var redirects = 0
        val maxRedirects = 5

        while (redirects < maxRedirects) {
            var conn: HttpURLConnection? = null
            try {
                conn = (currentUri.toURL().openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", "Jormungandr-IDE/${AppVersion.CURRENT}")
                    connectTimeout = 12000
                    readTimeout = 20000
                }

                val status = conn.responseCode
                if (status in 300..399) {
                    val location = conn.getHeaderField("Location") ?: break
                    val nextUri = currentUri.resolve(location)
                    if (!isTrustedUpdateUri(nextUri)) {
                        LOG.error("Blocked redirect to untrusted or non-HTTPS URL: $nextUri")
                        tempFile.delete()
                        return null
                    }
                    currentUri = nextUri
                    redirects++
                    continue
                }

                if (status != 200) {
                    conn.errorStream?.use { it.readBytes() }
                    LOG.error("Download failed with HTTP status $status from $currentUri")
                    tempFile.delete()
                    return null
                }

                val totalBytes = if (conn.contentLengthLong > 0) conn.contentLengthLong else expectedSize
                var bytesRead = 0L
                val digest = MessageDigest.getInstance("SHA-256")

                conn.inputStream.use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        var read: Int
                        while (input.read(buffer).also { read = it } != -1) {
                            if (isCancelled.get()) {
                                LOG.info("Download cancelled by user.")
                                tempFile.delete()
                                return null
                            }
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            bytesRead += read
                            val percent = if (totalBytes > 0) ((bytesRead * 100) / totalBytes).toInt().coerceIn(0, 100) else 0
                            onProgress(bytesRead, totalBytes, percent)
                        }
                    }
                }

                val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                if (!expectedSha256.isNullOrBlank() && !actualSha.equals(expectedSha256.trim(), ignoreCase = true)) {
                    LOG.error("SHA-256 checksum mismatch for downloaded update! Expected=$expectedSha256, Actual=$actualSha")
                    tempFile.delete()
                    return null
                }

                if (!verifyPackageHeader(tempFile, isExe)) {
                    LOG.error("Downloaded file header does not match expected ${if (isExe) "PE (.exe)" else "ZIP"} signature.")
                    tempFile.delete()
                    return null
                }

                return tempFile
            } finally {
                conn?.disconnect()
            }
        }

        tempFile.delete()
        return null
    }

    private fun verifyPackageHeader(file: File, expectExe: Boolean): Boolean {
        if (!file.exists() || file.length() < 4) return false
        return runCatching {
            file.inputStream().use { stream ->
                val header = ByteArray(4)
                val read = stream.read(header)
                if (read < 2) return@use false
                if (expectExe) {
                    header[0] == 'M'.code.toByte() && header[1] == 'Z'.code.toByte()
                } else {
                    header[0] == 'P'.code.toByte() && header[1] == 'K'.code.toByte()
                }
            }
        }.getOrDefault(false)
    }
}
