package dev.synckit.server

import dev.synckit.server.admin.AdminCli
import dev.synckit.server.dsl.SyncServerBuilder
import dev.synckit.server.dsl.syncApp
import dev.synckit.server.http.synckitModule
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import org.slf4j.LoggerFactory
import kotlin.system.exitProcess

/**
 * An app server's entry point:
 * ```
 * fun main(args: Array<String>) = syncServer(args) {
 *     app(id = "pricetracker", schemaVersion = 3)
 *     entity("product")
 * }
 * ```
 * Configuration comes from environment variables ([Config.fromEnv]). With `admin ...` arguments it runs
 * the admin CLI against the same database instead of serving.
 */
fun syncServer(args: Array<String> = emptyArray(), block: SyncServerBuilder.() -> Unit) {
    val app = syncApp(block)
    val config = Config.fromEnv()
    if (args.firstOrNull() == "admin") {
        val kit = Synckit.start(config, app)
        exitProcess(AdminCli(kit).run(args.drop(1)))
    }
    val log = LoggerFactory.getLogger("dev.synckit.server")
    val kit = Synckit.start(config, app)
    log.info("synckit ${Synckit.VERSION}: app ${app.id} schema ${app.schemaVersion} (accepts ${app.minSchemaVersion}+), ${app.entities.size} entity types, port ${config.port}")
    embeddedServer(Netty, port = config.port) {
        synckitModule(kit)
        kit.jobs.start(this)
    }.start(wait = true)
}
