package dev.synckit.server.db

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import dev.synckit.server.Config
import org.flywaydb.core.Flyway
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import javax.sql.DataSource

/** Thin JDBC helper: transactions plus query/exec with positional arguments. */
class Db(val dataSource: DataSource) {
    fun <T> tx(block: (Connection) -> T): T = dataSource.connection.use { c ->
        c.autoCommit = false
        try {
            block(c).also { c.commit() }
        } catch (e: Throwable) {
            runCatching { c.rollback() }
            throw e
        }
    }

    fun <T> read(block: (Connection) -> T): T = dataSource.connection.use { c ->
        c.autoCommit = true
        block(c)
    }

    companion object {
        fun connect(config: Config): Db = Db(HikariDataSource(HikariConfig().apply {
            jdbcUrl = config.databaseUrl
            config.databaseUser?.let { username = it }
            config.databasePassword?.let { password = it }
            maximumPoolSize = config.databasePoolSize
            poolName = "synckit"
        }))
    }
}

/** Marker for JSONB parameters. */
@JvmInline value class Jsonb(val json: String)

fun PreparedStatement.bind(args: Array<out Any?>) {
    args.forEachIndexed { i, a ->
        when (a) {
            null -> setNull(i + 1, Types.NULL)
            is Jsonb -> setObject(i + 1, org.postgresql.util.PGobject().apply { type = "jsonb"; value = a.json })
            is Enum<*> -> setString(i + 1, a.name.lowercase())
            is Collection<*> -> setArray(i + 1, connection.createArrayOf("text", a.toTypedArray()))
            else -> setObject(i + 1, a)
        }
    }
}

fun <T> Connection.query(sql: String, vararg args: Any?, read: (ResultSet) -> T): List<T> =
    prepareStatement(sql).use { st ->
        st.bind(args)
        st.executeQuery().use { rs -> buildList { while (rs.next()) add(read(rs)) } }
    }

fun <T> Connection.queryOne(sql: String, vararg args: Any?, read: (ResultSet) -> T): T? =
    query(sql, *args, read = read).firstOrNull()

fun Connection.exec(sql: String, vararg args: Any?): Int =
    prepareStatement(sql).use { st -> st.bind(args); st.executeUpdate() }

fun ResultSet.longOrNull(column: String): Long? = getLong(column).takeUnless { wasNull() }

/**
 * Runs the core migrations, then the app's (in its own history table so both version independently).
 */
object Migrations {
    fun run(dataSource: DataSource, appLocation: String?) {
        Flyway.configure().dataSource(dataSource)
            .locations("classpath:db/synckit")
            .table("synckit_schema_history")
            .baselineOnMigrate(false)
            .load().migrate()
        if (appLocation != null) {
            Flyway.configure().dataSource(dataSource)
                .locations(if (':' in appLocation) appLocation else "classpath:$appLocation")
                .table("app_schema_history")
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .load().migrate()
        }
    }
}
