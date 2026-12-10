package dev.synckit.server

import org.testcontainers.postgresql.PostgreSQLContainer
import java.sql.DriverManager

/**
 * One PostgreSQL for the whole test run: Testcontainers by default, or an existing server with
 * TEST_JDBC_URL / TEST_JDBC_USER / TEST_JDBC_PASSWORD (make test-stack). Each test gets an empty schema.
 */
object TestDatabase {
    data class Conn(val url: String, val user: String, val password: String)

    val conn: Conn by lazy {
        val url = System.getenv("TEST_JDBC_URL")?.takeIf { it.isNotBlank() }
        if (url != null) {
            Conn(url, System.getenv("TEST_JDBC_USER") ?: "synckit", System.getenv("TEST_JDBC_PASSWORD") ?: "synckit")
        } else {
            val pg = PostgreSQLContainer("postgres:17-alpine")
            pg.start()
            Conn(pg.jdbcUrl, pg.username, pg.password)
        }
    }

    /** Drops everything so the next Synckit.start migrates from scratch. */
    fun reset() {
        DriverManager.getConnection(conn.url, conn.user, conn.password).use { c ->
            c.createStatement().use { it.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public") }
        }
    }
}
