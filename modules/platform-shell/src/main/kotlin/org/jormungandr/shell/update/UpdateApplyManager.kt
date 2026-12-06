package org.jormungandr.shell.update

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.logger
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipFile

private val LOG = logger<UpdateApplyManager>()

/**
 * Handles unpacking of verified patches and launching the detached external updater process.
 */
object UpdateApplyManager {

    private const val MAX_ZIP_ENTRIES = 100_000
    private const val MAX_UNCOMPRESSED_BYTES = 4L * 1024L * 1024L * 1024L

    /**
     * Unpacks patch or portable zip into staging directory (or launches installer executable directly),
     * spawns the detached updater/installer process, and gracefully exits the IDE.
     */
    fun applyAndRestart(packageFile: File): Boolean {
        return try {
            val ideHome = File(PathManager.getHomePath()).canonicalFile

            // 1. Direct Windows Installer Executable (.exe)
            if (packageFile.name.endsWith(".exe", ignoreCase = true)) {
                if (!hasMagicHeader(packageFile, byteArrayOf('M'.code.toByte(), 'Z'.code.toByte()))) {
                    LOG.error("Refusing to launch invalid .exe package: ${packageFile.absolutePath}")
                    return false
                }
                LOG.info("Spawning detached turnkey installer: ${packageFile.absolutePath}")
                val pb = ProcessBuilder(packageFile.absolutePath)
                pb.directory(packageFile.parentFile ?: ideHome)
                pb.start()

                ApplicationManager.getApplication().invokeLater {
                    ApplicationManager.getApplication().exit(true, true, true)
                }
                return true
            }

            // 2. Zip Archive (Delta Patch or Full Portable Distribution)
            if (!hasMagicHeader(packageFile, byteArrayOf('P'.code.toByte(), 'K'.code.toByte()))) {
                LOG.error("Refusing to extract non-ZIP package: ${packageFile.absolutePath}")
                return false
            }

            val stagingDir = File(ideHome, "update-staging")
            if (stagingDir.exists()) {
                stagingDir.deleteRecursively()
            }
            stagingDir.mkdirs()

            LOG.info("Extracting package archive ${packageFile.absolutePath} to ${stagingDir.absolutePath}...")
            unzip(packageFile, stagingDir)

            // Locate external updater script
            var updaterBat = File(ideHome, "bin/jormungandr-updater.bat")
            if (!updaterBat.exists()) {
                val stagingBat = File(stagingDir, "files/bin/jormungandr-updater.bat")
                if (stagingBat.exists()) {
                    updaterBat = stagingBat
                } else {
                    updaterBat = File(stagingDir, "apply_update.bat")
                    createFallbackUpdater(updaterBat)
                }
            }

            // Locate relaunch executable
            val relaunchExe = when {
                File(ideHome, "Jormungandr.bat").exists() -> File(ideHome, "Jormungandr.bat")
                File(ideHome, "bin/jormungandr64.exe").exists() -> File(ideHome, "bin/jormungandr64.exe")
                File(ideHome, "bin/idea64.exe").exists() -> File(ideHome, "bin/idea64.exe")
                else -> File(ideHome, "bin/idea.bat")
            }

            val currentPid = ProcessHandle.current().pid()

            LOG.info("Spawning detached updater process: ${updaterBat.absolutePath}")
            val pb = ProcessBuilder(
                "cmd.exe", "/c",
                updaterBat.absolutePath,
                currentPid.toString(),
                ideHome.absolutePath,
                stagingDir.absolutePath,
                relaunchExe.absolutePath
            )
            pb.directory(ideHome)
            pb.redirectErrorStream(true)
            pb.start()

            ApplicationManager.getApplication().invokeLater {
                ApplicationManager.getApplication().exit(true, true, true)
            }
            true
        } catch (e: Throwable) {
            LOG.error("Failed to prepare update handoff", e)
            false
        }
    }

    private fun hasMagicHeader(file: File, expected: ByteArray): Boolean {
        if (!file.exists() || file.length() < expected.size) return false
        return runCatching {
            file.inputStream().use { input ->
                val buf = ByteArray(expected.size)
                input.read(buf) == expected.size && buf.contentEquals(expected)
            }
        }.getOrDefault(false)
    }

    internal fun unzip(zipFile: File, destDir: File) {
        val canonicalDestDir = destDir.canonicalFile
        val canonicalDestPrefix = canonicalDestDir.path.let {
            if (it.endsWith(File.separator)) it else it + File.separator
        }

        var entryCount = 0
        var totalBytesWritten = 0L

        ZipFile(zipFile).use { zip ->
            val entries = zip.entries()
            val buffer = ByteArray(16 * 1024)
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                entryCount++
                if (entryCount > MAX_ZIP_ENTRIES) {
                    throw SecurityException("Zip archive exceeds maximum entry limit ($MAX_ZIP_ENTRIES).")
                }

                val targetFile = File(canonicalDestDir, entry.name)
                val canonicalTarget = targetFile.canonicalFile
                val targetPath = canonicalTarget.path

                val isContained = if (entry.isDirectory) {
                    targetPath == canonicalDestDir.path || targetPath.startsWith(canonicalDestPrefix)
                } else {
                    targetPath.startsWith(canonicalDestPrefix)
                }
                if (!isContained) {
                    throw SecurityException("Blocked Zip Slip entry outside destination directory: ${entry.name}")
                }

                if (entry.isDirectory) {
                    canonicalTarget.mkdirs()
                } else {
                    canonicalTarget.parentFile?.mkdirs()
                    zip.getInputStream(entry).use { input ->
                        FileOutputStream(canonicalTarget).use { output ->
                            var read: Int
                            while (input.read(buffer).also { read = it } != -1) {
                                totalBytesWritten += read
                                if (totalBytesWritten > MAX_UNCOMPRESSED_BYTES) {
                                    throw SecurityException("Zip archive exceeds maximum uncompressed size limit.")
                                }
                                output.write(buffer, 0, read)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun createFallbackUpdater(batFile: File) {
        batFile.writeText(
            """
            @echo off
            setlocal
            set "PID=%~1"
            set "TARGET=%~2"
            set "STAGING=%~3"
            set "RELAUNCH=%~4"

            echo Waiting for Jormungandr (PID %PID%) to close...
            timeout /t 2 /nobreak >nul
            :WAIT_LOOP
            tasklist /fi "PID eq %PID%" 2>nul | find "%PID%" >nul
            if "%ERRORLEVEL%"=="0" (
                timeout /t 1 /nobreak >nul
                goto WAIT_LOOP
            )
            timeout /t 1 /nobreak >nul

            echo Applying update files...
            if exist "%STAGING%\files" (
                xcopy /s /e /y "%STAGING%\files\*" "%TARGET%\"
            ) else (
                xcopy /s /e /y "%STAGING%\*" "%TARGET%\"
            )
            if errorlevel 1 (
                echo Update copy failed! Staging preserved at "%STAGING%".
                exit /b 1
            )

            rd /s /q "%STAGING%" 2>nul
            if exist "%RELAUNCH%" start "" "%RELAUNCH%"
            endlocal
            """.trimIndent()
        )
    }
}
