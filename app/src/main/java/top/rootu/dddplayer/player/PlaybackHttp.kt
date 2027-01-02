package top.rootu.dddplayer.player

import android.annotation.SuppressLint
import android.content.Context
import androidx.core.net.toUri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import okhttp3.OkHttpClient
import top.rootu.dddplayer.App.Companion.USER_AGENT
import top.rootu.dddplayer.R
import top.rootu.dddplayer.data.SettingsRepository
import top.rootu.dddplayer.logic.TorBoxLogic
import java.io.IOException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/** The requests of the player, shared with downloads and casting: a server sees the same client in all of them. */
@UnstableApi
object PlaybackHttp {

    @SuppressLint("CustomX509TrustManager")
    private val trustAll = object : X509TrustManager {
        @SuppressLint("TrustAllX509TrustManager")
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        @SuppressLint("TrustAllX509TrustManager")
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    }

    fun clientBuilder(): OkHttpClient.Builder {
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(trustAll), SecureRandom()) }
        return OkHttpClient.Builder()
            .connectTimeout(60, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            // TCP keepalive: соединение на паузе не выкидывается роутером, мертвое замечается сразу
            .socketFactory(KeepAliveSocketFactory())
            // Разрешаем самоподписанные сертификаты (для пользовательских серверов с видео)
            .sslSocketFactory(ssl.socketFactory, trustAll)
            .hostnameVerifier { _, _ -> true }
    }

    /** Заголовки запросов видео: свои заголовки источника и наш User-Agent, если источник его не задал. */
    fun requestHeaders(headers: Map<String, String>): Map<String, String> =
        if (headers.keys.any { it.equals("User-Agent", ignoreCase = true) }) headers
        else headers + ("User-Agent" to USER_AGENT)

    /** Resolves `torbox://<torrentId>/<fileId>/<name>` to a temporary TorBox CDN URL on demand. */
    fun resolveTorBox(context: Context, dataSpec: DataSpec): DataSpec {
        val ref = TorBoxLogic.parseUri(dataSpec.uri) ?: return dataSpec
        val apiKey = SettingsRepository.getInstance(context).getTorBoxApiKey()
        if (apiKey.isBlank()) throw IOException(context.getString(R.string.torbox_error_no_api_key))
        return dataSpec.withUri(TorBoxClient.requestDownloadUrl(apiKey, ref.torrentId, ref.fileId).toUri())
    }

    private val client by lazy { clientBuilder().readTimeout(30, TimeUnit.SECONDS).connectTimeout(20, TimeUnit.SECONDS).build() }

    /** Reads whatever the player can play (http, file, content, smb, torrent, torbox) without a player. */
    fun sourceFactory(context: Context, headers: Map<String, String>): DataSource.Factory {
        val app = context.applicationContext
        SmbConnections.init(app)
        TorrentEngine.init(app)
        val itemHeaders = requestHeaders(headers)
        return ResolvingDataSource.Factory(
            SmbRoutingDataSource.Factory(DefaultDataSource.Factory(app, OkHttpDataSource.Factory(client)))
        ) { resolveTorBox(app, it).withAdditionalHeaders(itemHeaders) }
    }
}
