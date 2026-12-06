package org.jormungandr.dataframe.lakehouse

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.jormungandr.core.util.SecurityEscaper
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

data class LakehouseSnapshotCommit(
    val version: Long,
    val timestampMs: Long,
    val formattedTime: String,
    val operation: String,
    val addedFilesCount: Int,
    val removedFilesCount: Int,
    val totalRecords: Long,
    val engine: String, // "Delta Lake", "Apache Iceberg", or "Parquet"
    val timeTravelSql: String
)

data class LakehouseTableReport(
    val tableName: String,
    val tableFormat: String,
    val tablePath: String,
    val currentVersion: Long,
    val totalFiles: Int,
    val activeRecordCount: Long,
    val partitionColumns: List<String>,
    val historyCommits: List<LakehouseSnapshotCommit>
)

/**
 * Inspector for Delta Lake (_delta_log) and Apache Iceberg (metadata/) catalogs.
 * Parses actual transaction JSON logs/manifests and generates executable DuckDB Time-Travel SQL.
 */
object LakehouseCatalogInspector {

    private val timeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        .withZone(ZoneId.systemDefault())

    fun isDeltaTable(dir: File): Boolean {
        if (!dir.isDirectory) return false
        val deltaLog = File(dir, "_delta_log")
        return deltaLog.isDirectory && deltaLog.listFiles { f -> f.extension == "json" }?.isNotEmpty() == true
    }

    fun isIcebergTable(dir: File): Boolean {
        if (!dir.isDirectory) return false
        val metaDir = File(dir, "metadata")
        return metaDir.isDirectory && metaDir.listFiles { f -> f.name.endsWith(".metadata.json") }?.isNotEmpty() == true
    }

    fun inspect(target: File): LakehouseTableReport {
        val dir = if (target.isDirectory) target else target.parentFile ?: target

        if (isDeltaTable(dir)) {
            return inspectDeltaTable(dir)
        } else if (isIcebergTable(dir)) {
            return inspectIcebergTable(dir)
        }

        return inspectRawParquetTarget(target, dir)
    }

    private fun inspectDeltaTable(dir: File): LakehouseTableReport {
        val deltaLog = File(dir, "_delta_log")
        val commitFiles = deltaLog.listFiles { f -> f.extension.equals("json", ignoreCase = true) }
            ?.sortedBy { it.nameWithoutExtension.toLongOrNull() ?: Long.MAX_VALUE }
            ?: emptyList()

        val activeFiles = linkedMapOf<String, Long>() // relative path -> record count (if known)
        val partitionColumns = mutableListOf<String>()
        val commits = mutableListOf<LakehouseSnapshotCommit>()

        for ((idx, file) in commitFiles.withIndex()) {
            val version = file.nameWithoutExtension.toLongOrNull() ?: idx.toLong()
            var commitTimestampMs = file.lastModified()
            var operation = "COMMIT"
            var addedCount = 0
            var removedCount = 0
            var explicitOutputRows: Long? = null

            runCatching {
                file.forEachLine { rawLine ->
                    val line = rawLine.trim()
                    if (line.isEmpty()) return@forEachLine
                    val root = runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull() ?: return@forEachLine

                    root.objOrNull("commitInfo")?.let { info ->
                        info.longOrNull("timestamp")?.let { commitTimestampMs = it }
                        info.stringOrNull("operation")?.let { operation = it }
                        info.objOrNull("operationMetrics")?.let { metrics ->
                            explicitOutputRows = metrics.stringOrNull("numOutputRows")?.toLongOrNull()
                                ?: metrics.longOrNull("numOutputRows")
                        }
                    }

                    root.objOrNull("metaData")?.let { meta ->
                        meta.arrayOrNull("partitionColumns")?.let { arr ->
                            partitionColumns.clear()
                            arr.forEach { el ->
                                if (el.isJsonPrimitive) partitionColumns.add(el.asString)
                            }
                        }
                    }

                    root.objOrNull("add")?.let { add ->
                        val relPath = add.stringOrNull("path")
                        if (!relPath.isNullOrBlank()) {
                            var recCount = 0L
                            add.stringOrNull("stats")?.let { statsJson ->
                                runCatching {
                                    JsonParser.parseString(statsJson).asJsonObject.longOrNull("numRecords")
                                }.getOrNull()?.let { recCount = it }
                            }
                            activeFiles[relPath] = recCount
                            addedCount++
                        }
                    }

                    root.objOrNull("remove")?.let { rem ->
                        val relPath = rem.stringOrNull("path")
                        if (!relPath.isNullOrBlank()) {
                            activeFiles.remove(relPath)
                            removedCount++
                        }
                    }
                }
            }

            val knownSum = activeFiles.values.sum()
            val totalRecords = when {
                knownSum > 0L -> knownSum
                explicitOutputRows != null -> explicitOutputRows!!
                else -> 0L
            }

            val snapshotSql = buildDeltaTimeTravelSql(dir, activeFiles.keys.toList(), version)
            commits.add(
                LakehouseSnapshotCommit(
                    version = version,
                    timestampMs = commitTimestampMs,
                    formattedTime = timeFormatter.format(Instant.ofEpochMilli(commitTimestampMs)),
                    operation = operation,
                    addedFilesCount = addedCount,
                    removedFilesCount = removedCount,
                    totalRecords = totalRecords,
                    engine = "Delta Lake",
                    timeTravelSql = snapshotSql
                )
            )
        }

        val currentVersion = commits.lastOrNull()?.version ?: 0L
        val activeTotalRecords = commits.lastOrNull()?.totalRecords ?: 0L
        return LakehouseTableReport(
            tableName = dir.name.ifBlank { "delta_table" },
            tableFormat = "Delta Lake (Parquet + ACID)",
            tablePath = dir.absolutePath,
            currentVersion = currentVersion,
            totalFiles = activeFiles.size,
            activeRecordCount = activeTotalRecords,
            partitionColumns = partitionColumns.toList(),
            historyCommits = commits.reversed()
        )
    }

    private fun buildDeltaTimeTravelSql(tableDir: File, activeRelativePaths: List<String>, version: Long): String {
        val parquetPaths = activeRelativePaths
            .filter { it.endsWith(".parquet", ignoreCase = true) }
            .map { rel -> File(tableDir, rel).absolutePath.replace('\\', '/') }
        return if (parquetPaths.isNotEmpty()) {
            val quotedList = parquetPaths.joinToString(", ") { "'${SecurityEscaper.escapeSqlStringLiteral(it)}'" }
            "SELECT * FROM read_parquet([$quotedList]) LIMIT 500;"
        } else {
            val safeDir = SecurityEscaper.escapeSqlStringLiteral(tableDir.absolutePath.replace('\\', '/'))
            "SELECT * FROM delta_scan('$safeDir') VERSION AS OF $version;"
        }
    }

    private fun inspectIcebergTable(dir: File): LakehouseTableReport {
        val metaDir = File(dir, "metadata")
        val metaFiles = metaDir.listFiles { f -> f.name.endsWith(".metadata.json", ignoreCase = true) }
            ?.sortedBy { it.lastModified() }
            ?: emptyList()

        val latestMetaFile = metaFiles.lastOrNull()
        val rootObj = latestMetaFile?.let {
            runCatching { JsonParser.parseString(it.readText()).asJsonObject }.getOrNull()
        }

        var formatVersion = 2
        val partitionCols = mutableListOf<String>()
        val commits = mutableListOf<LakehouseSnapshotCommit>()

        if (rootObj != null) {
            formatVersion = rootObj.longOrNull("format-version")?.toInt() ?: 2
            rootObj.arrayOrNull("partition-specs")?.lastOrNull()?.let { specEl ->
                if (specEl.isJsonObject) {
                    specEl.asJsonObject.arrayOrNull("fields")?.forEach { fieldEl ->
                        if (fieldEl.isJsonObject) {
                            val fObj = fieldEl.asJsonObject
                            val name = fObj.stringOrNull("name") ?: return@forEach
                            val transform = fObj.stringOrNull("transform")
                            partitionCols.add(if (transform.isNullOrBlank() || transform == "identity") name else "$transform($name)")
                        }
                    }
                }
            }

            val safeDir = SecurityEscaper.escapeSqlStringLiteral(dir.absolutePath.replace('\\', '/'))
            val snapshots = rootObj.arrayOrNull("snapshots")
            snapshots?.forEachIndexed { idx, snapEl ->
                if (snapEl.isJsonObject) {
                    val sObj = snapEl.asJsonObject
                    val snapshotId = sObj.longOrNull("snapshot-id") ?: idx.toLong()
                    val tsMs = sObj.longOrNull("timestamp-ms") ?: latestMetaFile.lastModified()
                    val summary = sObj.objOrNull("summary")
                    val op = summary?.stringOrNull("operation")?.uppercase() ?: "SNAPSHOT"
                    val addedFiles = summary?.stringOrNull("added-data-files")?.toIntOrNull()
                        ?: summary?.stringOrNull("added-files-size")?.let { 1 } ?: 0
                    val deletedFiles = summary?.stringOrNull("deleted-data-files")?.toIntOrNull() ?: 0
                    val totalRecs = summary?.stringOrNull("total-records")?.toLongOrNull() ?: 0L

                    commits.add(
                        LakehouseSnapshotCommit(
                            version = idx.toLong(),
                            timestampMs = tsMs,
                            formattedTime = timeFormatter.format(Instant.ofEpochMilli(tsMs)),
                            operation = op,
                            addedFilesCount = addedFiles,
                            removedFilesCount = deletedFiles,
                            totalRecords = totalRecs,
                            engine = "Apache Iceberg",
                            timeTravelSql = "SELECT * FROM iceberg_scan('$safeDir', snapshot_id => $snapshotId);"
                        )
                    )
                }
            }
        }

        val lastCommit = commits.lastOrNull()
        val totalFilesCount = commits.sumOf { it.addedFilesCount - it.removedFilesCount }.coerceAtLeast(0)
        return LakehouseTableReport(
            tableName = dir.name.ifBlank { "iceberg_table" },
            tableFormat = "Apache Iceberg (V$formatVersion Format)",
            tablePath = dir.absolutePath,
            currentVersion = lastCommit?.version ?: 0L,
            totalFiles = totalFilesCount,
            activeRecordCount = lastCommit?.totalRecords ?: 0L,
            partitionColumns = partitionCols,
            historyCommits = commits.reversed()
        )
    }

    private fun inspectRawParquetTarget(target: File, dir: File): LakehouseTableReport {
        val parquetFiles = when {
            target.isFile && ParquetMetadataInspector.isParquetFile(target) -> listOf(target)
            dir.isDirectory -> dir.listFiles { f -> f.isFile && ParquetMetadataInspector.isParquetFile(f) }
                ?.sortedBy { it.name } ?: emptyList()
            else -> emptyList()
        }

        if (parquetFiles.isEmpty()) {
            return LakehouseTableReport(
                tableName = target.name.ifBlank { "unknown" },
                tableFormat = "No Delta/Iceberg/Parquet Catalog Detected",
                tablePath = target.absolutePath,
                currentVersion = 0L,
                totalFiles = 0,
                activeRecordCount = 0L,
                partitionColumns = emptyList(),
                historyCommits = emptyList()
            )
        }

        val totalRows = parquetFiles.sumOf { ParquetMetadataInspector.inspect(it).totalRows }
        val targetPathForSql = if (target.isFile) {
            SecurityEscaper.escapeSqlStringLiteral(target.absolutePath.replace('\\', '/'))
        } else {
            SecurityEscaper.escapeSqlStringLiteral("${dir.absolutePath.replace('\\', '/')}/*.parquet")
        }
        val latestMod = parquetFiles.maxOfOrNull { it.lastModified() } ?: System.currentTimeMillis()
        val commit = LakehouseSnapshotCommit(
            version = 0L,
            timestampMs = latestMod,
            formattedTime = timeFormatter.format(Instant.ofEpochMilli(latestMod)),
            operation = "PARQUET_SNAPSHOT (${parquetFiles.size} file${if (parquetFiles.size == 1) "" else "s"})",
            addedFilesCount = parquetFiles.size,
            removedFilesCount = 0,
            totalRecords = totalRows,
            engine = "Parquet",
            timeTravelSql = "SELECT * FROM read_parquet('$targetPathForSql') LIMIT 500;"
        )

        return LakehouseTableReport(
            tableName = target.name.ifBlank { dir.name },
            tableFormat = "Apache Parquet Directory (${parquetFiles.size} file${if (parquetFiles.size == 1) "" else "s"})",
            tablePath = target.absolutePath,
            currentVersion = 0L,
            totalFiles = parquetFiles.size,
            activeRecordCount = totalRows,
            partitionColumns = emptyList(),
            historyCommits = listOf(commit)
        )
    }

    private fun JsonObject.objOrNull(key: String): JsonObject? {
        val el = get(key) ?: return null
        return if (el.isJsonObject) el.asJsonObject else null
    }

    private fun JsonObject.arrayOrNull(key: String) =
        get(key)?.takeIf { it.isJsonArray }?.asJsonArray

    private fun JsonObject.stringOrNull(key: String): String? {
        val el = get(key) ?: return null
        return if (el.isJsonPrimitive) el.asString else null
    }

    private fun JsonObject.longOrNull(key: String): Long? {
        val el = get(key) ?: return null
        return if (el.isJsonPrimitive) runCatching { el.asLong }.getOrNull() else null
    }
}
