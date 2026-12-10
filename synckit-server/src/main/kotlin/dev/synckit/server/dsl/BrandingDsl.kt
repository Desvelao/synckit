package dev.synckit.server.dsl

/**
 * How the server's web pages (admin UI, account page, and an app's own pages that read GET /api/branding) present
 * themselves. Every value is optional: null keeps synckit's default, an empty string hides it.
 */
class BrandingDefinition(
    /** App name in titles and next to the mark. Null: synckit's titles ("<app id> admin", "Account"). */
    val name: String? = null,
    /** App version shown on the pages. Null or empty: none. */
    val version: String? = null,
    /** Classpath resource of the logo. Null: synckit's letter mark; empty: no mark at all. */
    val logo: String? = null,
    /** Classpath resource of the favicon. Null or empty: none. */
    val favicon: String? = null,
    /** Whether the pages show "synckit <version> · protocol <n>". */
    val showPoweredBy: Boolean = true,
) {
    /** File name the logo is served under, /branding/logo.<ext> (null when there is none). */
    val logoFile: String? get() = servedName("logo", logo)
    val faviconFile: String? get() = servedName("favicon", favicon)

    /** Served file name -> classpath resource. */
    val files: Map<String, String>
        get() = listOfNotNull(logoFile?.let { it to logo!! }, faviconFile?.let { it to favicon!! }).toMap()

    companion object {
        /** File types the pages can show (their CSP allows images from the server only). */
        val TYPES = mapOf("svg" to "image/svg+xml", "png" to "image/png", "webp" to "image/webp", "ico" to "image/x-icon")

        private fun servedName(base: String, resource: String?): String? =
            resource?.takeIf { it.isNotEmpty() }?.let { "$base.${it.substringAfterLast('.').lowercase()}" }
    }
}

/**
 * `branding { name = "PriceTracker"; version = "1.2.0"; logo = "branding/logo.svg"; favicon = "branding/favicon.png"
 * showPoweredBy = false }`. BRAND_NAME and BRAND_VERSION override name and version at run time.
 */
@SynckitDsl
class BrandingBuilder internal constructor() {
    /** App name on the pages; null keeps synckit's titles, "" hides the name. */
    var name: String? = null
    /** Version shown on the pages; null or "" shows none. */
    var version: String? = null
    /** Classpath resource (svg, png, webp or ico) of the logo; null keeps synckit's letter mark, "" shows no mark. */
    var logo: String? = null
    /** Classpath resource (svg, png, webp or ico) of the favicon; null or "" sets none. */
    var favicon: String? = null
    /** Whether the pages show "synckit <version> · protocol <n>" (on by default). */
    var showPoweredBy: Boolean = true

    internal fun build(): BrandingDefinition {
        for ((label, res) in listOf("logo" to logo, "favicon" to favicon)) {
            if (res.isNullOrEmpty()) continue
            val ext = res.substringAfterLast('.', "").lowercase()
            require(ext in BrandingDefinition.TYPES) { "branding.$label must be one of ${BrandingDefinition.TYPES.keys}: $res" }
            val loader = Thread.currentThread().contextClassLoader ?: BrandingBuilder::class.java.classLoader
            require(loader.getResource(res.removePrefix("/")) != null) { "branding.$label: no classpath resource $res" }
        }
        name?.let { require(it.length <= 100) { "branding.name is too long" } }
        version?.let { require(it.length <= 50) { "branding.version is too long" } }
        return BrandingDefinition(name?.trim(), version?.trim(), logo?.removePrefix("/"), favicon?.removePrefix("/"), showPoweredBy)
    }
}
