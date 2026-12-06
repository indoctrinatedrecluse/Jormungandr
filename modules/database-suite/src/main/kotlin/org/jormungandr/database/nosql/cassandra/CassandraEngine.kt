package org.jormungandr.database.nosql.cassandra

import org.jormungandr.database.model.ConnectionConfig
import org.jormungandr.database.model.QueryResult
import org.jormungandr.dataframe.model.DataFrame
import org.jormungandr.dataframe.model.DataTypeCategory
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern

data class CassandraColumn(
    val name: String,
    val typeName: String,
    val category: DataTypeCategory,
    val isPartitionKey: Boolean = false,
    val isClusteringKey: Boolean = false
)

data class CassandraTable(
    val name: String,
    val keyspace: String,
    val columns: List<CassandraColumn>
)

data class CassandraKeyspace(
    val name: String,
    val replicationStrategy: String,
    val tables: List<CassandraTable>
)

/**
 * Apache Cassandra / ScyllaDB wide-column engine executing CQL statements
 * and converting Cassandra partition-key data models into DataFrames.
 */
object CassandraEngine {

    private val keyspaces = ConcurrentHashMap<String, CassandraKeyspace>()
    private val tableData = ConcurrentHashMap<String, MutableList<List<Any?>>>()

    init {
        seedSampleData()
    }

    private fun seedSampleData() {
        // Keyspace 1: ecommerce_ks
        val userSessionsCols = listOf(
            CassandraColumn("session_id", "text", DataTypeCategory.STRING, isPartitionKey = true),
            CassandraColumn("event_time", "timestamp", DataTypeCategory.DATETIME, isClusteringKey = true),
            CassandraColumn("user_id", "int", DataTypeCategory.INTEGER),
            CassandraColumn("ip_address", "text", DataTypeCategory.STRING),
            CassandraColumn("action", "text", DataTypeCategory.STRING),
            CassandraColumn("duration_ms", "int", DataTypeCategory.INTEGER)
        )
        val userSessionsTable = CassandraTable("user_sessions", "ecommerce_ks", userSessionsCols)

        val orderHistoryCols = listOf(
            CassandraColumn("customer_id", "int", DataTypeCategory.INTEGER, isPartitionKey = true),
            CassandraColumn("order_id", "text", DataTypeCategory.STRING, isClusteringKey = true),
            CassandraColumn("order_date", "timestamp", DataTypeCategory.DATETIME),
            CassandraColumn("total_amount", "double", DataTypeCategory.FLOAT),
            CassandraColumn("status", "text", DataTypeCategory.STRING)
        )
        val orderHistoryTable = CassandraTable("order_history", "ecommerce_ks", orderHistoryCols)

        val ecomKs = CassandraKeyspace(
            "ecommerce_ks",
            "SimpleStrategy (replication_factor = 3)",
            listOf(userSessionsTable, orderHistoryTable)
        )
        keyspaces["ecommerce_ks"] = ecomKs

        val sessionRows = mutableListOf<List<Any?>>(
            listOf("sess_a109", "2026-10-05 14:02:11", 1001, "192.168.1.10", "view_item", 450),
            listOf("sess_a109", "2026-10-05 14:03:05", 1001, "192.168.1.10", "add_to_cart", 120),
            listOf("sess_b220", "2026-10-05 14:15:30", 1045, "10.0.0.55", "login", 890),
            listOf("sess_c331", "2026-10-05 14:22:45", 1088, "172.16.4.12", "checkout", 2300),
            listOf("sess_d442", "2026-10-05 14:30:10", 1120, "192.168.2.80", "search", 310)
        )
        tableData["ecommerce_ks.user_sessions"] = sessionRows

        val orderRows = mutableListOf<List<Any?>>(
            listOf(1001, "ord_901", "2026-10-05 12:30:00", 299.99, "DELIVERED"),
            listOf(1001, "ord_904", "2026-10-05 14:10:00", 85.50, "PROCESSING"),
            listOf(1045, "ord_902", "2026-10-05 13:00:00", 1450.00, "SHIPPED"),
            listOf(1088, "ord_903", "2026-10-05 13:45:00", 120.50, "DELIVERED")
        )
        tableData["ecommerce_ks.order_history"] = orderRows

        // Keyspace 2: telemetry_ks
        val telemetryCols = listOf(
            CassandraColumn("device_id", "text", DataTypeCategory.STRING, isPartitionKey = true),
            CassandraColumn("recorded_at", "timestamp", DataTypeCategory.DATETIME, isClusteringKey = true),
            CassandraColumn("temperature_c", "double", DataTypeCategory.FLOAT),
            CassandraColumn("voltage_v", "double", DataTypeCategory.FLOAT),
            CassandraColumn("cpu_load", "double", DataTypeCategory.FLOAT)
        )
        val telemetryTable = CassandraTable("device_metrics", "telemetry_ks", telemetryCols)
        val telemetryKs = CassandraKeyspace(
            "telemetry_ks",
            "NetworkTopologyStrategy (dc1 = 3)",
            listOf(telemetryTable)
        )
        keyspaces["telemetry_ks"] = telemetryKs

        val metricsRows = mutableListOf<List<Any?>>(
            listOf("edge_node_01", "2026-10-05 15:00:00", 42.5, 3.31, 0.45),
            listOf("edge_node_01", "2026-10-05 15:01:00", 43.1, 3.30, 0.52),
            listOf("edge_node_02", "2026-10-05 15:00:00", 38.2, 3.29, 0.28),
            listOf("edge_node_03", "2026-10-05 15:00:00", 55.8, 3.25, 0.89)
        )
        tableData["telemetry_ks.device_metrics"] = metricsRows
    }

    fun testConnection(config: ConnectionConfig): Boolean {
        return runCatching {
            val host = config.host.ifBlank { "127.0.0.1" }
            val port = config.port.takeIf { it in 1..65535 } ?: 9042
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), 2000)
                socket.soTimeout = 3000
                // Send CQL Binary v4 OPTIONS frame (version=0x04, flags=0, stream=1, opcode=0x05, len=0)
                val out = socket.getOutputStream()
                out.write(byteArrayOf(0x04, 0x00, 0x00, 0x01, 0x05, 0x00, 0x00, 0x00, 0x00))
                out.flush()
                val reply = readCqlFrame(socket.getInputStream())
                // Opcode 0x06 = SUPPORTED
                reply.first == 0x06
            }
        }.getOrDefault(false)
    }

    fun connect(config: ConnectionConfig) {
        check(testConnection(config)) {
            "Cassandra node did not respond to CQL v4 OPTIONS at ${config.host}:${config.port}"
        }
    }

    fun listKeyspaces(config: ConnectionConfig? = null): List<CassandraKeyspace> {
        if (config != null && config.host.isNotBlank()) {
            val ksRes = executeCql(config, "SELECT keyspace_name FROM system_schema.keyspaces", 100)
            if (ksRes.isSuccess && ksRes.dataFrame != null) {
                val tblRes = executeCql(config, "SELECT keyspace_name, table_name FROM system_schema.tables", 500)
                val colRes = executeCql(config, "SELECT keyspace_name, table_name, column_name, type, kind FROM system_schema.columns", 2000)

                val colsByTable = mutableMapOf<Pair<String, String>, MutableList<CassandraColumn>>()
                colRes.dataFrame?.rows?.forEach { r ->
                    val ks = r.getOrNull(0)?.toString().orEmpty()
                    val tbl = r.getOrNull(1)?.toString().orEmpty()
                    val col = r.getOrNull(2)?.toString().orEmpty()
                    val ctype = r.getOrNull(3)?.toString() ?: "text"
                    val kind = r.getOrNull(4)?.toString()?.lowercase().orEmpty()
                    colsByTable.getOrPut(ks to tbl) { mutableListOf() }.add(
                        CassandraColumn(
                            name = col,
                            typeName = ctype,
                            category = mapCqlTypeToCategory(ctype),
                            isPartitionKey = kind == "partition_key",
                            isClusteringKey = kind == "clustering"
                        )
                    )
                }

                val tablesByKs = mutableMapOf<String, MutableList<CassandraTable>>()
                tblRes.dataFrame?.rows?.forEach { r ->
                    val ks = r.getOrNull(0)?.toString().orEmpty()
                    val tbl = r.getOrNull(1)?.toString().orEmpty()
                    tablesByKs.getOrPut(ks) { mutableListOf() }.add(
                        CassandraTable(tbl, ks, colsByTable[ks to tbl] ?: emptyList())
                    )
                }

                return ksRes.dataFrame!!.rows.mapNotNull { r ->
                    val ks = r.getOrNull(0)?.toString() ?: return@mapNotNull null
                    CassandraKeyspace(ks, "Cluster Schema", tablesByKs[ks] ?: emptyList())
                }.sortedBy { it.name }
            }
        }
        return keyspaces.values.sortedBy { it.name }
    }

    fun getTable(keyspace: String, table: String): CassandraTable? {
        return keyspaces[keyspace]?.tables?.find { it.name.equals(table, ignoreCase = true) }
    }

    fun executeCql(
        config: ConnectionConfig? = null,
        cql: String,
        maxRows: Int = 100
    ): QueryResult {
        val startTime = System.currentTimeMillis()
        if (config != null && config.host.isNotBlank()) {
            return executeLiveCql(config, cql, maxRows, startTime)
        }

        val trimmed = cql.trim().trimEnd(';')

        return try {
            val selectPattern = Pattern.compile("(?i)^SELECT\\s+(.+?)\\s+FROM\\s+([a-zA-Z0-9_]+)(\\.([a-zA-Z0-9_]+))?(\\s+WHERE\\s+(.+?))?(\\s+ALLOW\\s+FILTERING)?(\\s+LIMIT\\s+(\\d+))?${'$'}")
            val matcher = selectPattern.matcher(trimmed)

            if (matcher.find()) {
                val p1 = matcher.group(2)
                val p2 = matcher.group(4)
                val ksName = if (p2 != null) p1 else (config?.databaseName?.ifBlank { "ecommerce_ks" } ?: "ecommerce_ks")
                val tblName = p2 ?: p1

                val table = getTable(ksName, tblName)
                var rows: List<List<Any?>> = tableData["$ksName.$tblName"] ?: mutableListOf()

                // Apply simple WHERE col = val filtering in local sandbox mode
                val whereExpr = matcher.group(6)
                if (!whereExpr.isNullOrBlank() && table != null) {
                    val eqMatcher = Pattern.compile("""([a-zA-Z0-9_]+)\s*=\s*(['"]?[^'"]+['"]?)""").matcher(whereExpr)
                    if (eqMatcher.find()) {
                        val colName = eqMatcher.group(1)
                        val target = eqMatcher.group(2).trim().removeSurrounding("'").removeSurrounding("\"")
                        val colIdx = table.columns.indexOfFirst { it.name.equals(colName, ignoreCase = true) }
                        if (colIdx >= 0) {
                            rows = rows.filter { it.getOrNull(colIdx)?.toString().equals(target, ignoreCase = true) }
                        }
                    }
                }

                val colDescs = table?.columns?.map { it.name to it.category }
                    ?: listOf("result" to DataTypeCategory.STRING)

                val limitStr = matcher.group(9)
                val effectiveLimit = limitStr?.toIntOrNull()?.coerceAtMost(maxRows) ?: maxRows
                val limitedRows = rows.take(effectiveLimit)

                val df = DataFrame.buildWithStatistics(tblName, colDescs, limitedRows)

                QueryResult(
                    query = cql,
                    isSuccess = true,
                    dataFrame = df,
                    rowsAffected = df.rowCount,
                    executionTimeMs = System.currentTimeMillis() - startTime
                )
            } else if (trimmed.startsWith("INSERT", ignoreCase = true)) {
                val insertPattern = Pattern.compile("""(?i)^INSERT\s+INTO\s+([a-zA-Z0-9_]+)(?:\.([a-zA-Z0-9_]+))?\s*\(([^)]+)\)\s*VALUES\s*\((.+)\)$""")
                val insMatcher = insertPattern.matcher(trimmed)
                if (insMatcher.find()) {
                    val g1 = insMatcher.group(1)
                    val g2 = insMatcher.group(2)
                    val ksName = if (g2 != null) g1 else "ecommerce_ks"
                    val tblName = g2 ?: g1
                    val colNames = insMatcher.group(3).split(',').map { it.trim() }
                    val rawVals = insMatcher.group(4).split(',').map { it.trim().removeSurrounding("'") }
                    val table = getTable(ksName, tblName)
                    if (table != null) {
                        val row = table.columns.map { col ->
                            val idx = colNames.indexOfFirst { it.equals(col.name, ignoreCase = true) }
                            val raw = if (idx >= 0) rawVals.getOrNull(idx) else null
                            when (col.category) {
                                DataTypeCategory.INTEGER -> raw?.toLongOrNull()
                                DataTypeCategory.FLOAT -> raw?.toDoubleOrNull()
                                else -> raw
                            }
                        }
                        tableData.getOrPut("$ksName.$tblName") { mutableListOf() }.add(row)
                    }
                }
                QueryResult(
                    query = cql,
                    isSuccess = true,
                    dataFrame = DataFrame.empty("cql_insert"),
                    rowsAffected = 1,
                    executionTimeMs = System.currentTimeMillis() - startTime
                )
            } else {
                QueryResult(
                    query = cql,
                    isSuccess = true,
                    dataFrame = DataFrame.empty("cql_output"),
                    rowsAffected = 0,
                    executionTimeMs = System.currentTimeMillis() - startTime
                )
            }
        } catch (e: Exception) {
            QueryResult(
                query = cql,
                isSuccess = false,
                dataFrame = null,
                rowsAffected = 0,
                executionTimeMs = System.currentTimeMillis() - startTime,
                errorMessage = e.message ?: "CQL execution error"
            )
        }
    }

    // -------------------------------------------------------------------------
    // Native CQL Binary Protocol v4 Wire Client
    // -------------------------------------------------------------------------

    private fun executeLiveCql(
        config: ConnectionConfig,
        cql: String,
        maxRows: Int,
        startTime: Long
    ): QueryResult {
        return try {
            val host = config.host.ifBlank { "127.0.0.1" }
            val port = config.port.takeIf { it in 1..65535 } ?: 9042
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), 2500)
                socket.soTimeout = 6000
                val out = socket.getOutputStream()
                val input = socket.getInputStream()

                // 1. STARTUP {"CQL_VERSION":"3.0.0"}
                val startupBody = encodeCqlStringMap(mapOf("CQL_VERSION" to "3.0.0"))
                writeCqlFrame(out, stream = 1, opcode = 0x01, body = startupBody)
                var reply = readCqlFrame(input)
                if (reply.first == 0x03) { // AUTHENTICATE
                    val user = config.username.toByteArray(StandardCharsets.UTF_8)
                    val pwd = config.resolvePassword().toByteArray(StandardCharsets.UTF_8)
                    val saslPlain = ByteArray(1 + user.size + 1 + pwd.size)
                    System.arraycopy(user, 0, saslPlain, 1, user.size)
                    System.arraycopy(pwd, 0, saslPlain, 2 + user.size, pwd.size)
                    val authBody = ByteBuffer.allocate(4 + saslPlain.size).order(ByteOrder.BIG_ENDIAN)
                        .putInt(saslPlain.size).put(saslPlain).array()
                    writeCqlFrame(out, stream = 2, opcode = 0x0F, body = authBody)
                    reply = readCqlFrame(input)
                }
                if (reply.first == 0x00) {
                    throw IllegalStateException(parseCqlError(reply.second))
                }

                // 2. QUERY (opcode 0x07) with page size = maxRows
                val queryOut = ByteArrayOutputStream()
                val cqlBytes = cql.toByteArray(StandardCharsets.UTF_8)
                queryOut.write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(cqlBytes.size).array())
                queryOut.write(cqlBytes)
                queryOut.write(ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(0x0001).array()) // ONE consistency
                queryOut.write(0x04) // flag: PAGE_SIZE present
                queryOut.write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(maxRows.coerceIn(1, 5000)).array())
                writeCqlFrame(out, stream = 3, opcode = 0x07, body = queryOut.toByteArray())

                val resultReply = readCqlFrame(input)
                if (resultReply.first == 0x00) {
                    throw IllegalStateException(parseCqlError(resultReply.second))
                }

                val df = parseCqlResultFrame(resultReply.second)
                QueryResult(
                    query = cql,
                    isSuccess = true,
                    dataFrame = df,
                    rowsAffected = df.rowCount,
                    executionTimeMs = System.currentTimeMillis() - startTime
                )
            }
        } catch (e: Exception) {
            QueryResult(
                query = cql,
                isSuccess = false,
                dataFrame = null,
                rowsAffected = 0,
                executionTimeMs = System.currentTimeMillis() - startTime,
                errorMessage = e.message ?: "Cassandra CQL execution failed"
            )
        }
    }

    private fun writeCqlFrame(out: java.io.OutputStream, stream: Int, opcode: Int, body: ByteArray) {
        val hdr = ByteBuffer.allocate(9).order(ByteOrder.BIG_ENDIAN)
            .put(0x04.toByte())
            .put(0x00.toByte())
            .putShort(stream.toShort())
            .put(opcode.toByte())
            .putInt(body.size)
            .array()
        out.write(hdr)
        out.write(body)
        out.flush()
    }

    private fun readCqlFrame(input: InputStream): Pair<Int, ByteArray> {
        val hdr = input.readNBytes(9)
        if (hdr.size < 9) throw IllegalStateException("Truncated CQL frame header")
        val bb = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN)
        bb.get() // version
        bb.get() // flags
        bb.short // stream
        val opcode = bb.get().toInt() and 0xFF
        val length = bb.int
        val body = if (length > 0) input.readNBytes(length) else ByteArray(0)
        return opcode to body
    }

    private fun encodeCqlStringMap(map: Map<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(map.size.toShort()).array())
        for ((k, v) in map) {
            val kb = k.toByteArray(StandardCharsets.UTF_8)
            val vb = v.toByteArray(StandardCharsets.UTF_8)
            out.write(ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(kb.size.toShort()).array())
            out.write(kb)
            out.write(ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(vb.size.toShort()).array())
            out.write(vb)
        }
        return out.toByteArray()
    }

    private fun parseCqlError(body: ByteArray): String {
        if (body.size < 6) return "Cassandra Error"
        val bb = ByteBuffer.wrap(body).order(ByteOrder.BIG_ENDIAN)
        val code = bb.int
        val len = bb.short.toInt() and 0xFFFF
        val msgBytes = ByteArray(minOf(len, bb.remaining()))
        bb.get(msgBytes)
        return "CQL Error ($code): ${String(msgBytes, StandardCharsets.UTF_8)}"
    }

    private fun parseCqlResultFrame(body: ByteArray): DataFrame {
        if (body.size < 4) return DataFrame.empty("cql_result")
        val bb = ByteBuffer.wrap(body).order(ByteOrder.BIG_ENDIAN)
        val kind = bb.int
        if (kind != 0x0002) return DataFrame.empty("cql_ok") // not ROWS

        val flags = bb.int
        val colCount = bb.int
        val hasGlobalSpec = (flags and 0x0001) != 0
        val hasMorePages = (flags and 0x0002) != 0
        val noMetadata = (flags and 0x0004) != 0
        if (hasMorePages) {
            val pagingLen = bb.int
            if (pagingLen > 0 && bb.remaining() >= pagingLen) bb.position(bb.position() + pagingLen)
        }
        if (noMetadata || colCount <= 0) return DataFrame.empty("cql_rows")

        fun readShortString(): String {
            val l = bb.short.toInt() and 0xFFFF
            val b = ByteArray(minOf(l, bb.remaining()))
            bb.get(b)
            return String(b, StandardCharsets.UTF_8)
        }

        if (hasGlobalSpec) {
            readShortString() // ks
            readShortString() // table
        }

        val colSpecs = ArrayList<Triple<String, Int, DataTypeCategory>>(colCount)
        for (i in 0 until colCount) {
            if (!hasGlobalSpec) {
                readShortString(); readShortString()
            }
            val colName = readShortString()
            val optionId = bb.short.toInt() and 0xFFFF
            if (optionId == 0x0000) readShortString() // custom type class name
            colSpecs.add(Triple(colName, optionId, mapCqlOptionIdToCategory(optionId)))
        }

        val rowCount = bb.int
        val rows = ArrayList<List<Any?>>(maxOf(rowCount, 0))
        for (r in 0 until rowCount) {
            val row = ArrayList<Any?>(colCount)
            for (c in 0 until colCount) {
                val cellLen = bb.int
                if (cellLen < 0) {
                    row.add(null)
                } else {
                    val cellBytes = ByteArray(minOf(cellLen, bb.remaining()))
                    bb.get(cellBytes)
                    row.add(decodeCqlCellValue(colSpecs[c].second, cellBytes))
                }
            }
            rows.add(row)
        }
        return DataFrame.buildWithStatistics("cql_result", colSpecs.map { it.first to it.third }, rows)
    }

    private fun decodeCqlCellValue(optionId: Int, bytes: ByteArray): Any? = when (optionId) {
        0x0009 -> if (bytes.size == 4) ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN).int else String(bytes, StandardCharsets.UTF_8)
        0x0002, 0x000B -> if (bytes.size == 8) ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN).long else String(bytes, StandardCharsets.UTF_8)
        0x0007 -> if (bytes.size == 8) ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN).double else String(bytes, StandardCharsets.UTF_8)
        0x0008 -> if (bytes.size == 4) ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN).float.toDouble() else String(bytes, StandardCharsets.UTF_8)
        0x0004 -> bytes.isNotEmpty() && bytes[0] != 0.toByte()
        else -> String(bytes, StandardCharsets.UTF_8)
    }

    private fun mapCqlOptionIdToCategory(optionId: Int): DataTypeCategory = when (optionId) {
        0x0002, 0x0005, 0x0009 -> DataTypeCategory.INTEGER
        0x0006, 0x0007, 0x0008 -> DataTypeCategory.FLOAT
        0x0004 -> DataTypeCategory.BOOLEAN
        0x000B, 0x0011, 0x0012 -> DataTypeCategory.DATETIME
        else -> DataTypeCategory.STRING
    }

    private fun mapCqlTypeToCategory(typeName: String): DataTypeCategory {
        val lower = typeName.lowercase()
        return when {
            lower.contains("int") || lower == "counter" -> DataTypeCategory.INTEGER
            lower in listOf("double", "float", "decimal") -> DataTypeCategory.FLOAT
            lower == "boolean" -> DataTypeCategory.BOOLEAN
            lower in listOf("timestamp", "date", "time") -> DataTypeCategory.DATETIME
            else -> DataTypeCategory.STRING
        }
    }

    val TEMPLATE_SELECT_PK = """
        SELECT session_id, event_time, user_id, action, duration_ms
        FROM ecommerce_ks.user_sessions
        WHERE session_id = 'sess_a109'
        LIMIT 50;
    """.trimIndent()

    val TEMPLATE_CREATE_KEYSPACE = """
        CREATE KEYSPACE IF NOT EXISTS analytics_ks
        WITH replication = {
            'class': 'NetworkTopologyStrategy',
            'datacenter1': 3
        } AND durable_writes = true;
    """.trimIndent()

    val TEMPLATE_CREATE_TABLE = """
        CREATE TABLE IF NOT EXISTS telemetry_ks.sensor_events (
            sensor_id text,
            event_date date,
            event_timestamp timestamp,
            reading_value double,
            status_flag text,
            PRIMARY KEY ((sensor_id, event_date), event_timestamp)
        ) WITH CLUSTERING ORDER BY (event_timestamp DESC);
    """.trimIndent()

    val TEMPLATE_BATCH_INSERT = """
        BEGIN BATCH
            INSERT INTO ecommerce_ks.user_sessions (session_id, event_time, user_id, action, duration_ms)
            VALUES ('sess_e553', toTimestamp(now()), 1205, 'view_cart', 180);
            
            INSERT INTO ecommerce_ks.user_sessions (session_id, event_time, user_id, action, duration_ms)
            VALUES ('sess_e553', toTimestamp(now()), 1205, 'apply_coupon', 240);
        APPLY BATCH;
    """.trimIndent()
}
