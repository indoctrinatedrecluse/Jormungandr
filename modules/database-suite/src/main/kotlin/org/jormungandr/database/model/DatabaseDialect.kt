package org.jormungandr.database.model

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.application.ApplicationManager
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * High-level engine categories for database, NoSQL, and streaming systems.
 */
enum class DialectCategory(val displayName: String) {
    RELATIONAL("Relational & Analytical SQL"),
    DOCUMENT_STORE("Document Store NoSQL"),
    KEY_VALUE("In-Memory Key-Value"),
    WIDE_COLUMN("Wide-Column Store"),
    EVENT_STREAMING("Distributed Event Streaming"),
    DATA_LAKE("Remote Data Lakes & Object Storage")
}

/**
 * Supported SQL, NoSQL, streaming, and object storage data lake engine dialects in Jörmungandr.
 */
enum class DatabaseDialect(
    val displayName: String,
    val isRelational: Boolean,
    val defaultPort: Int,
    val defaultDriverClass: String,
    val category: DialectCategory
) {
    SQLITE("SQLite (Embedded)", true, 0, "org.sqlite.JDBC", DialectCategory.RELATIONAL),
    DUCKDB("DuckDB (Embedded)", true, 0, "org.duckdb.DuckDBDriver", DialectCategory.RELATIONAL),
    POSTGRESQL("PostgreSQL", true, 5432, "org.postgresql.Driver", DialectCategory.RELATIONAL),
    MYSQL("MySQL", true, 3306, "com.mysql.cj.jdbc.Driver", DialectCategory.RELATIONAL),
    ORACLE_PLSQL("Oracle (PL/SQL)", true, 1521, "oracle.jdbc.OracleDriver", DialectCategory.RELATIONAL),
    SNOWFLAKE("Snowflake", true, 443, "net.snowflake.client.jdbc.SnowflakeDriver", DialectCategory.RELATIONAL),
    CASSANDRA("Apache Cassandra (CQL)", false, 9042, "", DialectCategory.WIDE_COLUMN),
    MONGODB("MongoDB", false, 27017, "", DialectCategory.DOCUMENT_STORE),
    REDIS("Redis", false, 6379, "", DialectCategory.KEY_VALUE),
    KAFKA("Apache Kafka", false, 9092, "", DialectCategory.EVENT_STREAMING),
    S3_DATA_LAKE("Amazon S3 & MinIO Data Lake", false, 443, "", DialectCategory.DATA_LAKE),
    GCS_DATA_LAKE("Google Cloud Storage (GCS)", false, 443, "", DialectCategory.DATA_LAKE),
    HTTP_DATA_LAKE("Remote HTTP/Parquet Endpoint", false, 443, "", DialectCategory.DATA_LAKE)
}

data class ConnectionConfig(
    val id: String,
    val name: String,
    val dialect: DatabaseDialect,
    val host: String = "localhost",
    val port: Int = dialect.defaultPort,
    val databaseName: String = "",
    val username: String = "",
    val password: String = "",
    val customJdbcUrl: String? = null,
    val isReadOnly: Boolean = false,
    val extraProperties: Map<String, String> = emptyMap()
) {
    companion object {
        private val BLOCKED_JDBC_PROPS = setOf(
            "allowloadlocalinfile", "allowurlinlocalinfile", "autodeserialize",
            "queryinterceptors", "statementinterceptors", "init", "socketfactory"
        )

        private val ALLOWED_JDBC_PREFIXES = listOf(
            "jdbc:sqlite:", "jdbc:duckdb:", "jdbc:postgresql:",
            "jdbc:mysql:", "jdbc:oracle:", "jdbc:snowflake:"
        )

        fun isUnsafePropertyName(propName: String): Boolean {
            return propName.trim().lowercase() in BLOCKED_JDBC_PROPS
        }

        fun validateJdbcUrl(url: String) {
            val lower = url.trim().lowercase()
            require(ALLOWED_JDBC_PREFIXES.any { lower.startsWith(it) }) {
                "Unsupported or disallowed JDBC URL scheme: $url"
            }
            for (blocked in BLOCKED_JDBC_PROPS) {
                require(!lower.contains(blocked)) {
                    "Blocked unsafe JDBC parameter '$blocked' in URL."
                }
            }
        }
    }

    private fun sanitizedHost(): String {
        val h = host.trim()
        require(h.none { it == '?' || it == ';' || it == '/' || it == '@' || it == '\\' || it.isWhitespace() }) {
            "Invalid characters in database host: '$host'"
        }
        return h
    }

    private fun validatedPort(): Int {
        require(port in 0..65535) { "Invalid port number: $port" }
        return port
    }

    private fun encodedDbName(): String = URLEncoder.encode(databaseName.trim(), StandardCharsets.UTF_8).replace("+", "%20")

    val jdbcUrl: String
        get() {
            if (!customJdbcUrl.isNullOrBlank()) {
                if (dialect.isRelational) validateJdbcUrl(customJdbcUrl)
                return customJdbcUrl
            }
            val safeHost = sanitizedHost()
            val safePort = validatedPort()
            return when (dialect) {
                DatabaseDialect.SQLITE -> {
                    if (databaseName.isBlank() || databaseName == ":memory:") "jdbc:sqlite::memory:"
                    else "jdbc:sqlite:${databaseName.trim()}"
                }
                DatabaseDialect.DUCKDB -> {
                    if (databaseName.isBlank() || databaseName == ":memory:") "jdbc:duckdb:"
                    else "jdbc:duckdb:${databaseName.trim()}"
                }
                DatabaseDialect.POSTGRESQL -> "jdbc:postgresql://$safeHost:$safePort/${encodedDbName()}"
                DatabaseDialect.MYSQL -> "jdbc:mysql://$safeHost:$safePort/${encodedDbName()}"
                DatabaseDialect.ORACLE_PLSQL -> "jdbc:oracle:thin:@//$safeHost:$safePort/${encodedDbName()}"
                DatabaseDialect.SNOWFLAKE -> "jdbc:snowflake://$safeHost/?db=${encodedDbName()}"
                DatabaseDialect.CASSANDRA -> "cql://$safeHost:$safePort/${encodedDbName()}"
                DatabaseDialect.MONGODB -> "mongodb://$safeHost:$safePort/${encodedDbName()}"
                DatabaseDialect.REDIS -> "redis://$safeHost:$safePort"
                DatabaseDialect.KAFKA -> "kafka://$safeHost:$safePort"
                DatabaseDialect.S3_DATA_LAKE -> "s3://$safeHost/${databaseName.trim().trimStart('/')}"
                DatabaseDialect.GCS_DATA_LAKE -> "gs://$safeHost/${databaseName.trim().trimStart('/')}"
                DatabaseDialect.HTTP_DATA_LAKE -> "https://$safeHost/${databaseName.trim().trimStart('/')}"
            }
        }

    fun resolvePassword(): String {
        if (password.isNotEmpty()) return password
        val app = runCatching { ApplicationManager.getApplication() }.getOrNull() ?: return ""
        return runCatching {
            val attrs = CredentialAttributes(generateServiceName("JormungandrDatabase", id))
            PasswordSafe.instance.getPassword(attrs).orEmpty()
        }.getOrDefault("")
    }

    fun savePasswordToSafe(secret: String) {
        val app = runCatching { ApplicationManager.getApplication() }.getOrNull() ?: return
        runCatching {
            val attrs = CredentialAttributes(generateServiceName("JormungandrDatabase", id))
            val creds = secret.takeIf { it.isNotEmpty() }?.let { Credentials(username, it) }
            PasswordSafe.instance.set(attrs, creds)
        }
    }

    override fun toString(): String {
        return "ConnectionConfig(id='$id', name='$name', dialect=$dialect, host='$host', port=$port, databaseName='$databaseName', username='$username', password='***', isReadOnly=$isReadOnly)"
    }
}
