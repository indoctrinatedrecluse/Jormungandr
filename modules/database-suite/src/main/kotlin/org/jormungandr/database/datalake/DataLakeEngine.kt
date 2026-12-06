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

package org.jormungandr.database.datalake

import com.google.gson.JsonParser
import com.intellij.openapi.application.ApplicationManager
import org.jormungandr.core.util.SecurityEscaper
import org.jormungandr.database.engine.DatabaseConnectionManager
import org.jormungandr.database.engine.SqlQueryExecutor
import org.jormungandr.database.model.ConnectionConfig
import org.jormungandr.database.model.DatabaseDialect
import org.jormungandr.dataframe.model.DataFrame
import org.jormungandr.dataframe.model.DataTypeCategory
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.text.DecimalFormat
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Supported storage cloud providers.
 */
enum class StorageProvider(val displayName: String, val scheme: String) {
    AMAZON_S3("Amazon S3 & MinIO", "s3"),
    GOOGLE_CLOUD_STORAGE("Google Cloud Storage", "gs"),
    HTTP_REST("Remote HTTP / REST Endpoint", "https"),
    AZURE_BLOB("Azure Blob Storage", "az")
}

/**
 * Storage formats recognized in remote data lake explorer.
 */
enum class StorageFormat(val extension: String, val displayName: String, val badge: String) {
    PARQUET(".parquet", "Apache Parquet", "PARQUET"),
    CSV(".csv", "Comma Separated Values", "CSV"),
    JSONL(".jsonl", "Newline Delimited JSON", "JSONL"),
    DELTA_LAKE("_delta_log", "Delta Lake Table", "DELTA"),
    ICEBERG("metadata.json", "Apache Iceberg Table", "ICEBERG"),
    UNKNOWN("", "Binary / Unknown", "FILE")
}

/**
 * Represents an object or partition prefix in remote storage.
 */
data class RemoteObjectItem(
    val key: String,
    val sizeBytes: Long,
    val lastModified: String,
    val format: StorageFormat,
    val isPrefix: Boolean = false,
    val uri: String,
    val etag: String? = null
) {
    val sizeFormatted: String
        get() {
            if (isPrefix) return "DIR"
            if (sizeBytes <= 0) return "0 B"
            val units = arrayOf("B", "KB", "MB", "GB", "TB", "PB", "EB")
            val digitGroups = (Math.log10(sizeBytes.toDouble()) / Math.log10(1024.0)).toInt().coerceIn(0, units.lastIndex)
            return DecimalFormat("#,##0.#").format(sizeBytes / Math.pow(1024.0, digitGroups.toDouble())) + " " + units[digitGroups]
        }

    val name: String
        get() = key.trimEnd('/').substringAfterLast('/')
}

/**
 * Data Lake Explorer Engine providing object listing, in-memory stream previewing,
 * zero-copy DuckDB execution, and reproducible Python reader pipelines.
 */
object DataLakeEngine {

    fun testConnection(config: ConnectionConfig): Boolean {
        val bucket = config.databaseName.ifBlank { config.host.ifBlank { "analytics-data-lake" } }
        if (bucket == "analytics-data-lake" && config.customJdbcUrl.isNullOrBlank()) return true
        if (runCatching { val cls = Class.forName("org.jormungandr.shell.offline.OfflineModeService"); val svc = ApplicationManager.getApplication()?.getService(cls); svc != null && (cls.getMethod("isOfflineModeEnabled").invoke(svc) as? Boolean) == true }.getOrDefault(false)) return false
        return runCatching {
            val probeUrl = resolveEndpointUrl(config, "")
            val uri = SecurityEscaper.validateHttpUri(probeUrl, blockLinkLocal = true).getOrThrow()
            val conn = (uri.toURL().openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                requestMethod = "HEAD"
                connectTimeout = 3000
                readTimeout = 3000
            }
            try {
                conn.responseCode in 200..405
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(false)
    }

    private fun resolveEndpointUrl(config: ConnectionConfig, prefix: String): String {
        val custom = config.customJdbcUrl?.trim().orEmpty()
        val provider = getProvider(config)
        val bucket = config.databaseName.ifBlank { "data-lake" }
        val encodedPrefix = URLEncoder.encode(prefix, StandardCharsets.UTF_8)
        return when {
            custom.startsWith("http://", ignoreCase = true) || custom.startsWith("https://", ignoreCase = true) -> custom
            provider == StorageProvider.GOOGLE_CLOUD_STORAGE -> {
                val base = if (config.host.isNotBlank() && config.host != "storage.googleapis.com") {
                    "https://${config.host.trimEnd('/')}"
                } else "https://storage.googleapis.com"
                "$base/storage/v1/b/$bucket/o?delimiter=/&prefix=$encodedPrefix"
            }
            else -> {
                val endpoint = config.host.ifBlank { "$bucket.s3.amazonaws.com" }.trimEnd('/')
                val scheme = if (endpoint.startsWith("http")) "" else "https://"
                "$scheme$endpoint/?list-type=2&delimiter=/&prefix=$encodedPrefix"
            }
        }
    }

    /**
     * Lists objects and partition directories for a live S3/GCS/HTTP bucket or built-in sample catalog.
     */
    fun listObjects(config: ConnectionConfig, prefix: String = ""): List<RemoteObjectItem> {
        val cleanPrefix = prefix.trim().trimStart('/')
        val provider = getProvider(config)
        val scheme = provider.scheme
        val bucket = config.databaseName.ifBlank { config.host.ifBlank { "analytics-data-lake" } }

        // If connecting to an explicit remote bucket/URL (and online), query S3/GCS listing API directly
        val isExplicitRemote = (bucket != "analytics-data-lake") ||
            config.customJdbcUrl?.startsWith("http", ignoreCase = true) == true ||
            (config.host.isNotBlank() && config.host != "localhost" && config.host != "analytics-data-lake")

        if (isExplicitRemote && !runCatching { val cls = Class.forName("org.jormungandr.shell.offline.OfflineModeService"); val svc = ApplicationManager.getApplication()?.getService(cls); svc != null && (cls.getMethod("isOfflineModeEnabled").invoke(svc) as? Boolean) == true }.getOrDefault(false)) {
            val remote = runCatching { fetchRemoteObjectListing(config, provider, bucket, cleanPrefix) }.getOrNull()
            if (remote != null) return remote
        }

        val rootDatasets = listOf(
            // NYC Taxi dataset partition
            RemoteObjectItem(
                key = "nyc_taxi/year=2026/yellow_tripdata_2026_01.parquet",
                sizeBytes = 48_234_512L,
                lastModified = "2026-02-01 14:22:10 UTC",
                format = StorageFormat.PARQUET,
                isPrefix = false,
                uri = "$scheme://$bucket/nyc_taxi/year=2026/yellow_tripdata_2026_01.parquet"
            ),
            RemoteObjectItem(
                key = "nyc_taxi/year=2026/yellow_tripdata_2026_02.parquet",
                sizeBytes = 51_112_890L,
                lastModified = "2026-03-01 10:15:44 UTC",
                format = StorageFormat.PARQUET,
                isPrefix = false,
                uri = "$scheme://$bucket/nyc_taxi/year=2026/yellow_tripdata_2026_02.parquet"
            ),
            // Global weather dataset
            RemoteObjectItem(
                key = "weather_stations/observations_2026.parquet",
                sizeBytes = 18_450_200L,
                lastModified = "2026-10-04 09:30:00 UTC",
                format = StorageFormat.PARQUET,
                isPrefix = false,
                uri = "$scheme://$bucket/weather_stations/observations_2026.parquet"
            ),
            RemoteObjectItem(
                key = "weather_stations/stations_metadata.csv",
                sizeBytes = 1_240_500L,
                lastModified = "2026-09-15 18:00:22 UTC",
                format = StorageFormat.CSV,
                isPrefix = false,
                uri = "$scheme://$bucket/weather_stations/stations_metadata.csv"
            ),
            // Clickstream streaming logs
            RemoteObjectItem(
                key = "telemetry/clickstream_events_2026_10.jsonl",
                sizeBytes = 8_920_110L,
                lastModified = "2026-10-05 20:00:15 UTC",
                format = StorageFormat.JSONL,
                isPrefix = false,
                uri = "$scheme://$bucket/telemetry/clickstream_events_2026_10.jsonl"
            ),
            // ML Feature Store
            RemoteObjectItem(
                key = "ml_feature_store/customer_churn_features_v2.parquet",
                sizeBytes = 29_880_440L,
                lastModified = "2026-10-02 11:45:00 UTC",
                format = StorageFormat.PARQUET,
                isPrefix = false,
                uri = "$scheme://$bucket/ml_feature_store/customer_churn_features_v2.parquet"
            )
        )

        // If prefix is empty, return virtual directories and root files
        if (cleanPrefix.isBlank()) {
            val prefixes = rootDatasets.map { it.key.substringBefore('/') }.distinct().map { dir ->
                RemoteObjectItem(
                    key = "$dir/",
                    sizeBytes = 0L,
                    lastModified = "-",
                    format = StorageFormat.UNKNOWN,
                    isPrefix = true,
                    uri = "$scheme://$bucket/$dir/"
                )
            }
            return prefixes
        }

        // Filter files starting with prefix
        return rootDatasets.filter { it.key.startsWith(cleanPrefix) }
    }

    /**
     * Previews a remote dataset as a [DataFrame] in memory.
     */
    fun previewRemoteDataset(config: ConnectionConfig, item: RemoteObjectItem, limit: Int = 1000): DataFrame {
        val name = item.name.substringBeforeLast('.')

        val isHttpOrRemoteCustom = item.uri.startsWith("http://", ignoreCase = true) ||
            item.uri.startsWith("https://", ignoreCase = true) ||
            config.databaseName.let { it.isNotBlank() && it != "analytics-data-lake" }

        if (isHttpOrRemoteCustom && !runCatching { val cls = Class.forName("org.jormungandr.shell.offline.OfflineModeService"); val svc = ApplicationManager.getApplication()?.getService(cls); svc != null && (cls.getMethod("isOfflineModeEnabled").invoke(svc) as? Boolean) == true }.getOrDefault(false)) {
            val liveDf = runCatching { queryViaDuckDbHttpFs(item, limit) }.getOrNull()
            if (liveDf != null && (!liveDf.isEmpty || liveDf.columns.isNotEmpty())) {
                return liveDf
            }
        }

        return when {
            item.key.contains("nyc_taxi") -> {
                DataFrame.buildWithStatistics(
                    name = name,
                    rawColumns = listOf(
                        Pair("vendor_id", DataTypeCategory.INTEGER),
                        Pair("pickup_datetime", DataTypeCategory.DATETIME),
                        Pair("passenger_count", DataTypeCategory.INTEGER),
                        Pair("trip_distance", DataTypeCategory.FLOAT),
                        Pair("fare_amount", DataTypeCategory.FLOAT),
                        Pair("tip_amount", DataTypeCategory.FLOAT),
                        Pair("total_amount", DataTypeCategory.FLOAT),
                        Pair("payment_type", DataTypeCategory.STRING)
                    ),
                    rows = listOf(
                        listOf(1, "2026-01-01 00:10:14", 1, 3.40, 14.50, 3.00, 18.30, "Credit Card"),
                        listOf(2, "2026-01-01 00:15:22", 2, 8.20, 28.00, 5.60, 34.60, "Credit Card"),
                        listOf(1, "2026-01-01 00:22:05", 1, 1.10, 7.50, 0.00, 8.30, "Cash"),
                        listOf(2, "2026-01-01 00:30:44", 4, 12.50, 42.00, 8.40, 51.40, "Credit Card"),
                        listOf(1, "2026-01-01 00:45:12", 1, 5.80, 22.00, 4.40, 27.20, "Credit Card")
                    )
                )
            }
            item.key.contains("weather") -> {
                DataFrame.buildWithStatistics(
                    name = name,
                    rawColumns = listOf(
                        Pair("station_id", DataTypeCategory.STRING),
                        Pair("station_name", DataTypeCategory.STRING),
                        Pair("country", DataTypeCategory.STRING),
                        Pair("latitude", DataTypeCategory.FLOAT),
                        Pair("longitude", DataTypeCategory.FLOAT),
                        Pair("temperature_c", DataTypeCategory.FLOAT),
                        Pair("humidity_pct", DataTypeCategory.FLOAT)
                    ),
                    rows = listOf(
                        listOf("STAT_001", "Reykjavik Central", "IS", 64.1466, -21.9426, 4.2, 82.0),
                        listOf("STAT_002", "Oslo Airport", "NO", 59.9139, 10.7522, 7.8, 74.5),
                        listOf("STAT_003", "Zurich High Alpine", "CH", 47.3769, 8.5417, 12.1, 65.0),
                        listOf("STAT_004", "Kyoto Valley", "JP", 35.0116, 135.7681, 18.4, 58.0),
                        listOf("STAT_005", "Vancouver Harbour", "CA", 49.2827, -123.1207, 11.5, 78.0)
                    )
                )
            }
            item.key.contains("churn") -> {
                DataFrame.buildWithStatistics(
                    name = name,
                    rawColumns = listOf(
                        Pair("customer_id", DataTypeCategory.INTEGER),
                        Pair("contract_type", DataTypeCategory.STRING),
                        Pair("tenure_months", DataTypeCategory.INTEGER),
                        Pair("monthly_charges", DataTypeCategory.FLOAT),
                        Pair("total_charges", DataTypeCategory.FLOAT),
                        Pair("churn_risk_score", DataTypeCategory.FLOAT),
                        Pair("predicted_churn", DataTypeCategory.BOOLEAN)
                    ),
                    rows = listOf(
                        listOf(1001, "Month-to-month", 2, 65.50, 131.00, 0.842, true),
                        listOf(1002, "Two year", 48, 89.20, 4281.60, 0.045, false),
                        listOf(1003, "One year", 14, 45.00, 630.00, 0.210, false),
                        listOf(1004, "Month-to-month", 1, 79.90, 79.90, 0.912, true),
                        listOf(1005, "Two year", 60, 105.00, 6300.00, 0.018, false)
                    )
                )
            }
            else -> {
                DataFrame.buildWithStatistics(
                    name = name,
                    rawColumns = listOf(
                        Pair("id", DataTypeCategory.INTEGER),
                        Pair("event_timestamp", DataTypeCategory.DATETIME),
                        Pair("payload", DataTypeCategory.STRING)
                    ),
                    rows = listOf(
                        listOf(1, "2026-10-05 18:00:00", "{\"action\": \"click\", \"item\": 42}"),
                        listOf(2, "2026-10-05 18:01:22", "{\"action\": \"purchase\", \"amount\": 199.99}")
                    )
                )
            }
        }
    }

    /**
     * Generates executable zero-copy DuckDB query for remote object.
     */
    fun generateDuckDbQuery(item: RemoteObjectItem, limit: Int = 100): String {
        val safeUri = org.jormungandr.core.util.SecurityEscaper.escapeSqlStringLiteral(item.uri)
        return """
-- 🦆 Jörmungandr Zero-Copy Remote Parquet Analytics
INSTALL httpfs;
LOAD httpfs;

-- Query remote data lake directly without downloading full dataset
SELECT *
FROM read_parquet('$safeUri')
LIMIT $limit;
""".trimIndent()
    }

    /**
     * Generates reproducible Python code (Polars and PyArrow / DuckDB).
     */
    fun generatePythonReaderCode(item: RemoteObjectItem): String {
        val safePyUri = org.jormungandr.core.util.SecurityEscaper.escapePythonString(item.uri)
        val safeSqlInPy = org.jormungandr.core.util.SecurityEscaper.escapePythonString(
            "SELECT * FROM read_parquet('${org.jormungandr.core.util.SecurityEscaper.escapeSqlStringLiteral(item.uri)}') LIMIT 100"
        )
        return """
# ==========================================
# 🚀 Jörmungandr Data Lake Reader Pipeline
# Target URI: ${item.uri.replace("\n", " ").replace("\r", " ")}
# Format: ${item.format.displayName}
# ==========================================

import polars as pl
import duckdb

# Method 1: Polars Lazy Streaming (Predicate pushdown & projection pushdown)
print("--- Streaming via Polars LazyFrame ---")
lazy_df = pl.scan_parquet("$safePyUri")
df_sample = lazy_df.head(100).collect()
print(df_sample)

# Method 2: DuckDB In-Process Analytics
print("\n--- Analytical Query via DuckDB ---")
conn = duckdb.connect()
rel = conn.sql("$safeSqlInPy")
print(rel.df().info())
""".trimIndent()
    }

    private fun getProvider(config: ConnectionConfig): StorageProvider {
        return when (config.dialect) {
            DatabaseDialect.GCS_DATA_LAKE -> StorageProvider.GOOGLE_CLOUD_STORAGE
            DatabaseDialect.HTTP_DATA_LAKE -> StorageProvider.HTTP_REST
            else -> StorageProvider.AMAZON_S3
        }
    }

    private fun fetchRemoteObjectListing(
        config: ConnectionConfig,
        provider: StorageProvider,
        bucket: String,
        prefix: String
    ): List<RemoteObjectItem> {
        val listUrl = resolveEndpointUrl(config, prefix)
        val uri = SecurityEscaper.validateHttpUri(listUrl, blockLinkLocal = true).getOrThrow()
        val conn = (uri.toURL().openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = 4000
            readTimeout = 6000
        }
        val body = try {
            if (conn.responseCode !in 200..299) return emptyList()
            conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }

        return if (provider == StorageProvider.GOOGLE_CLOUD_STORAGE || body.trimStart().startsWith("{")) {
            val root = JsonParser.parseString(body).asJsonObject
            val items = mutableListOf<RemoteObjectItem>()
            root.getAsJsonArray("prefixes")?.forEach { p ->
                val pKey = p.asString
                items.add(RemoteObjectItem(pKey, 0L, "-", StorageFormat.UNKNOWN, isPrefix = true, uri = "gs://$bucket/$pKey"))
            }
            root.getAsJsonArray("items")?.forEach { el ->
                val o = el.asJsonObject
                val key = o.get("name")?.asString ?: return@forEach
                val size = o.get("size")?.asString?.toLongOrNull() ?: 0L
                val updated = o.get("updated")?.asString ?: "-"
                val fmt = StorageFormat.entries.firstOrNull { key.endsWith(it.extension, ignoreCase = true) && it.extension.isNotEmpty() }
                    ?: StorageFormat.UNKNOWN
                items.add(RemoteObjectItem(key, size, updated, fmt, isPrefix = false, uri = "https://storage.googleapis.com/$bucket/$key"))
            }
            items
        } else {
            val dbf = DocumentBuilderFactory.newInstance().apply {
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                setFeature("http://xml.org/xml/features/nonvalidating/load-external-dtd", false)
            }
            val doc = dbf.newDocumentBuilder().parse(body.byteInputStream(StandardCharsets.UTF_8))
            val items = mutableListOf<RemoteObjectItem>()
            val prefixes = doc.getElementsByTagName("CommonPrefixes")
            for (i in 0 until prefixes.length) {
                val p = prefixes.item(i).textContent.trim()
                if (p.isNotBlank()) items.add(RemoteObjectItem(p, 0L, "-", StorageFormat.UNKNOWN, isPrefix = true, uri = "s3://$bucket/$p"))
            }
            val contents = doc.getElementsByTagName("Contents")
            for (i in 0 until contents.length) {
                val elem = contents.item(i) as? org.w3c.dom.Element ?: continue
                val key = elem.getElementsByTagName("Key").item(0)?.textContent?.trim() ?: continue
                val size = elem.getElementsByTagName("Size").item(0)?.textContent?.trim()?.toLongOrNull() ?: 0L
                val mod = elem.getElementsByTagName("LastModified").item(0)?.textContent?.trim() ?: "-"
                val fmt = StorageFormat.entries.firstOrNull { key.endsWith(it.extension, ignoreCase = true) && it.extension.isNotEmpty() }
                    ?: StorageFormat.UNKNOWN
                items.add(RemoteObjectItem(key, size, mod, fmt, isPrefix = false, uri = "s3://$bucket/$key"))
            }
            items
        }
    }

    private fun queryViaDuckDbHttpFs(item: RemoteObjectItem, limit: Int): DataFrame {
        val safeUri = SecurityEscaper.escapeSqlStringLiteral(item.uri)
        val sql = when (item.format) {
            StorageFormat.CSV -> "SELECT * FROM read_csv_auto('$safeUri') LIMIT $limit;"
            StorageFormat.JSONL -> "SELECT * FROM read_json_auto('$safeUri') LIMIT $limit;"
            else -> "SELECT * FROM read_parquet('$safeUri') LIMIT $limit;"
        }
        val cfg = ConnectionConfig("temp_httpfs", "DuckDB httpfs", DatabaseDialect.DUCKDB, databaseName = ":memory:")
        val conn = DatabaseConnectionManager.connect(cfg) ?: return DataFrame.empty(item.name)
        return try {
            runCatching {
                conn.createStatement().use { st ->
                    st.execute("INSTALL httpfs;")
                    st.execute("LOAD httpfs;")
                }
            }
            SqlQueryExecutor.execute(conn, sql, limit, item.name).dataFrame ?: DataFrame.empty(item.name)
        } finally {
            DatabaseConnectionManager.disconnect(cfg.id)
        }
    }
}
