package org.jormungandr.database.engine

import org.jormungandr.database.model.ConnectionConfig
import org.jormungandr.database.model.DatabaseDialect
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.UUID

class DatabaseConnectionManagerTest {

    @AfterEach
    fun tearDown() {
        DatabaseConnectionManager.closeAll()
    }

    @Test
    fun `test sqlite in-memory connection and testConnection`() {
        val config = ConnectionConfig(
            id = UUID.randomUUID().toString(),
            name = "Test SQLite",
            dialect = DatabaseDialect.SQLITE,
            databaseName = ":memory:"
        )

        val testResult = DatabaseConnectionManager.testConnection(config)
        assertTrue(testResult.isSuccess)
        assertTrue(testResult.getOrThrow())

        val conn = DatabaseConnectionManager.connect(config)!!
        assertFalse(conn.isClosed)

        val retrieved = DatabaseConnectionManager.getConnection(config.id)
        assertNotNull(retrieved)
        assertSame(conn, retrieved)

        DatabaseConnectionManager.disconnect(config.id)
        assertNull(DatabaseConnectionManager.getConnection(config.id))
    }

    @Test
    fun `test duckdb in-memory connection and testConnection`() {
        val config = ConnectionConfig(
            id = UUID.randomUUID().toString(),
            name = "Test DuckDB",
            dialect = DatabaseDialect.DUCKDB,
            databaseName = ":memory:"
        )

        val testResult = DatabaseConnectionManager.testConnection(config)
        assertTrue(testResult.isSuccess)
        assertTrue(testResult.getOrThrow())

        val conn = DatabaseConnectionManager.connect(config)!!
        assertFalse(conn.isClosed)

        val retrieved = DatabaseConnectionManager.getConnection(config.id)
        assertNotNull(retrieved)
        assertSame(conn, retrieved)

        DatabaseConnectionManager.disconnect(config.id)
        assertNull(DatabaseConnectionManager.getConnection(config.id))

        java.net.ServerSocket(0).use { server ->
            val acceptThread = Thread {
                runCatching {
                    server.accept().use { sock ->
                        val reader = sock.getInputStream().bufferedReader()
                        val out = sock.getOutputStream()
                        while (reader.ready() || true) {
                            val line = reader.readLine() ?: break
                            if (line.equals("PING", ignoreCase = true)) {
                                out.write("+PONG\r\n".toByteArray(Charsets.US_ASCII))
                                out.flush()
                                break
                            }
                        }
                    }
                }
            }.apply { isDaemon = true; start() }

            val redisConfig = ConnectionConfig(
                id = UUID.randomUUID().toString(),
                name = "Non-relational Redis",
                dialect = DatabaseDialect.REDIS,
                host = "127.0.0.1",
                port = server.localPort
            )
            assertNull(DatabaseConnectionManager.connect(redisConfig))
            DatabaseConnectionManager.disconnect(redisConfig.id)
            acceptThread.join(1000)
        }
    }
}
