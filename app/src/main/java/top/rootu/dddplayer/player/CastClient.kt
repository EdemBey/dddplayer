package top.rootu.dddplayer.player

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import androidx.media3.common.util.UnstableApi
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

/** Talks to DDD Player on another device (see [CastService]). */
@UnstableApi
object CastClient {

    private const val TAG = "CastClient"

    // Plain HTTP inside the home network
    private val http = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .proxy(java.net.Proxy.NO_PROXY)
        .build()

    class State(
        val isOurs: Boolean, val title: String?, val isPlaying: Boolean, val positionMs: Long, val durationMs: Long,
        val hasNext: Boolean, val hasPrevious: Boolean
    )

    /** The system of the TV does not let the app open its screen from the background. */
    class CannotOpenException : IOException()

    private fun interfaces(): List<NetworkInterface> = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().filter { it.isUp && !it.isLoopback }
    }.getOrDefault(emptyList())

    fun ownAddresses(): Set<String> =
        interfaces().flatMap { it.inetAddresses.toList() }.mapNotNull { it.hostAddress?.substringBefore('%')?.lowercase() }.toSet()

    suspend fun discover(timeoutMs: Int = 2500): List<CastDevice> = withContext(Dispatchers.IO) {
        val found = linkedMapOf<String, CastDevice>()
        try {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                socket.soTimeout = 300
                val own = ownAddresses()
                val targets = interfaces().flatMap { it.interfaceAddresses }.filter { it.address is Inet4Address }.mapNotNull { it.broadcast }
                val question = CastService.SEARCH.toByteArray()
                val buffer = ByteArray(1024)
                val deadline = System.currentTimeMillis() + timeoutMs
                var nextAsk = 0L
                while (System.currentTimeMillis() < deadline) {
                    // UDP gets lost, mostly when Wi-Fi of the TV is asleep
                    if (System.currentTimeMillis() >= nextAsk) {
                        targets.forEach { target ->
                            runCatching { socket.send(DatagramPacket(question, question.size, target, CastService.PORT)) }
                                .onFailure { Log.w(TAG, "Search at $target: ${it.message}") }
                        }
                        nextAsk = System.currentTimeMillis() + 700
                    }
                    try {
                        val packet = DatagramPacket(buffer, buffer.size)
                        socket.receive(packet)
                        val host = packet.address.hostAddress ?: continue
                        if (host in own) continue
                        val json = runCatching { JSONObject(String(packet.data, 0, packet.length)) }.getOrNull() ?: continue
                        val port = json.optInt("port").takeIf { it in 1..65535 } ?: continue
                        found[host] = CastDevice(json.optString("name").ifBlank { host }, host, port)
                    } catch (_: SocketTimeoutException) {
                        // Waiting for the rest
                    }
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "Search failed: ${e.message}")
        }
        found.values.sortedBy { it.name.lowercase() }
    }

    /** Our address in the network where the device is. Blocking. */
    fun ownAddressFor(device: CastDevice): String = Socket().use {
        it.connect(InetSocketAddress(device.host, device.port), 4000)
        it.localAddress.hostAddress!!
    }

    private fun call(device: CastDevice, command: String, body: JSONObject?): String {
        val request = Request.Builder().url("http://${device.host}:${device.port}/ddd/$command").header(CastService.HEADER, "1")
        if (body != null) request.post(body.toString().toRequestBody("application/json".toMediaType()))
        http.newCall(request.build()).execute().use { response ->
            if (response.code == 409) throw CannotOpenException()
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            return response.body.string()
        }
    }

    /** Blocking, like the rest. */
    fun play(device: CastDevice, playlist: JSONObject) {
        call(device, "play", playlist)
    }

    fun control(device: CastDevice, command: String, positionMs: Long = 0) {
        call(device, "control", JSONObject().put("cmd", command).put("positionMs", positionMs))
    }

    /** Null: nothing is open there. @param token of our proxy, to learn whether its video is playing */
    fun state(device: CastDevice, token: String = ""): State? {
        val json = JSONObject(call(device, "state?token=$token", null))
        if (!json.has("ours")) return null
        return State(
            json.getBoolean("ours"), json.optString("title").ifEmpty { null }, json.optBoolean("playing"), json.optLong("positionMs"),
            json.optLong("durationMs"), json.optBoolean("hasNext"), json.optBoolean("hasPrevious")
        )
    }
}
