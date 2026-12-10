package dev.synckit.android

import okhttp3.OkHttpClient
import java.io.ByteArrayInputStream
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Trusts the system CAs plus a private CA (PEM), for a self-hosted server behind a reverse proxy whose
 * certificate comes from a home CA.
 */
object TrustConfig {
    fun apply(builder: OkHttpClient.Builder, customCaPem: String?): OkHttpClient.Builder {
        if (customCaPem.isNullOrBlank()) return builder
        val tm = trustManager(customCaPem)
        val ctx = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
        return builder.sslSocketFactory(ctx.socketFactory, tm)
    }

    fun parse(pem: String): List<X509Certificate> =
        CertificateFactory.getInstance("X.509").generateCertificates(ByteArrayInputStream(pem.trim().toByteArray()))
            .map { it as X509Certificate }
            .also { require(it.isNotEmpty()) { "No certificate in the PEM text" } }

    private fun trustManager(pem: String): X509TrustManager {
        val system = defaultTrustManager(null)
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        system.acceptedIssuers.forEachIndexed { i, c -> ks.setCertificateEntry("system-$i", c) }
        parse(pem).forEachIndexed { i, c -> ks.setCertificateEntry("custom-$i", c) }
        return defaultTrustManager(ks)
    }

    private fun defaultTrustManager(ks: KeyStore?): X509TrustManager =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }
            .trustManagers.filterIsInstance<X509TrustManager>().first()
}
