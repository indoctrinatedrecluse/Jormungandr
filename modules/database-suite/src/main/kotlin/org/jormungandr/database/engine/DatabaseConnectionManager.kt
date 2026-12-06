package org.jormungandr.database.engine

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import org.jormungandr.database.model.ConnectionConfig
import org.jormungandr.database.model.DatabaseDialect
import org.jormungandr.database.nosql.cassandra.CassandraEngine
import org.jormungandr.database.nosql.kafka.KafkaEngine
import org.jormungandr.database.nosql.mongo.MongoEngine
import org.jormungandr.database.nosql.redis.RedisEngine
import java.sql.Connection
import java.sql.DriverManager
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap

private val LOG = logger<DatabaseConnectionManager>()

/**
 * Manages database JDBC and NoSQL connections and driver registrations for Jörmungandr.
 */
object DatabaseConnectionManager {

    private const val PERSISTED_CONNECTIONS_KEY = "jormungandr.database.connections.v1"
    private val gson = Gson()
    private val activeConnections = ConcurrentHashMap<String, Connection>()
    private val connectionConfigs = ConcurrentHashMap<String, ConnectionConfig>()

    init {
        // Pre-register embedded drivers (SQLite and DuckDB)
        runCatching {
            Class.forName("org.sqlite.JDBC")
            LOG.info("Registered SQLite JDBC driver.")
        }
        runCatching {
            Class.forName("org.duckdb.DuckDBDriver")
            LOG.info("Registered DuckDB JDBC driver.")
        }
    }

    fun connect(config: ConnectionConfig): Connection? {
        disconnect(config.id)
        if (config.password.isNotEmpty()) {
            config.savePasswordToSafe(config.password)
        }
        val storedConfig = config.copy(password = "")
        connectionConfigs[config.id] = storedConfig
        persistConfigs()

        if (!config.dialect.isRelational) {
            when (config.dialect) {
                DatabaseDialect.MONGODB -> MongoEngine.connect(config)
                DatabaseDialect.REDIS -> RedisEngine.connect(config)
                DatabaseDialect.CASSANDRA -> CassandraEngine.connect(config)
                DatabaseDialect.KAFKA -> KafkaEngine.connect(config)
                else -> {}
            }
            return null
        }

        if (config.dialect.defaultDriverClass.isNotBlank()) {
            runCatching { Class.forName(config.dialect.defaultDriverClass) }
        }

        val props = buildJdbcProperties(config)

        LOG.info("Connecting to [${config.name}] at ${config.jdbcUrl}...")
        val conn = DriverManager.getConnection(config.jdbcUrl, props)
        if (config.isReadOnly) {
            runCatching { conn.isReadOnly = true }
        }

        activeConnections[config.id] = conn
        return conn
    }

    private fun buildJdbcProperties(config: ConnectionConfig): Properties {
        val props = Properties()
        if (config.username.isNotBlank()) props.setProperty("user", config.username)
        val pwd = config.resolvePassword()
        if (pwd.isNotEmpty()) props.setProperty("password", pwd)
        for ((k, v) in config.extraProperties) {
            if (!ConnectionConfig.isUnsafePropertyName(k)) {
                props.setProperty(k, v)
            } else {
                LOG.warn("Skipped blocked unsafe JDBC property '$k' for connection '${config.name}'")
            }
        }
        return props
    }

    fun getConnection(id: String): Connection? {
        val conn = activeConnections[id] ?: return null
        return if (runCatching { conn.isClosed }.getOrDefault(true)) {
            activeConnections.remove(id)
            null
        } else {
            conn
        }
    }

    fun getConfig(id: String): ConnectionConfig? = connectionConfigs[id]

    fun getAllConfigs(): List<ConnectionConfig> = connectionConfigs.values.toList()

    fun registerConfig(config: ConnectionConfig) {
        if (config.password.isNotEmpty()) {
            config.savePasswordToSafe(config.password)
        }
        connectionConfigs[config.id] = config.copy(password = "")
        persistConfigs()
    }

    fun removeConfig(id: String) {
        disconnect(id)
        connectionConfigs.remove(id)?.savePasswordToSafe("")
        persistConfigs()
    }

    fun loadPersistedConfigs(): List<ConnectionConfig> {
        val props = runCatching {
            if (ApplicationManager.getApplication() != null) PropertiesComponent.getInstance() else null
        }.getOrNull() ?: return emptyList()
        val raw = props.getValue(PERSISTED_CONNECTIONS_KEY) ?: return emptyList()
        return runCatching {
            val type = object : TypeToken<List<ConnectionConfig>>() {}.type
            val list: List<ConnectionConfig> = gson.fromJson(raw, type) ?: emptyList()
            for (cfg in list) {
                connectionConfigs.putIfAbsent(cfg.id, cfg.copy(password = ""))
            }
            list
        }.getOrElse { e ->
            LOG.warn("Failed to deserialize persisted DB connections", e)
            emptyList()
        }
    }

    private fun persistConfigs() {
        val props = runCatching {
            if (ApplicationManager.getApplication() != null) PropertiesComponent.getInstance() else null
        }.getOrNull() ?: return
        runCatching {
            val sanitized = connectionConfigs.values.map { it.copy(password = "") }
            props.setValue(PERSISTED_CONNECTIONS_KEY, gson.toJson(sanitized))
        }.onFailure { e ->
            LOG.warn("Failed to persist DB connections", e)
        }
    }

    fun disconnect(id: String) {
        activeConnections.remove(id)?.let { conn ->
            runCatching { conn.close() }
        }
        MongoEngine.disconnect(id)
    }

    fun testConnection(config: ConnectionConfig): Result<Boolean> {
        return runCatching {
            if (config.dialect.isRelational) {
                if (config.dialect.defaultDriverClass.isNotBlank()) {
                    runCatching { Class.forName(config.dialect.defaultDriverClass) }
                }
                val props = buildJdbcProperties(config)

                DriverManager.getConnection(config.jdbcUrl, props).use { conn ->
                    !conn.isClosed
                }
            } else {
                when (config.dialect) {
                    DatabaseDialect.MONGODB -> MongoEngine.testConnection(config)
                    DatabaseDialect.REDIS -> RedisEngine.testConnection(config)
                    DatabaseDialect.CASSANDRA -> CassandraEngine.testConnection(config)
                    DatabaseDialect.KAFKA -> KafkaEngine.testConnection(config)
                    else -> true
                }
            }
        }
    }

    fun closeAll() {
        for ((id, conn) in activeConnections) {
            runCatching { conn.close() }
        }
        activeConnections.clear()
        connectionConfigs.clear()
    }
}
