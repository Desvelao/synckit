package dev.synckit.server

import dev.synckit.protocol.SynckitJson
import dev.synckit.protocol.model.Branding
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BrandingTest {
    private suspend fun ServerHarness.branding(): Branding {
        val res = http.get("/api/branding") // public, no protocol headers
        assertEquals(HttpStatusCode.OK, res.status)
        return SynckitJson.decodeFromString(Branding.serializer(), res.bodyAsText())
    }

    @Test
    fun `without branding the pages keep synckit's defaults`() = withServer {
        val b = branding()
        assertEquals(Branding(showPoweredBy = true), b)
        assertEquals(HttpStatusCode.NotFound, http.get("/branding/logo.svg").status)
    }

    @Test
    fun `an app brands the pages`() = withServer(testApp {
        branding {
            name = "Garage"
            version = "1.4.0"
            logo = "branding/logo.svg"
            favicon = "/branding/logo.svg"
            showPoweredBy = false
        }
    }) {
        assertEquals(Branding(showPoweredBy = false, name = "Garage", version = "1.4.0", logoUrl = "/branding/logo.svg", faviconUrl = "/branding/favicon.svg"), branding())
        val logo = http.get("/branding/logo.svg")
        assertEquals(HttpStatusCode.OK, logo.status)
        assertEquals("image/svg+xml", logo.headers["Content-Type"]?.substringBefore(';'))
        assertTrue(logo.headers["Content-Security-Policy"].orEmpty().contains("default-src 'self'"))
        assertTrue(logo.bodyAsText().startsWith("<svg"))
        assertEquals(HttpStatusCode.OK, http.get("/branding/favicon.svg").status)
        // Only the two declared files are served.
        assertEquals(HttpStatusCode.NotFound, http.get("/branding/logo.png").status)
        assertEquals(HttpStatusCode.NotFound, http.get("/branding/..%2Fbranding%2Flogo.svg").status)
    }

    @Test
    fun `empty values hide synckit's defaults and the environment wins`() = withServer(
        testApp { branding { name = "Garage"; version = ""; logo = "" } },
        configure = { it.copy(brandName = "Garage EU", brandVersion = "2.0.1") },
    ) {
        val b = branding()
        assertEquals("Garage EU", b.name)
        assertEquals("2.0.1", b.version)
        assertEquals("", b.logoUrl)
        assertNull(b.faviconUrl)
    }

    @Test
    fun `bad logos fail when the app is built`() {
        assertFailsWith<IllegalArgumentException> { testApp { branding { logo = "branding/missing.svg" } } }
        assertFailsWith<IllegalArgumentException> { testApp { branding { favicon = "branding/logo.gif" } } }
    }
}
