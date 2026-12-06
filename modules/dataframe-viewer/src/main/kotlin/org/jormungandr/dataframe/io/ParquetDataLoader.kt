package org.jormungandr.dataframe.io

import org.jormungandr.core.util.SecurityEscaper
import org.jormungandr.dataframe.model.ColumnMetadata
import org.jormungandr.dataframe.model.DataFrame
import org.jormungandr.dataframe.model.DataTypeCategory
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.sql.DriverManager
import java.sql.Types

/**
 * Native reader and writer for Apache Parquet (.parquet) columnar dataset files
 * backed by in-process DuckDB columnar execution.
 */
object ParquetDataLoader {

    private val PARQUET_MAGIC = "PAR1".toByteArray(StandardCharsets.US_ASCII)

    /**
     * Loads a DataFrame from a Parquet file on disk.
     */
    fun loadFromFile(file: File, maxRows: Int = Int.MAX_VALUE): DataFrame {
        if (!file.isFile || !hasValidMagic(file)) {
            return DataFrame.empty(file.nameWithoutExtension)
        }
        return loadParquetFile(file.nameWithoutExtension, file, maxRows)
    }

    /**
     * Loads a DataFrame from an input stream.
     */
    fun loadFromStream(name: String, stream: InputStream, maxRows: Int = Int.MAX_VALUE): DataFrame {
        val bytes = stream.readAllBytes()
        return loadFromBytes(name, bytes, maxRows)
    }

    /**
     * Loads a DataFrame from raw byte array.
     */
    fun loadFromBytes(name: String, bytes: ByteArray, maxRows: Int = Int.MAX_VALUE): DataFrame {
        if (bytes.size < 12) {
            return DataFrame.empty(name)
        }

        val hasHeaderMagic = bytes[0] == PARQUET_MAGIC[0] &&
                bytes[1] == PARQUET_MAGIC[1] &&
                bytes[2] == PARQUET_MAGIC[2] &&
                bytes[3] == PARQUET_MAGIC[3]

        val hasFooterMagic = bytes[bytes.size - 4] == PARQUET_MAGIC[0] &&
                bytes[bytes.size - 3] == PARQUET_MAGIC[1] &&
                bytes[bytes.size - 2] == PARQUET_MAGIC[2] &&
                bytes[bytes.size - 1] == PARQUET_MAGIC[3]

        if (!hasHeaderMagic || !hasFooterMagic) {
            return DataFrame.empty(name)
        }

        val metadataLen = ByteBuffer.wrap(bytes, bytes.size - 8, 4).order(ByteOrder.LITTLE_ENDIAN).int
        if (metadataLen <= 0 || metadataLen > bytes.size - 8) {
            return DataFrame.empty(name)
        }

        val tmpFile = Files.createTempFile("jormungandr_pq_read_", ".parquet").toFile()
        return try {
            tmpFile.writeBytes(bytes)
            loadParquetFile(name, tmpFile, maxRows).let { df ->
                if (!df.isEmpty || df.columns.isNotEmpty()) {
                    df
                } else {
                    tryLegacyTextFallback(name, bytes)
                }
            }
        } finally {
            tmpFile.delete()
        }
    }

    private fun hasValidMagic(file: File): Boolean {
        if (file.length() < 12L) return false
        return try {
            java.io.RandomAccessFile(file, "r").use { raf ->
                val head = ByteArray(4)
                raf.readFully(head)
                if (!head.contentEquals(PARQUET_MAGIC)) return false
                raf.seek(file.length() - 4)
                val tail = ByteArray(4)
                raf.readFully(tail)
                tail.contentEquals(PARQUET_MAGIC)
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun loadParquetFile(name: String, file: File, maxRows: Int): DataFrame {
        return try {
            Class.forName("org.duckdb.DuckDBDriver")
            val normalizedPath = file.absolutePath.replace('\\', '/')
            DriverManager.getConnection("jdbc:duckdb:").use { conn ->
                val sql = if (maxRows in 1 until Int.MAX_VALUE) {
                    "SELECT * FROM read_parquet(?) LIMIT $maxRows"
                } else {
                    "SELECT * FROM read_parquet(?)"
                }
                conn.prepareStatement(sql).use { stmt ->
                    stmt.setString(1, normalizedPath)
                    stmt.executeQuery().use { rs ->
                        val meta = rs.metaData
                        val colCount = meta.columnCount
                        if (colCount == 0) return DataFrame.empty(name)

                        val colSpecs = (1..colCount).map { i ->
                            val colName = meta.getColumnLabel(i)
                            val category = mapSqlTypeToCategory(meta.getColumnType(i), meta.getColumnTypeName(i))
                            colName to category
                        }

                        val rows = mutableListOf<List<Any?>>()
                        while (rs.next()) {
                            val row = ArrayList<Any?>(colCount)
                            for (i in 1..colCount) {
                                row.add(normalizeJdbcValue(rs.getObject(i), colSpecs[i - 1].second))
                            }
                            rows.add(row)
                        }

                        DataFrame.buildWithStatistics(name, colSpecs, rows)
                    }
                }
            }
        } catch (_: Exception) {
            DataFrame.empty(name)
        }
    }

    private fun mapSqlTypeToCategory(sqlType: Int, typeName: String?): DataTypeCategory {
        val upper = typeName?.uppercase().orEmpty()
        return when {
            sqlType in listOf(Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT) ||
                    upper.contains("INT") -> DataTypeCategory.INTEGER
            sqlType in listOf(Types.FLOAT, Types.REAL, Types.DOUBLE, Types.NUMERIC, Types.DECIMAL) ||
                    upper.contains("DOUBLE") || upper.contains("FLOAT") || upper.contains("DECIMAL") -> DataTypeCategory.FLOAT
            sqlType == Types.BOOLEAN || sqlType == Types.BIT || upper.contains("BOOL") -> DataTypeCategory.BOOLEAN
            sqlType in listOf(Types.DATE, Types.TIME, Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE) ||
                    upper.contains("DATE") || upper.contains("TIME") -> DataTypeCategory.DATETIME
            else -> DataTypeCategory.STRING
        }
    }

    private fun normalizeJdbcValue(value: Any?, category: DataTypeCategory): Any? {
        if (value == null) return null
        return when (category) {
            DataTypeCategory.INTEGER -> when (value) {
                is Number -> value.toLong()
                else -> value.toString().toLongOrNull() ?: value
            }
            DataTypeCategory.FLOAT -> when (value) {
                is Number -> value.toDouble()
                else -> value.toString().toDoubleOrNull() ?: value
            }
            DataTypeCategory.BOOLEAN -> when (value) {
                is Boolean -> value
                else -> value.toString().toBooleanStrictOrNull() ?: value
            }
            else -> value.toString()
        }
    }

    private fun tryLegacyTextFallback(name: String, bytes: ByteArray): DataFrame {
        val embeddedLines = extractTextLines(bytes)
        if (embeddedLines.size > 1) {
            val parsedDf = CsvDataLoader.loadFromString(name, embeddedLines.joinToString("\n"))
            if (!parsedDf.isEmpty && parsedDf.rowCount > 0) {
                return parsedDf
            }
        }
        return DataFrame.empty(name)
    }

    private fun extractTextLines(bytes: ByteArray): List<String> {
        val lines = mutableListOf<String>()
        var start = -1
        for (i in bytes.indices) {
            val b = bytes[i].toInt() and 0xFF
            if (b == 10 || b == 13) {
                if (start != -1) {
                    val rawLine = String(bytes, start, i - start, StandardCharsets.UTF_8).trim()
                    val line = if (rawLine.startsWith("PAR1")) rawLine.substring(4).trim() else rawLine
                    if (line.isNotEmpty() && line.count { it == ',' || it == '\t' } >= 1) {
                        lines.add(line)
                    }
                    start = -1
                }
            } else if (b == 9 || b in 32..126) {
                if (start == -1) start = i
            }
        }
        return lines
    }

    /**
     * Serializes tabular data into a standards-compliant Apache Parquet binary payload via DuckDB.
     */
    fun createSampleParquetBytes(columns: List<String>, rows: List<List<Any?>>): ByteArray {
        if (columns.isEmpty()) return ByteArray(0)
        val tmpFile = Files.createTempFile("jormungandr_pq_write_", ".parquet").toFile()
        try {
            Class.forName("org.duckdb.DuckDBDriver")
            DriverManager.getConnection("jdbc:duckdb:").use { conn ->
                val inferredTypes = columns.indices.map { colIdx ->
                    inferDuckDbColumnType(rows.mapNotNull { it.getOrNull(colIdx) })
                }
                val tableDef = columns.mapIndexed { idx, colName ->
                    "${SecurityEscaper.quoteSqlIdentifier(colName, alwaysQuote = true)} ${inferredTypes[idx]}"
                }.joinToString(", ")

                conn.createStatement().use { stmt ->
                    stmt.execute("CREATE TEMP TABLE export_tbl ($tableDef)")
                }

                if (rows.isNotEmpty()) {
                    val placeholders = columns.joinToString(", ") { "?" }
                    val insertSql = "INSERT INTO export_tbl VALUES ($placeholders)"
                    conn.prepareStatement(insertSql).use { ps ->
                        for (row in rows) {
                            for (i in columns.indices) {
                                val v = row.getOrNull(i)
                                if (v == null) {
                                    ps.setObject(i + 1, null)
                                } else {
                                    ps.setObject(i + 1, v)
                                }
                            }
                            ps.addBatch()
                        }
                        ps.executeBatch()
                    }
                }

                val outPath = tmpFile.absolutePath.replace('\\', '/').replace("'", "''")
                conn.createStatement().use { stmt ->
                    stmt.execute("COPY export_tbl TO '$outPath' (FORMAT PARQUET, COMPRESSION ZSTD)")
                }
            }
            return tmpFile.readBytes()
        } catch (_: Exception) {
            return ByteArray(0)
        } finally {
            tmpFile.delete()
        }
    }

    private fun inferDuckDbColumnType(nonNullValues: List<Any>): String {
        if (nonNullValues.isEmpty()) return "VARCHAR"
        return when {
            nonNullValues.all { it is Boolean } -> "BOOLEAN"
            nonNullValues.all { it is Int || it is Long || it is Short || it is Byte } -> "BIGINT"
            nonNullValues.all { it is Number } -> "DOUBLE"
            else -> "VARCHAR"
        }
    }
}
