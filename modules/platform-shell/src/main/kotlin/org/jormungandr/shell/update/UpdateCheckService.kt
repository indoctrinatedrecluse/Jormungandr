package org.jormungandr.shell.update

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.logger
import org.jormungandr.shell.offline.OfflineModeService
import java.net.HttpURLConnection
import java.net.URI

private val LOG = logger<UpdateCheckService>()

/**
 * Service that checks GitHub Releases for new Jörmungandr releases and smart delta patches.
 * Adheres strictly to release governance:
 * - If current version matches the upgradeable baseline for the latest release, only the delta patch is selected.
 * - If not, full reinstall package (turnkey installer exe or portable zip) is selected.
 */
@Service(Service.Level.APP)
class UpdateCheckService {

    companion object {
        fun getInstance(): UpdateCheckService {
            return runCatching {
                ApplicationManager.getApplication()?.getService(UpdateCheckService::class.java)
            }.getOrNull() ?: UpdateCheckService()
        }
    }

    /**
     * Checks asynchronously for updates against GitHub Releases.
     * Invokes [onResult] on EDT or pooled thread with [UpdateInfo] if an update is available, or null if up to date.
     */
    fun checkForUpdates(
        onResult: (UpdateInfo?) -> Unit,
        onError: (Throwable) -> Unit = {}
    ) {
        if (OfflineModeService.getInstance().isOfflineModeEnabled) {
            LOG.info("Offline / Air-Gapped mode active - skipping update check.")
            onResult(null)
            return
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            var conn: HttpURLConnection? = null
            try {
                val url = URI("https://api.github.com/repos/${AppVersion.REPO_OWNER}/${AppVersion.REPO_NAME}/releases/latest").toURL()
                conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", "Jormungandr-IDE/${AppVersion.CURRENT}")
                    setRequestProperty("Accept", "application/vnd.github.v3+json")
                    connectTimeout = 8000
                    readTimeout = 8000
                }

                val code = conn.responseCode
                if (code != 200) {
                    conn.errorStream?.use { it.readBytes() }
                    LOG.info("GitHub Releases returned HTTP $code when checking for updates.")
                    onResult(null)
                    return@executeOnPooledThread
                }

                val responseJson = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val root = Gson().fromJson(responseJson, JsonObject::class.java)
                if (root == null) {
                    onResult(null)
                    return@executeOnPooledThread
                }

                val tagName = root.get("tag_name")?.takeIf { !it.isJsonNull }?.asString ?: ""
                val cleanLatest = AppVersion.cleanVersion(tagName)
                val releaseName = root.get("name")?.takeIf { !it.isJsonNull }?.asString ?: "Jörmungandr $tagName"
                val releaseNotes = root.get("body")?.takeIf { !it.isJsonNull }?.asString ?: ""
                val htmlUrl = root.get("html_url")?.takeIf { !it.isJsonNull }?.asString
                    ?: "https://github.com/${AppVersion.REPO_OWNER}/${AppVersion.REPO_NAME}/releases"

                val currentVer = AppVersion.CURRENT
                if (!AppVersion.isNewer(cleanLatest, currentVer)) {
                    LOG.info("Jörmungandr is up to date: installed=$currentVer, latest=$cleanLatest")
                    onResult(null)
                    return@executeOnPooledThread
                }

                val assets = root.get("assets")?.takeIf { it.isJsonArray }?.asJsonArray ?: JsonArray()
                var matchingPatchUrl: String? = null
                var matchingPatchSize = 0L
                var matchingPatchSha256: String? = null
                var patchFromVer: String? = null
                var anyPatchFromVer: String? = null

                var fullZipUrl: String? = null
                var fullZipSize = 0L
                var fullZipSha256: String? = null
                var installerUrl: String? = null
                var installerSize = 0L
                var installerSha256: String? = null

                val shaByAssetName = mutableMapOf<String, String>()
                val patchPattern = Regex("""^Jormungandr-Patch-v([0-9.]+)-to-v([0-9.]+)\.zip$""", RegexOption.IGNORE_CASE)

                for (item in assets) {
                    if (!item.isJsonObject) continue
                    val obj = item.asJsonObject
                    val name = obj.get("name")?.takeIf { !it.isJsonNull }?.asString ?: continue
                    val downloadUrl = obj.get("browser_download_url")?.takeIf { !it.isJsonNull }?.asString ?: continue
                    val size = obj.get("size")?.takeIf { !it.isJsonNull }?.asLong ?: 0L
                    val rawDigest = obj.get("digest")?.takeIf { !it.isJsonNull }?.asString
                    val sha256 = rawDigest?.removePrefix("sha256:")?.takeIf { it.length == 64 }

                    if (name.endsWith(".sha256", ignoreCase = true)) {
                        shaByAssetName[name.removeSuffix(".sha256")] = downloadUrl
                        continue
                    }

                    val match = patchPattern.find(name)
                    if (match != null) {
                        val from = match.groupValues[1]
                        val to = match.groupValues[2]
                        anyPatchFromVer = from
                        if (from == currentVer && to == cleanLatest) {
                            matchingPatchUrl = downloadUrl
                            matchingPatchSize = size
                            matchingPatchSha256 = sha256
                            patchFromVer = from
                        }
                    } else if (name.endsWith("-windows-x64.zip", ignoreCase = true)) {
                        fullZipUrl = downloadUrl
                        fullZipSize = size
                        fullZipSha256 = sha256
                    } else if (name.endsWith(".exe", ignoreCase = true) && name.contains("Setup", ignoreCase = true)) {
                        installerUrl = downloadUrl
                        installerSize = size
                        installerSha256 = sha256
                    }
                }

                // Do NOT fall back downloadUrl to htmlUrl (which is an HTML webpage, not an installer/zip).
                val isDelta = matchingPatchUrl != null
                val finalDownloadUrl = when {
                    isDelta -> matchingPatchUrl!!
                    installerUrl != null -> installerUrl
                    fullZipUrl != null -> fullZipUrl
                    else -> ""
                }
                val finalDownloadSize = when {
                    isDelta -> matchingPatchSize
                    installerUrl != null -> installerSize
                    fullZipUrl != null -> fullZipSize
                    else -> 0L
                }
                val finalSha256 = when {
                    isDelta -> matchingPatchSha256
                    installerUrl != null -> installerSha256
                    fullZipUrl != null -> fullZipSha256
                    else -> null
                }

                val info = UpdateInfo(
                    currentVersion = currentVer,
                    latestVersion = cleanLatest,
                    releaseTag = tagName,
                    releaseName = releaseName,
                    releaseNotes = releaseNotes,
                    htmlUrl = htmlUrl,
                    isDeltaPatch = isDelta,
                    downloadUrl = finalDownloadUrl,
                    downloadSize = finalDownloadSize,
                    expectedSha256 = finalSha256,
                    patchFromVersion = patchFromVer ?: anyPatchFromVer,
                    fullDownloadUrl = fullZipUrl,
                    fullDownloadSize = fullZipSize,
                    installerUrl = installerUrl,
                    installerSize = installerSize
                )

                onResult(info)
            } catch (e: Throwable) {
                LOG.warn("Failed to check for Jörmungandr updates", e)
                onError(e)
            } finally {
                conn?.disconnect()
            }
        }
    }
}
