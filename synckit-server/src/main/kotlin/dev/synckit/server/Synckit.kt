package dev.synckit.server

import dev.synckit.server.admin.AdminService
import dev.synckit.server.auth.ApiTokens
import dev.synckit.server.auth.AuthService
import dev.synckit.server.auth.Passwords
import dev.synckit.server.auth.Tokens
import dev.synckit.server.blobs.BlobService
import dev.synckit.server.db.Db
import dev.synckit.server.db.Migrations
import dev.synckit.server.dsl.AppDefinition
import dev.synckit.server.ops.Jobs
import dev.synckit.server.records.RecordsEngine
import dev.synckit.server.spaces.SpaceService
import dev.synckit.server.usage.UsageService
import java.nio.file.Files
import java.util.Properties

/** All synckit services for one app, wired together. Create with [Synckit.start]. */
class Synckit(
    val config: Config,
    val app: AppDefinition,
    val db: Db,
    val now: () -> Long = System::currentTimeMillis,
    passwords: Passwords = Passwords(),
) {
    val settings = Settings(db, config)
    val tokens = Tokens(config.jwtSecret, app.id, config.accessTokenTtlSeconds, now)
    val auth = AuthService(db, settings, passwords, tokens, now)
    val apiTokens = ApiTokens(db, now)
    val spaces = SpaceService(db, now)
    val usage = UsageService(db, settings)
    val records = RecordsEngine(db, app, spaces, settings, usage, now)
    val blobs = BlobService(db, config.blobDir, app.attachments, config.maxUploadMb, spaces, settings, usage, now)
    val admin = AdminService(db, passwords, usage, spaces, records)
    val jobs = Jobs(config, records, blobs, db, app, now)

    init { spaces.listener = records.spaceListener() }

    /** Whether /admin/ is served: ADMIN_UI wins over the app's `adminUi { enabled }`. */
    val adminUiEnabled: Boolean get() = config.adminUi ?: app.adminUi.enabled

    /** Whether /account/ is served: ACCOUNT_UI wins over the app's `accountUi { enabled }`. */
    val accountUiEnabled: Boolean get() = config.accountUi ?: app.accountUiEnabled

    /** What GET /api/branding answers: the app's `branding { }`, with BRAND_NAME and BRAND_VERSION winning. */
    val branding: dev.synckit.protocol.model.Branding get() {
        val b = app.branding
        return dev.synckit.protocol.model.Branding(
            showPoweredBy = b.showPoweredBy,
            name = config.brandName ?: b.name,
            version = config.brandVersion ?: b.version,
            logoUrl = when {
                b.logo == null -> null
                b.logoFile == null -> ""
                else -> "/branding/${b.logoFile}"
            },
            faviconUrl = b.faviconFile?.let { "/branding/$it" },
        )
    }

    companion object {
        /** Connects, runs core + app migrations and seeds settings. */
        fun start(config: Config, app: AppDefinition, now: () -> Long = System::currentTimeMillis, passwords: Passwords = Passwords()): Synckit {
            Files.createDirectories(config.blobDir)
            val db = Db.connect(config)
            Migrations.run(db.dataSource, app.migrationsLocation)
            return Synckit(config, app, db, now, passwords).also { it.settings.seed() }
        }

        /** The synckit library version, from the build. */
        val VERSION: String by lazy {
            Properties().apply {
                Synckit::class.java.getResourceAsStream("/synckit-build.properties")?.use { load(it) }
            }.getProperty("version", "dev")
        }
    }
}
