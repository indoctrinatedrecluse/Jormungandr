package org.jormungandr.dataframe.lakehouse

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.sql.DriverManager
import java.sql.ResultSet

data class ParquetColumnMetadata(
    val name: String,
    val physicalType: String,
    val logicalType: String,
    val compressionCodec: String,
    val uncompressedBytes: Long,
    val compressedBytes: Long,
    val compressionRatio: Double,
    val isDictionaryEncoded: Boolean,
    val hasBloomFilter: Boolean,
    val minStat: String,
    val maxStat: String
)

data class ParquetRowGroupMetadata(
    val ordinal: Int,
    val rowCount: Long,
    val totalByteSize: Long,
    val compressedByteSize: Long,
    val compressionRatio: Double,
    val columns: List<ParquetColumnMetadata>
)

data class ParquetInspectionReport(
    val fileName: String,
    val fileSizeBytes: Long,
    val totalRows: Long,
    val rowGroupCount: Int,
    val overallCompressionRatio: Double,
    val primaryCodec: String,
    val createdBy: String,
    val rowGroups: List<ParquetRowGroupMetadata>,
    val schemaColumns: List<ParquetColumnMetadata>
)

/**
 * Binary metadata inspector for Apache Parquet files backed by DuckDB's
 * `parquet_metadata`, `parquet_schema`, and `parquet_file_metadata` functions.
 */
object ParquetMetadataInspector {

    private val PAR1_MAGIC = "PAR1".toByteArray(Charsets.US_ASCII)

    fun isParquetFile(file: File): Boolean {
        if (!file.isFile || file.length() < 12L) return false
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val head = ByteArray(4)
                raf.readFully(head)
                if (!head.contentEquals(PAR1_MAGIC)) return false
                raf.seek(file.length() - 4)
                val tail = ByteArray(4)
                raf.readFully(tail)
                tail.contentEquals(PAR1_MAGIC)
            }
        } catch (_: Exception) {
            false
        }
    }

    fun inspect(file: File): ParquetInspectionReport {
        val actualFile = if (file.isDirectory) {
            file.listFiles { f -> f.isFile && f.extension.equals("parquet", ignoreCase = true) }
                ?.sortedBy { it.name }
                ?.firstOrNull()
        } else {
            file
        }

        if (actualFile == null || !isParquetFile(actualFile)) {
            return emptyReport(file, "Not a valid Apache Parquet (PAR1) binary")
        }

        return try {
            readParquetBinary(actualFile)
        } catch (e: Exception) {
            emptyReport(actualFile, "Metadata read error: ${e.message ?: "Unknown"}")
        }
    }

    private fun readParquetBinary(file: File): ParquetInspectionReport {
        val fileSize = file.length()
        // Validate header footer length before passing to DuckDB
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(fileSize - 8)
            val footerLenBytes = ByteArray(4)
            raf.readFully(footerLenBytes)
            val footerLen = ByteBuffer.wrap(footerLenBytes).order(ByteOrder.LITTLE_ENDIAN).int
            require(footerLen in 1..(fileSize - 8).toInt()) { "Invalid Parquet footer length: $footerLen" }
        }

        Class.forName("org.duckdb.DuckDBDriver")
        val normalizedPath = file.absolutePath.replace('\\', '/')
        val logicalTypes = mutableMapOf<String, String>()
        var createdBy = "Parquet Writer"
        var totalRowsFromFileMeta = 0L

        val rgColumnsMap = linkedMapOf<Int, MutableList<ParquetColumnMetadata>>()
        val rgRowsMap = linkedMapOf<Int, Long>()

        DriverManager.getConnection("jdbc:duckdb:").use { conn ->
            conn.prepareStatement("SELECT * FROM parquet_file_metadata(?)").use { ps ->
                ps.setString(1, normalizedPath)
                ps.executeQuery().use { rs ->
                    if (rs.next()) {
                        createdBy = rs.stringOpt("created_by").ifBlank { createdBy }
                        totalRowsFromFileMeta = rs.longOpt("num_rows")
                    }
                }
            }

            conn.prepareStatement("SELECT * FROM parquet_schema(?)").use { ps ->
                ps.setString(1, normalizedPath)
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        val name = rs.stringOpt("name")
                        val logical = rs.stringOpt("logical_type")
                        if (name.isNotBlank() && logical.isNotBlank()) {
                            logicalTypes[name] = logical
                        }
                    }
                }
            }

            conn.prepareStatement("SELECT * FROM parquet_metadata(?)").use { ps ->
                ps.setString(1, normalizedPath)
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        val rgId = rs.longOpt("row_group_id").toInt()
                        val rgRows = rs.longOpt("row_group_num_rows")
                        rgRowsMap[rgId] = rgRows

                        val colName = rs.stringOpt("path_in_schema").ifBlank { "col_${rgColumnsMap[rgId]?.size ?: 0}" }
                        val physicalType = rs.stringOpt("type").ifBlank { "UNKNOWN" }
                        val logicalType = logicalTypes[colName] ?: logicalTypes[colName.substringAfterLast('.')] ?: "NONE"
                        val codec = rs.stringOpt("compression").ifBlank { "UNCOMPRESSED" }
                        val uncompressed = rs.longOpt("total_uncompressed_size")
                        val compressed = rs.longOpt("total_compressed_size")
                        val ratio = if (compressed > 0L) uncompressed.toDouble() / compressed.toDouble() else 1.0
                        val encodings = rs.stringOpt("encodings").uppercase()
                        val isDict = encodings.contains("DICTIONARY")
                        val bloomOffset = rs.stringOpt("bloom_filter_offset").toLongOrNull() ?: 0L
                        val minStat = rs.stringOpt("stats_min_value").ifBlank { rs.stringOpt("stats_min") }.ifBlank { "-" }
                        val maxStat = rs.stringOpt("stats_max_value").ifBlank { rs.stringOpt("stats_max") }.ifBlank { "-" }

                        val colMeta = ParquetColumnMetadata(
                            name = colName,
                            physicalType = physicalType,
                            logicalType = logicalType,
                            compressionCodec = codec,
                            uncompressedBytes = uncompressed,
                            compressedBytes = compressed,
                            compressionRatio = ratio,
                            isDictionaryEncoded = isDict,
                            hasBloomFilter = bloomOffset > 0L,
                            minStat = minStat,
                            maxStat = maxStat
                        )
                        rgColumnsMap.getOrPut(rgId) { mutableListOf() }.add(colMeta)
                    }
                }
            }
        }

        val rowGroups = rgColumnsMap.entries.map { (rgId, cols) ->
            val uncompressed = cols.sumOf { it.uncompressedBytes }
            val compressed = cols.sumOf { it.compressedBytes }
            val ratio = if (compressed > 0L) uncompressed.toDouble() / compressed.toDouble() else 1.0
            ParquetRowGroupMetadata(
                ordinal = rgId + 1,
                rowCount = rgRowsMap[rgId] ?: 0L,
                totalByteSize = uncompressed,
                compressedByteSize = compressed,
                compressionRatio = ratio,
                columns = cols
            )
        }

        val aggregatedCols = rowGroups.flatMap { it.columns }
            .groupBy { it.name }
            .map { (colName, chunks) ->
                val totalUncompressed = chunks.sumOf { it.uncompressedBytes }
                val totalCompressed = chunks.sumOf { it.compressedBytes }
                val ratio = if (totalCompressed > 0L) totalUncompressed.toDouble() / totalCompressed.toDouble() else 1.0
                val first = chunks.first()
                ParquetColumnMetadata(
                    name = colName,
                    physicalType = first.physicalType,
                    logicalType = first.logicalType,
                    compressionCodec = first.compressionCodec,
                    uncompressedBytes = totalUncompressed,
                    compressedBytes = totalCompressed,
                    compressionRatio = ratio,
                    isDictionaryEncoded = chunks.any { it.isDictionaryEncoded },
                    hasBloomFilter = chunks.any { it.hasBloomFilter },
                    minStat = chunks.mapNotNull { it.minStat.takeIf { s -> s != "-" } }.minOrNull() ?: "-",
                    maxStat = chunks.mapNotNull { it.maxStat.takeIf { s -> s != "-" } }.maxOrNull() ?: "-"
                )
            }

        val totalUncompressed = rowGroups.sumOf { it.totalByteSize }
        val totalCompressed = rowGroups.sumOf { it.compressedByteSize }
        val overallRatio = if (totalCompressed > 0L) totalUncompressed.toDouble() / totalCompressed.toDouble() else 1.0
        val totalRows = totalRowsFromFileMeta.takeIf { it > 0L } ?: rowGroups.sumOf { it.rowCount }
        val primaryCodec = aggregatedCols.groupingBy { it.compressionCodec }.eachCount().maxByOrNull { it.value }?.key ?: "UNKNOWN"

        return ParquetInspectionReport(
            fileName = file.name,
            fileSizeBytes = fileSize,
            totalRows = totalRows,
            rowGroupCount = rowGroups.size,
            overallCompressionRatio = overallRatio,
            primaryCodec = primaryCodec,
            createdBy = createdBy,
            rowGroups = rowGroups,
            schemaColumns = aggregatedCols
        )
    }

    private fun emptyReport(file: File, reason: String): ParquetInspectionReport {
        return ParquetInspectionReport(
            fileName = file.name,
            fileSizeBytes = if (file.isFile) file.length() else 0L,
            totalRows = 0L,
            rowGroupCount = 0,
            overallCompressionRatio = 1.0,
            primaryCodec = "N/A",
            createdBy = reason,
            rowGroups = emptyList(),
            schemaColumns = emptyList()
        )
    }

    private fun ResultSet.stringOpt(col: String): String {
        return runCatching {
            val idx = findColumn(col)
            getObject(idx)?.toString() ?: ""
        }.getOrDefault("")
    }

    private fun ResultSet.longOpt(col: String): Long {
        return runCatching {
            val idx = findColumn(col)
            (getObject(idx) as? Number)?.toLong() ?: getObject(idx)?.toString()?.toLongOrNull() ?: 0L
        }.getOrDefault(0L)
    }
}
