/*
 * Copyright (c) 2025-2026 indoctrinatedrecluse
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.jormungandr.core.license

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.intellij.openapi.application.ApplicationInfo
import java.io.Closeable
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant

/**
 * Exception indicating the Licensor server explicitly rejected a license (HTTP 4xx).
 */
class LicenseRejectedException(message: String) : IllegalStateException(message)

/**
 * High-performance REST client for the centralized Licensor service.
 */
class LicensorApiClient(
    val baseUrl: String = "https://licensor-h5zdysrkqa-uc.a.run.app",
    private val productId: String = "jormungandr"
) : Closeable {

    init {
        val uri = URI.create(baseUrl)
        val scheme = uri.scheme?.lowercase()
        val host = uri.host?.lowercase() ?: ""
        val isLocal = host == "localhost" || host == "127.0.0.1" || host == "::1"
        require(scheme == "https" || (scheme == "http" && isLocal)) {
            "Licensor baseUrl must use HTTPS (except localhost): $baseUrl"
        }
    }

    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(6))
        .build()

    private val gson = Gson()

    private fun resolvePlatformString(): String {
        val os = System.getProperty("os.name", "unknown").lowercase()
        val arch = System.getProperty("os.arch", "amd64").lowercase()
        val osToken = when {
            os.contains("win") -> "windows"
            os.contains("mac") || os.contains("darwin") -> "macos"
            else -> "linux"
        }
        return "$osToken-$arch"
    }

    private fun resolveAppVersion(): String {
        return runCatching {
            ApplicationInfo.getInstance()?.fullVersion
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: "1.7.0"
    }

    private fun parseJsonObject(body: String?): JsonObject? {
        if (body.isNullOrBlank()) return null
        return runCatching {
            gson.fromJson(body, JsonObject::class.java)
        }.getOrNull()
    }

    private fun JsonObject.optString(key: String): String? =
        get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString

    private fun JsonObject.optBoolean(key: String): Boolean? =
        get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asBoolean

    private fun JsonObject.optInt(key: String): Int? =
        get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asInt

    /**
     * Checks if the online Licensor service is reachable and healthy.
     */
    fun checkHealth(): Boolean {
        return runCatching {
            val req = HttpRequest.newBuilder()
                .uri(URI.create("$baseUrl/api/v1/health"))
                .timeout(Duration.ofSeconds(4))
                .GET()
                .build()
            val resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString())
            resp.statusCode() == 200
        }.getOrDefault(false)
    }

    /**
     * Activates a license key for this machine HWID.
     */
    fun activate(
        licenseKey: String,
        username: String,
        password: String,
        hwid: String
    ): Result<LicenseInfo> {
        val trimmedKey = licenseKey.trim()
        val type = LicenseType.fromKey(trimmedKey)
        val isAdmin = type == LicenseType.ADMIN

        val effUsername = if (isAdmin && username.isBlank()) "admin" else username.trim()
        val effPassword = if (isAdmin && password.isBlank()) "" else password

        val payload = JsonObject().apply {
            addProperty("license_key", trimmedKey)
            addProperty("product_id", productId)
            addProperty("username", effUsername)
            if (effPassword.isNotBlank()) {
                addProperty("password", effPassword)
            }
            addProperty("hwid", hwid)
            addProperty("machine_name", System.getenv("COMPUTERNAME") ?: System.getenv("HOSTNAME") ?: "Workstation")
            addProperty("platform", resolvePlatformString())
            addProperty("app_version", resolveAppVersion())
        }

        return runCatching {
            val req = HttpRequest.newBuilder()
                .uri(URI.create("$baseUrl/api/v1/license/activate"))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(8))
                .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(payload)))
                .build()

            val resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString())
            val body = resp.body()

            if (resp.statusCode() == 200) {
                val json = parseJsonObject(body) ?: throw IllegalStateException("Invalid JSON response from server")
                val statusStr = json.optString("status") ?: "unknown"
                if (!statusStr.equals("active", ignoreCase = true)) {
                    throw LicenseRejectedException(json.optString("message") ?: "License status is '$statusStr'")
                }
                val expiresAtStr = json.optString("expires_at")
                val expiresAtMillis = expiresAtStr?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
                val graceDays = json.optInt("grace_days_left")

                LicenseInfo(
                    licenseKey = trimmedKey,
                    licenseType = type,
                    username = effUsername,
                    hwid = hwid,
                    status = LicenseStatus.ACTIVE,
                    activatedAt = System.currentTimeMillis(),
                    expiresAt = expiresAtMillis,
                    trialDaysRemaining = 0,
                    graceDaysLeft = graceDays,
                    isActivated = true,
                    message = json.optString("message") ?: "Machine activated successfully"
                )
            } else {
                val errorMsg = parseJsonObject(body)?.optString("error")
                    ?: "Activation failed with HTTP ${resp.statusCode()}"
                if (resp.statusCode() in 400..499) {
                    throw LicenseRejectedException(errorMsg)
                }
                throw IllegalArgumentException(errorMsg)
            }
        }
    }

    /**
     * Validates an active license against the server.
     */
    fun validate(
        licenseKey: String,
        username: String,
        hwid: String
    ): Result<LicenseInfo> {
        val trimmedKey = licenseKey.trim()
        val type = LicenseType.fromKey(trimmedKey)
        val isAdmin = type == LicenseType.ADMIN
        val effUsername = if (isAdmin && username.isBlank()) "admin" else username.trim()

        val payload = JsonObject().apply {
            addProperty("license_key", trimmedKey)
            addProperty("product_id", productId)
            addProperty("hwid", hwid)
            addProperty("username", effUsername)
        }

        return runCatching {
            val req = HttpRequest.newBuilder()
                .uri(URI.create("$baseUrl/api/v1/license/validate"))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(6))
                .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(payload)))
                .build()

            val resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString())
            val body = resp.body()

            if (resp.statusCode() == 200) {
                val json = parseJsonObject(body) ?: throw IllegalStateException("Invalid JSON response from server")
                val isValid = json.optBoolean("valid") ?: false
                val statusStr = json.optString("status") ?: "unknown"
                val message = json.optString("message") ?: ""
                val expiresAtStr = json.optString("expires_at")
                val expiresAtMillis = expiresAtStr?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
                val graceDays = json.optInt("grace_days_left")

                if (isValid) {
                    LicenseInfo(
                        licenseKey = trimmedKey,
                        licenseType = type,
                        username = effUsername,
                        hwid = hwid,
                        status = LicenseStatus.ACTIVE,
                        activatedAt = System.currentTimeMillis(),
                        expiresAt = expiresAtMillis,
                        trialDaysRemaining = 0,
                        graceDaysLeft = graceDays,
                        isActivated = true,
                        message = message
                    )
                } else {
                    val status = when (statusStr.lowercase()) {
                        "expired" -> LicenseStatus.EXPIRED
                        "suspended" -> LicenseStatus.SUSPENDED
                        "revoked" -> LicenseStatus.REVOKED
                        else -> LicenseStatus.INVALID
                    }
                    LicenseInfo(
                        licenseKey = trimmedKey,
                        licenseType = type,
                        username = effUsername,
                        hwid = hwid,
                        status = status,
                        activatedAt = 0L,
                        expiresAt = expiresAtMillis,
                        trialDaysRemaining = 0,
                        isActivated = false,
                        message = message
                    )
                }
            } else {
                val errorMsg = parseJsonObject(body)?.optString("error")
                    ?: "Validation failed (HTTP ${resp.statusCode()})"
                if (resp.statusCode() in 400..499) {
                    throw LicenseRejectedException(errorMsg)
                }
                throw IllegalStateException(errorMsg)
            }
        }
    }

    /**
     * Deactivates a machine seat from the license key.
     */
    fun deactivate(
        licenseKey: String,
        username: String,
        password: String,
        hwid: String
    ): Result<Unit> {
        val trimmedKey = licenseKey.trim()
        val type = LicenseType.fromKey(trimmedKey)
        val isAdmin = type == LicenseType.ADMIN

        val payload = JsonObject().apply {
            addProperty("license_key", trimmedKey)
            addProperty("product_id", productId)
            addProperty("hwid", hwid)
            addProperty("username", if (isAdmin && username.isBlank()) "admin" else username.trim())
            if (password.isNotBlank()) {
                addProperty("password", password)
            }
        }

        return runCatching {
            val req = HttpRequest.newBuilder()
                .uri(URI.create("$baseUrl/api/v1/license/deactivate"))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(6))
                .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(payload)))
                .build()

            val resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString())
            if (resp.statusCode() == 200) {
                Unit
            } else {
                val errorMsg = parseJsonObject(resp.body())?.optString("error")
                    ?: "Deactivation failed (HTTP ${resp.statusCode()})"
                throw IllegalStateException(errorMsg)
            }
        }
    }

    override fun close() {
        runCatching { httpClient.close() }
    }
}
