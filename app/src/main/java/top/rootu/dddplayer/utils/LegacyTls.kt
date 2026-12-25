package top.rootu.dddplayer.utils

import android.content.Context
import android.os.Build
import android.util.Base64
import android.util.Log
import okhttp3.OkHttpClient
import org.conscrypt.Conscrypt
import java.io.ByteArrayInputStream
import java.security.KeyStore
import java.security.Security
import java.security.cert.CertificateFactory
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Android 4.4 has TLS 1.2 off and no AES-GCM, and its roots are of 2013 (Let's Encrypt fails up to 7.1):
 * Conscrypt goes first among the providers, and verifying clients get Mozilla's roots (assets/cacert.pem).
 */
object LegacyTls {
    private var factory: SSLSocketFactory? = null
    private var trust: X509TrustManager? = null

    fun install(context: Context) {
        if (Build.VERSION.SDK_INT >= 25 || factory != null) return
        try {
            if (Build.VERSION.SDK_INT < 21) Security.insertProviderAt(Conscrypt.newProvider(), 1)
            val roots = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null) }
            val certificates = CertificateFactory.getInstance("X.509")
            context.assets.open("cacert.pem").use { it.reader(Charsets.US_ASCII).readText() }
                .split("-----BEGIN CERTIFICATE-----").drop(1).forEachIndexed { i, block ->
                    val der = Base64.decode(block.substringBefore("-----END"), Base64.DEFAULT)
                    roots.setCertificateEntry("ca$i", certificates.generateCertificate(ByteArrayInputStream(der)))
                }
            val managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(roots) }
            val manager = managers.trustManagers[0] as X509TrustManager
            factory = SSLContext.getInstance("TLS").apply { init(null, arrayOf(manager), null) }.socketFactory
            trust = manager
            HttpsURLConnection.setDefaultSSLSocketFactory(factory) // the torrent engine's plain URL requests
        } catch (e: Exception) {
            Log.w("LegacyTls", "Current roots not installed", e)
        }
    }

    /** For clients that check certificates (the player's own accepts any). */
    fun apply(builder: OkHttpClient.Builder): OkHttpClient.Builder {
        val f = factory
        val t = trust
        if (f != null && t != null) builder.sslSocketFactory(f, t)
        return builder
    }
}
