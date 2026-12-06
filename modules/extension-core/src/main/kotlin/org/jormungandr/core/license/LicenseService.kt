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

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.util.Disposer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Central licensing service governing license state, online validation,
 * and extension gating across Jörmungandr.
 */
@Service(Service.Level.APP)
class LicenseService(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
) : Disposable {

    private val log = Logger.getInstance(LicenseService::class.java)
    private val apiClient = LicensorApiClient()
    val hwid: String = HwidGenerator.getHwid()

    private val _currentLicense = MutableStateFlow(LicensingRegistryStore.loadStoredLicense(hwid))
    val currentLicense: StateFlow<LicenseInfo> = _currentLicense.asStateFlow()

    private val listeners = CopyOnWriteArrayList<(LicenseInfo) -> Unit>()

    init {
        log.info("LicenseService initialized. Active HWID: $hwid, License: ${_currentLicense.value.licenseType} (${_currentLicense.value.status})")
        if (_currentLicense.value.licenseKey.isNotBlank()) {
            scope.launch {
                validateCurrentLicense()
            }
        }
    }

    fun addListener(listener: (LicenseInfo) -> Unit) {
        listeners.add(listener)
    }

    fun addListener(parentDisposable: Disposable, listener: (LicenseInfo) -> Unit) {
        listeners.add(listener)
        Disposer.register(parentDisposable) {
            listeners.remove(listener)
        }
    }

    fun removeListener(listener: (LicenseInfo) -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyListeners(info: LicenseInfo) {
        listeners.forEach { listener ->
            runCatching { listener(info) }.onFailure { err ->
                log.warn("License listener threw exception", err)
            }
        }
    }

    /**
     * Checks if Jörmungandr currently has a valid commercial license (USER, DEV, or ADM).
     */
    fun isLicensed(): Boolean {
        return _currentLicense.value.isFullyLicensed
    }

    /**
     * Returns true if the specified extension is unlocked.
     */
    fun isExtensionUnlocked(extensionId: String): Boolean {
        if (!isDesignedExtension(extensionId)) {
            return true
        }
        return isLicensed()
    }

    /**
     * Identifies proprietary Jörmungandr extensions.
     */
    fun isDesignedExtension(extensionId: String): Boolean {
        val lower = extensionId.lowercase()
        return lower.contains("org.jormungandr.jupyter") ||
            lower.contains("org.jormungandr.dataframe") ||
            lower.contains("org.jormungandr.database") ||
            lower.contains("duckdb") ||
            lower.contains("pipeline") ||
            lower.contains("lakehouse") ||
            lower.contains("copilot") ||
            lower.contains("telemetry")
    }

    /**
     * Activates a new license key via the Licensor backend.
     */
    suspend fun activateLicense(
        licenseKey: String,
        username: String,
        password: String
    ): Result<LicenseInfo> = withContext(Dispatchers.IO) {
        val result = apiClient.activate(licenseKey, username, password, hwid)
        if (result.isSuccess) {
            val info = result.getOrThrow().copy(trialDaysRemaining = _currentLicense.value.trialDaysRemaining)
            LicensingRegistryStore.saveLicense(info)
            _currentLicense.value = info
            notifyListeners(info)
            log.info("License successfully activated: ${info.licenseType} for user ${info.username}")
        }
        result
    }

    /**
     * Validates the currently registered license against the Licensor backend.
     */
    suspend fun validateCurrentLicense(): Result<LicenseInfo> = withContext(Dispatchers.IO) {
        val current = _currentLicense.value
        if (current.licenseKey.isBlank()) {
            return@withContext Result.success(current)
        }

        val result = apiClient.validate(current.licenseKey, current.username, hwid)
        if (result.isSuccess) {
            val validated = result.getOrThrow().copy(trialDaysRemaining = current.trialDaysRemaining)
            LicensingRegistryStore.saveLicense(validated)
            _currentLicense.value = validated
            notifyListeners(validated)
        } else {
            val ex = result.exceptionOrNull()
            if (ex is LicenseRejectedException) {
                val revoked = current.copy(
                    status = LicenseStatus.INVALID,
                    isActivated = false,
                    message = ex.message ?: "License validation rejected by server"
                )
                LicensingRegistryStore.saveLicense(revoked)
                _currentLicense.value = revoked
                notifyListeners(revoked)
                log.warn("License rejected by Licensor server: ${ex.message}")
            } else {
                // Transient network error: re-evaluate local lease expiry
                val refreshed = LicensingRegistryStore.loadStoredLicense(hwid)
                if (refreshed != current) {
                    _currentLicense.value = refreshed
                    notifyListeners(refreshed)
                }
                log.warn("License heartbeat validation failed: ${ex?.message}")
            }
        }
        result
    }

    /**
     * Removes the current commercial license and reverts to the 60-day trial mode.
     */
    fun removeLicense(): LicenseInfo {
        val trialInfo = LicensingRegistryStore.removeLicense()
        _currentLicense.value = trialInfo
        notifyListeners(trialInfo)
        log.info("License removed. Reverted to trial mode (Days remaining: ${trialInfo.trialDaysRemaining})")
        return trialInfo
    }

    override fun dispose() {
        listeners.clear()
        runCatching { scope.cancel() }
        apiClient.close()
    }

    companion object {
        @Volatile
        private var fallbackInstance: LicenseService? = null

        fun getInstance(): LicenseService {
            ApplicationManager.getApplication()?.getService(LicenseService::class.java)?.let { return it }
            return fallbackInstance ?: synchronized(this) {
                fallbackInstance ?: LicenseService().also { fallbackInstance = it }
            }
        }
    }
}
