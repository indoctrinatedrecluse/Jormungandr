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

import com.intellij.openapi.diagnostic.Logger
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import java.security.MessageDigest
import java.util.prefs.Preferences
import kotlin.math.max

/**
 * Manages persistent storage of license and trial data in the Windows Registry
 * (`HKCU\Software\Jormungandr\Licensing`) via Win32 JNA and Java Preferences.
 *
 * Enforces HWID binding, monotonic clock checks, integrity seals, and offline lease deadlines.
 */
object LicensingRegistryStore {

    private val log = Logger.getInstance(LicensingRegistryStore::class.java)

    private const val PREF_NODE = "jormungandr/licensing"
    private const val WIN_REG_SUBKEY = "Software\\Jormungandr\\Licensing"

    private const val KEY_LICENSE_KEY = "LicenseKey"
    private const val KEY_LICENSE_TYPE = "LicenseType"
    private const val KEY_USERNAME = "Username"
    private const val KEY_HWID = "Hwid"
    private const val KEY_STATUS = "Status"
    private const val KEY_ACTIVATED_AT = "ActivatedAt"
    private const val KEY_EXPIRES_AT = "ExpiresAt"
    private const val KEY_TRIAL_FIRST_ACTIVATED = "TrialFirstActivatedAt"
    private const val KEY_TRIAL_CHECKSUM = "TrialChecksum"
    private const val KEY_LAST_VALIDATED = "LastValidatedAt"
    private const val KEY_LAST_SEEN = "LastSeenAt"
    private const val KEY_OFFLINE_LEASE_UNTIL = "OfflineLeaseExpiresAt"
    private const val KEY_LICENSE_SEAL = "LicenseSeal"

    private const val TRIAL_DURATION_DAYS = 60
    private const val DEFAULT_OFFLINE_LEASE_MS = 7L * 24L * 60L * 60L * 1000L
    private const val CLOCK_SKEW_TOLERANCE_MS = 5L * 60L * 1000L

    private val isWindows = System.getProperty("os.name", "").lowercase().contains("windows")

    /**
     * Reads the current persistent license state from registry/preferences.
     */
    fun loadStoredLicense(hwid: String): LicenseInfo {
        val pref = Preferences.userRoot().node(PREF_NODE)
        val now = System.currentTimeMillis()

        var trialStart = readLong(pref, KEY_TRIAL_FIRST_ACTIVATED, 0L)
        var checksum = readString(pref, KEY_TRIAL_CHECKSUM, "")
        val lastSeenAt = readLong(pref, KEY_LAST_SEEN, 0L)
        var trialTampered = false

        if (trialStart == 0L && checksum.isBlank()) {
            // Genuine first-time trial initialization
            trialStart = now
            checksum = computeTrialSeal(hwid, trialStart)
            writeLong(pref, KEY_TRIAL_FIRST_ACTIVATED, trialStart)
            writeString(pref, KEY_TRIAL_CHECKSUM, checksum)
            writeLong(pref, KEY_LAST_SEEN, now)
        } else if (trialStart <= 0L || !verifyTrialSeal(hwid, trialStart, checksum)) {
            // Checksum mismatch or deleted timestamp when checksum existed -> do NOT grant a fresh 60-day trial
            trialTampered = true
            log.warn("Trial integrity verification failed; refusing to reset trial window.")
        } else if (now + CLOCK_SKEW_TOLERANCE_MS < trialStart || (lastSeenAt > 0L && now + CLOCK_SKEW_TOLERANCE_MS < lastSeenAt)) {
            // System clock rollback detected -> do NOT reset trial start forward
            trialTampered = true
            log.warn("Clock rollback detected (now=$now, trialStart=$trialStart, lastSeen=$lastSeenAt).")
        } else if (now > lastSeenAt) {
            writeLong(pref, KEY_LAST_SEEN, now)
        }

        val trialDaysRemaining = if (trialTampered) {
            0
        } else {
            val elapsedMillis = max(0L, now - trialStart)
            val elapsedDays = (elapsedMillis / (1000L * 60L * 60L * 24L)).toInt()
            max(0, TRIAL_DURATION_DAYS - elapsedDays)
        }

        val storedKey = readString(pref, KEY_LICENSE_KEY, "").trim()
        val storedUsername = readString(pref, KEY_USERNAME, "").trim()
        val storedHwid = readString(pref, KEY_HWID, "").trim()
        val storedStatusStr = readString(pref, KEY_STATUS, "")
        val activatedAt = readLong(pref, KEY_ACTIVATED_AT, 0L)
        val expiresAtVal = readLong(pref, KEY_EXPIRES_AT, 0L)
        val expiresAt = if (expiresAtVal > 0L) expiresAtVal else null
        val lastValidated = readLong(pref, KEY_LAST_VALIDATED, 0L)
        val offlineLeaseUntil = readLong(pref, KEY_OFFLINE_LEASE_UNTIL, 0L)
        val storedSeal = readString(pref, KEY_LICENSE_SEAL, "")

        if (storedKey.isNotBlank()) {
            val type = LicenseType.fromKey(storedKey)
            val parsedStatus = if (storedStatusStr.isNotBlank()) {
                runCatching { LicenseStatus.valueOf(storedStatusStr) }.getOrDefault(LicenseStatus.INVALID)
            } else {
                LicenseStatus.INVALID
            }

            val hwidMatches = storedHwid.isNotBlank() && storedHwid.equals(hwid, ignoreCase = true)
            val sealValid = verifyLicenseSeal(
                licenseKey = storedKey,
                licenseType = type,
                username = storedUsername,
                hwid = storedHwid,
                status = parsedStatus,
                activatedAt = activatedAt,
                expiresAt = expiresAtVal,
                lastValidatedAt = lastValidated,
                offlineLeaseUntil = offlineLeaseUntil,
                seal = storedSeal
            )

            val isExpired = expiresAt != null && now > expiresAt
            val isLeaseExpired = offlineLeaseUntil > 0L && now > offlineLeaseUntil
            val effectiveStatus = when {
                type == LicenseType.TRIAL -> LicenseStatus.INVALID
                !hwidMatches || !sealValid -> LicenseStatus.INVALID
                isExpired -> LicenseStatus.EXPIRED
                isLeaseExpired && parsedStatus == LicenseStatus.ACTIVE -> LicenseStatus.EXPIRED
                else -> parsedStatus
            }

            val message = when {
                !hwidMatches -> "License is bound to a different machine HWID"
                !sealValid -> "Stored license integrity check failed; online validation required"
                isExpired -> "License has expired"
                isLeaseExpired -> "Offline license lease expired; online validation required"
                effectiveStatus == LicenseStatus.ACTIVE -> "License activated and valid"
                else -> "License $effectiveStatus"
            }

            return LicenseInfo(
                licenseKey = storedKey,
                licenseType = type,
                username = storedUsername,
                hwid = hwid,
                status = effectiveStatus,
                activatedAt = activatedAt,
                expiresAt = expiresAt,
                trialDaysRemaining = trialDaysRemaining,
                isActivated = effectiveStatus == LicenseStatus.ACTIVE,
                message = message
            )
        }

        // No commercial key present -> Trial mode
        val trialStatus = if (!trialTampered && trialDaysRemaining > 0) LicenseStatus.TRIAL else LicenseStatus.EXPIRED
        val trialMessage = when {
            trialTampered -> "Trial integrity or clock validation failed; please activate a license"
            trialDaysRemaining > 0 -> "Evaluation trial active ($trialDaysRemaining days remaining)"
            else -> "Evaluation trial has expired"
        }

        return LicenseInfo(
            licenseKey = "",
            licenseType = LicenseType.TRIAL,
            username = System.getProperty("user.name", "Trial User"),
            hwid = hwid,
            status = trialStatus,
            activatedAt = trialStart,
            expiresAt = if (trialStart > 0L) trialStart + (TRIAL_DURATION_DAYS * 24L * 60L * 60L * 1000L) else null,
            trialDaysRemaining = trialDaysRemaining,
            isActivated = false,
            message = trialMessage
        )
    }

    /**
     * Saves a validated commercial license into the persistent registry with an integrity seal
     * and offline grace lease deadline.
     */
    fun saveLicense(info: LicenseInfo) {
        val pref = Preferences.userRoot().node(PREF_NODE)
        val now = System.currentTimeMillis()
        val expiresAtVal = info.expiresAt ?: 0L
        val graceMs = info.graceDaysLeft?.let { it.coerceAtLeast(1) * 24L * 60L * 60L * 1000L } ?: DEFAULT_OFFLINE_LEASE_MS
        val offlineLeaseUntil = now + graceMs
        val seal = computeLicenseSeal(
            licenseKey = info.licenseKey,
            licenseType = info.licenseType,
            username = info.username,
            hwid = info.hwid,
            status = info.status,
            activatedAt = info.activatedAt,
            expiresAt = expiresAtVal,
            lastValidatedAt = now,
            offlineLeaseUntil = offlineLeaseUntil
        )

        writeString(pref, KEY_LICENSE_KEY, info.licenseKey)
        writeString(pref, KEY_LICENSE_TYPE, info.licenseType.name)
        writeString(pref, KEY_USERNAME, info.username)
        writeString(pref, KEY_HWID, info.hwid)
        writeString(pref, KEY_STATUS, info.status.name)
        writeLong(pref, KEY_ACTIVATED_AT, info.activatedAt)
        writeLong(pref, KEY_EXPIRES_AT, expiresAtVal)
        writeLong(pref, KEY_LAST_VALIDATED, now)
        writeLong(pref, KEY_LAST_SEEN, now)
        writeLong(pref, KEY_OFFLINE_LEASE_UNTIL, offlineLeaseUntil)
        writeString(pref, KEY_LICENSE_SEAL, seal)
        runCatching { pref.flush() }
    }

    /**
     * Removes the active commercial license and reverts to the trial mode,
     * maintaining the initial trial start timestamp to prevent trial reset.
     */
    fun removeLicense(): LicenseInfo {
        val pref = Preferences.userRoot().node(PREF_NODE)
        writeString(pref, KEY_LICENSE_KEY, "")
        writeString(pref, KEY_LICENSE_TYPE, LicenseType.TRIAL.name)
        writeString(pref, KEY_USERNAME, "")
        writeString(pref, KEY_STATUS, LicenseStatus.TRIAL.name)
        writeLong(pref, KEY_ACTIVATED_AT, 0L)
        writeLong(pref, KEY_EXPIRES_AT, 0L)
        writeLong(pref, KEY_OFFLINE_LEASE_UNTIL, 0L)
        writeString(pref, KEY_LICENSE_SEAL, "")
        runCatching { pref.flush() }

        if (isWindows) {
            listOf(
                KEY_LICENSE_KEY,
                KEY_LICENSE_TYPE,
                KEY_USERNAME,
                KEY_STATUS,
                KEY_ACTIVATED_AT,
                KEY_EXPIRES_AT,
                KEY_OFFLINE_LEASE_UNTIL,
                KEY_LICENSE_SEAL
            ).forEach { regDeleteValue(it) }
        }

        return loadStoredLicense(HwidGenerator.getHwid())
    }

    private fun computeTrialSeal(hwid: String, trialStart: Long): String {
        val raw = "TRIAL|$hwid|$trialStart|${System.getProperty("user.name", "")}"
        return sha256Hex(raw)
    }

    private fun verifyTrialSeal(hwid: String, trialStart: Long, checksum: String): Boolean {
        if (checksum.isBlank()) return false
        val expected = computeTrialSeal(hwid, trialStart).toByteArray(Charsets.UTF_8)
        val actual = checksum.uppercase().toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(expected, actual)
    }

    private fun computeLicenseSeal(
        licenseKey: String,
        licenseType: LicenseType,
        username: String,
        hwid: String,
        status: LicenseStatus,
        activatedAt: Long,
        expiresAt: Long,
        lastValidatedAt: Long,
        offlineLeaseUntil: Long
    ): String {
        val raw = "LIC|$licenseKey|${licenseType.name}|$username|$hwid|${status.name}|$activatedAt|$expiresAt|$lastValidatedAt|$offlineLeaseUntil"
        return sha256Hex(raw)
    }

    private fun verifyLicenseSeal(
        licenseKey: String,
        licenseType: LicenseType,
        username: String,
        hwid: String,
        status: LicenseStatus,
        activatedAt: Long,
        expiresAt: Long,
        lastValidatedAt: Long,
        offlineLeaseUntil: Long,
        seal: String
    ): Boolean {
        if (seal.isBlank()) return false
        val expected = computeLicenseSeal(
            licenseKey, licenseType, username, hwid, status,
            activatedAt, expiresAt, lastValidatedAt, offlineLeaseUntil
        ).toByteArray(Charsets.UTF_8)
        val actual = seal.uppercase().toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(expected, actual)
    }

    private fun sha256Hex(raw: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(raw.toByteArray(Charsets.UTF_8)).joinToString("") { "%02X".format(it) }
    }

    private fun readString(pref: Preferences, key: String, defaultVal: String): String {
        if (isWindows) {
            val regVal = regReadString(key)
            if (!regVal.isNullOrBlank()) return regVal
        }
        return pref.get(key, defaultVal)
    }

    private fun readLong(pref: Preferences, key: String, defaultVal: Long): Long {
        if (isWindows) {
            val regVal = regReadString(key)
            if (!regVal.isNullOrBlank()) {
                regVal.toLongOrNull()?.let { return it }
            }
        }
        return pref.getLong(key, defaultVal)
    }

    private fun writeString(pref: Preferences, key: String, value: String) {
        pref.put(key, value)
        if (isWindows) {
            regWriteString(key, value)
        }
    }

    private fun writeLong(pref: Preferences, key: String, value: Long) {
        pref.putLong(key, value)
        if (isWindows) {
            regWriteString(key, value.toString())
        }
    }

    private fun regReadString(valueName: String): String? {
        return runCatching {
            if (Advapi32Util.registryValueExists(WinReg.HKEY_CURRENT_USER, WIN_REG_SUBKEY, valueName)) {
                Advapi32Util.registryGetStringValue(WinReg.HKEY_CURRENT_USER, WIN_REG_SUBKEY, valueName)
            } else {
                null
            }
        }.onFailure {
            log.debug("Registry read failed for $valueName: ${it.message}")
        }.getOrNull()
    }

    private fun regWriteString(valueName: String, valueData: String) {
        runCatching {
            if (!Advapi32Util.registryKeyExists(WinReg.HKEY_CURRENT_USER, WIN_REG_SUBKEY)) {
                Advapi32Util.registryCreateKey(WinReg.HKEY_CURRENT_USER, WIN_REG_SUBKEY)
            }
            Advapi32Util.registrySetStringValue(WinReg.HKEY_CURRENT_USER, WIN_REG_SUBKEY, valueName, valueData)
        }.onFailure {
            log.warn("Registry write failed for $valueName: ${it.message}")
        }
    }

    private fun regDeleteValue(valueName: String) {
        runCatching {
            if (Advapi32Util.registryValueExists(WinReg.HKEY_CURRENT_USER, WIN_REG_SUBKEY, valueName)) {
                Advapi32Util.registryDeleteValue(WinReg.HKEY_CURRENT_USER, WIN_REG_SUBKEY, valueName)
            }
        }.onFailure {
            log.warn("Registry delete failed for $valueName: ${it.message}")
        }
    }
}
