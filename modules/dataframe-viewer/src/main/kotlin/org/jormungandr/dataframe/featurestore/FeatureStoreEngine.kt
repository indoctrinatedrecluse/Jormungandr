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

package org.jormungandr.dataframe.featurestore

import org.jormungandr.dataframe.model.ColumnMetadata
import org.jormungandr.dataframe.model.DataFrame
import org.jormungandr.dataframe.model.DataTypeCategory
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Feature Store Engine supporting Feast/Hopsworks schemas,
 * leakage-free Point-In-Time (As-Of) binary-search Joins, and snapshot versioning.
 */
object FeatureStoreEngine {

    private val registeredEntities = ConcurrentHashMap<String, FeatureEntity>()
    private val registeredViews = ConcurrentHashMap<String, FeatureViewDefinition>()
    private val viewFeatureTables = ConcurrentHashMap<String, DataFrame>()
    private val snapshots = CopyOnWriteArrayList<Pair<TimeTravelSnapshot, DataFrame>>()

    init {
        seedDefaults()
    }

    fun getEntities(): List<FeatureEntity> = registeredEntities.values.toList()

    fun getFeatureViews(): List<FeatureViewDefinition> = registeredViews.values.toList()

    fun getSnapshots(): List<TimeTravelSnapshot> = snapshots.map { it.first }

    fun registerEntity(entity: FeatureEntity) {
        registeredEntities[entity.name] = entity
    }

    fun registerFeatureView(view: FeatureViewDefinition, backingData: DataFrame? = null) {
        registeredViews[view.name] = view
        if (backingData != null) {
            viewFeatureTables[view.name] = backingData
        }
    }

    fun ingestFeatureViewData(viewName: String, featureDf: DataFrame) {
        viewFeatureTables[viewName] = featureDf
    }

    fun getFeatureViewData(viewName: String): DataFrame? = viewFeatureTables[viewName]

    @Synchronized
    fun recordSnapshot(df: DataFrame, changeType: String, message: String): TimeTravelSnapshot {
        val version = snapshots.size.toLong()
        val snapshot = TimeTravelSnapshot(
            version = version,
            timestampMs = System.currentTimeMillis(),
            rowCount = df.rowCount,
            changeType = changeType,
            commitMessage = message
        )
        snapshots.add(Pair(snapshot, df))
        return snapshot
    }

    fun restoreSnapshot(version: Long): DataFrame? {
        return snapshots.firstOrNull { it.first.version == version }?.second
    }

    /**
     * Executes a leakage-free Point-in-Time (As-Of) Join via binary search per entity key.
     * Matches each observation row `(entityKey, t_obs)` to the most recent feature record
     * with `featureTimestamp <= t_obs` (respecting optional view TTL) and never leaks future data.
     */
    fun executePointInTimeJoin(
        observationDf: DataFrame,
        viewName: String,
        config: PointInTimeJoinConfig,
        explicitFeatureDf: DataFrame? = null
    ): DataFrame {
        val view = registeredViews[viewName] ?: return observationDf
        val featureDf = explicitFeatureDf ?: viewFeatureTables[viewName]

        val requestedFeatureFields = if (config.selectedFeatures.isEmpty()) {
            view.features
        } else {
            view.features.filter { config.selectedFeatures.contains(it.name) }
        }

        val obsKeyIdx = observationDf.getColumnIndex(config.entityJoinKey)
        val obsTsIdx = observationDf.getColumnIndex(config.timestampColumn)

        val newColumns = observationDf.columns.toMutableList()
        for (f in requestedFeatureFields) {
            val featSrcCol = featureDf?.columns?.firstOrNull { it.name == f.name }
            val cat = featSrcCol?.category ?: when (f.dataType.lowercase()) {
                "int", "long", "bigint" -> DataTypeCategory.INTEGER
                "float", "double" -> DataTypeCategory.FLOAT
                "bool", "boolean" -> DataTypeCategory.BOOLEAN
                else -> DataTypeCategory.STRING
            }
            newColumns.add(
                ColumnMetadata(
                    name = f.name,
                    typeName = f.dataType,
                    category = cat,
                    totalCount = observationDf.rowCount.toLong()
                )
            )
        }

        if (featureDf == null || obsKeyIdx < 0 || obsTsIdx < 0) {
            val emptyJoined = observationDf.rows.map { row ->
                row + List(requestedFeatureFields.size) { null }
            }
            val resultDf = DataFrame("${observationDf.name}_PIT_Enriched", newColumns, emptyJoined)
            recordSnapshot(resultDf, "POINT_IN_TIME_JOIN", "Joined $viewName (missing key/ts column or source data)")
            return resultDf
        }

        val featKeyIdx = featureDf.getColumnIndex(config.entityJoinKey)
            .let { if (it >= 0) it else view.entities.firstNotNullOfOrNull { e -> featureDf.getColumnIndex(e).takeIf { i -> i >= 0 } } ?: -1 }
        val featTsIdx = featureDf.getColumnIndex(config.timestampColumn)
            .let { if (it >= 0) it else featureDf.getColumnIndex("event_timestamp") }

        val featColIndices = requestedFeatureFields.map { f -> featureDf.getColumnIndex(f.name) }

        // Index historical feature rows by entityKey sorted ascending by normalized epoch millis
        data class IndexedFeatureRow(val tsEpochMs: Long, val row: List<Any?>)

        val entityHistory = HashMap<String, MutableList<IndexedFeatureRow>>()
        if (featKeyIdx >= 0 && featTsIdx >= 0) {
            for (fRow in featureDf.rows) {
                val keyStr = fRow.getOrNull(featKeyIdx)?.toString() ?: continue
                val ts = parseTimestampEpochMs(fRow.getOrNull(featTsIdx)) ?: continue
                entityHistory.getOrPut(keyStr) { mutableListOf() }.add(IndexedFeatureRow(ts, fRow))
            }
            entityHistory.values.forEach { list -> list.sortBy { it.tsEpochMs } }
        }

        val ttlMs = if (view.ttlSeconds > 0L) view.ttlSeconds * 1000L else Long.MAX_VALUE

        val joinedRows = observationDf.rows.map { obsRow ->
            val obsKey = obsRow.getOrNull(obsKeyIdx)?.toString()
            val obsTs = parseTimestampEpochMs(obsRow.getOrNull(obsTsIdx))

            val matchedFeatureRow: IndexedFeatureRow? = if (obsKey != null && obsTs != null) {
                val history = entityHistory[obsKey]
                if (history != null && history.isNotEmpty()) {
                    // Binary search for greatest index with tsEpochMs <= obsTs
                    var lo = 0
                    var hi = history.size - 1
                    var bestIdx = -1
                    while (lo <= hi) {
                        val mid = (lo + hi) ushr 1
                        if (history[mid].tsEpochMs <= obsTs) {
                            bestIdx = mid
                            lo = mid + 1
                        } else {
                            hi = mid - 1
                        }
                    }
                    if (bestIdx >= 0) {
                        val candidate = history[bestIdx]
                        if (obsTs - candidate.tsEpochMs <= ttlMs) candidate else null
                    } else null
                } else null
            } else null

            val appended = featColIndices.map { cIdx ->
                if (matchedFeatureRow != null && cIdx >= 0) matchedFeatureRow.row.getOrNull(cIdx) else null
            }
            obsRow + appended
        }

        val enrichedDf = DataFrame(
            name = "${observationDf.name}_PIT_Enriched",
            columns = newColumns,
            rows = joinedRows
        )

        recordSnapshot(enrichedDf, "POINT_IN_TIME_JOIN", "As-Of joined $viewName (${requestedFeatureFields.size} features)")
        return enrichedDf
    }

    private fun parseTimestampEpochMs(raw: Any?): Long? {
        if (raw == null) return null
        if (raw is Number) {
            val v = raw.toLong()
            // Heuristic: treat values < 10_000_000_000 as epoch seconds, normalize to millis consistently
            return if (kotlin.math.abs(v) < 10_000_000_000L) v * 1000L else v
        }
        val str = raw.toString().trim()
        str.toLongOrNull()?.let { v ->
            return if (kotlin.math.abs(v) < 10_000_000_000L) v * 1000L else v
        }
        return runCatching { Instant.parse(str).toEpochMilli() }.getOrNull()
            ?: runCatching { LocalDateTime.parse(str.replace(' ', 'T')).toInstant(ZoneOffset.UTC).toEpochMilli() }.getOrNull()
            ?: runCatching { LocalDate.parse(str).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() }.getOrNull()
    }

    /**
     * Generates executable Feast and Hopsworks Python configuration scripts.
     */
    fun generateFeastPythonConfig(viewName: String): String {
        val view = registeredViews[viewName] ?: registeredViews.values.first()
        val escPy = org.jormungandr.core.util.SecurityEscaper::escapePythonString
        val rawEntity = view.entities.firstOrNull() ?: "user_id"
        val entityVar = org.jormungandr.core.util.SecurityEscaper.sanitizePythonIdentifier(rawEntity)
        val viewVar = "${org.jormungandr.core.util.SecurityEscaper.sanitizePythonIdentifier(view.name)}_view"
        val safeViewName = escPy(view.name)
        val safeEntityName = escPy(rawEntity)
        val pyOnline = if (view.isOnlineEnabled) "True" else "False"
        return """
# ==============================================================================
# Jörmungandr Feast Feature Store Definition
# ==============================================================================
from datetime import timedelta
from feast import Entity, FeatureView, Field, FileSource, ValueType
from feast.types import Float32, Int64, String, Bool

# 1. Define Entity
$entityVar = Entity(
    name="$safeEntityName",
    join_keys=["$safeEntityName"],
    description="Primary join key for point-in-time retrieval"
)

# 2. Define Batch Source
source = FileSource(
    path="data/$safeViewName.parquet",
    timestamp_field="event_timestamp",
    created_timestamp_column="created_timestamp"
)

# 3. Define Feature View
$viewVar = FeatureView(
    name="$safeViewName",
    entities=[$entityVar],
    ttl=timedelta(seconds=${view.ttlSeconds}),
    schema=[
${view.features.joinToString(",\n") { "        Field(name=\"${escPy(it.name)}\", dtype=${mapToFeastType(it.dataType)})" }}
    ],
    online=$pyOnline,
    source=source
)
        """.trimIndent()
    }

    fun generateHopsworksPythonConfig(viewName: String): String {
        val view = registeredViews[viewName] ?: registeredViews.values.first()
        val escPy = org.jormungandr.core.util.SecurityEscaper::escapePythonString
        val safeViewName = escPy(view.name)
        val safeEntityName = escPy(view.entities.firstOrNull() ?: "user_id")
        val pyOnline = if (view.isOnlineEnabled) "True" else "False"
        return """
# ==============================================================================
# Jörmungandr Hopsworks Feature Store Definition
# ==============================================================================
import hopsworks

project = hopsworks.login()
fs = project.get_feature_store()

# Create or get feature group
feature_group = fs.get_or_create_feature_group(
    name="$safeViewName",
    version=1,
    primary_key=["$safeEntityName"],
    event_time="event_timestamp",
    description="Managed feature group for $safeViewName time-travel queries",
    online_enabled=$pyOnline
)

print("[+] Hopsworks Feature Group '$safeViewName' configured successfully.")
        """.trimIndent()
    }

    private fun mapToFeastType(dt: String): String = when (dt.lowercase()) {
        "float", "double" -> "Float32"
        "int", "long" -> "Int64"
        "bool", "boolean" -> "Bool"
        else -> "String"
    }

    private fun seedDefaults() {
        val userEntity = FeatureEntity("user_id", "user_id", "Customer unique identifier")
        val deviceEntity = FeatureEntity("device_id", "device_id", "Mobile/Desktop device fingerprint")
        registerEntity(userEntity)
        registerEntity(deviceEntity)

        val behaviorView = FeatureViewDefinition(
            name = "customer_behavior_features",
            entities = listOf("user_id"),
            features = listOf(
                FeatureField("avg_transaction_amount_30d", "Double", "Rolling 30-day average spend"),
                FeatureField("login_count_7d", "Long", "Total user logins in the past week"),
                FeatureField("is_premium_subscriber", "Boolean", "Active subscription flag")
            ),
            ttlSeconds = 86400 * 30L,
            isOnlineEnabled = true,
            sourceTable = "customer_events_lake"
        )

        val riskView = FeatureViewDefinition(
            name = "credit_risk_features",
            entities = listOf("user_id"),
            features = listOf(
                FeatureField("risk_score", "Double", "Model computed default risk"),
                FeatureField("chargeback_count_90d", "Long", "Reported chargebacks in 90 days")
            ),
            ttlSeconds = 86400 * 90L,
            isOnlineEnabled = true,
            sourceTable = "risk_eval_lake"
        )

        registerFeatureView(behaviorView, seedBehaviorData())
        registerFeatureView(riskView, seedRiskData())
    }

    private fun seedBehaviorData(): DataFrame {
        val cols = listOf(
            "user_id" to DataTypeCategory.INTEGER,
            "event_timestamp" to DataTypeCategory.INTEGER,
            "avg_transaction_amount_30d" to DataTypeCategory.FLOAT,
            "login_count_7d" to DataTypeCategory.INTEGER,
            "is_premium_subscriber" to DataTypeCategory.BOOLEAN
        )
        // Multiple historical snapshots per user_id so As-Of lookup selects latest record <= t_obs
        val rows = listOf(
            listOf(101L, 1599900000L, 42.50, 6L, true),
            listOf(101L, 1600000000L, 45.20, 8L, true),
            listOf(101L, 1600500000L, 99.90, 22L, true), // future relative to 1600000000 -> must NOT leak!
            listOf(102L, 1599950000L, 28.40, 3L, false),
            listOf(102L, 1600000080L, 31.75, 4L, false),
            listOf(103L, 1600000150L, 112.10, 14L, true)
        )
        return DataFrame.buildWithStatistics("customer_behavior_features_store", cols, rows)
    }

    private fun seedRiskData(): DataFrame {
        val cols = listOf(
            "user_id" to DataTypeCategory.INTEGER,
            "event_timestamp" to DataTypeCategory.INTEGER,
            "risk_score" to DataTypeCategory.FLOAT,
            "chargeback_count_90d" to DataTypeCategory.INTEGER
        )
        val rows = listOf(
            listOf(101L, 1599900000L, 0.14, 0L),
            listOf(102L, 1600000050L, 0.42, 1L),
            listOf(103L, 1600000100L, 0.08, 0L)
        )
        return DataFrame.buildWithStatistics("credit_risk_features_store", cols, rows)
    }
}
