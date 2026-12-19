package io.github.moonnaya.tempstation.data

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/** Acceso al backend: histórico por REST y lecturas en directo por WebSocket. */
interface StationSource {
    suspend fun metrics(): List<Metric>
    suspend fun stations(): List<Station>
    /** Puntos de la medida en los últimos [minutes] minutos, por estación. */
    suspend fun readings(metric: String, minutes: Int): Map<String, List<Point>>
    /** Termina (con o sin error) cuando se cae la conexión; quien la recoge decide si reconectar. */
    fun liveEvents(): Flow<LiveEvent>
}

/**
 * Cliente HTTPS/WSS. El certificado del servidor lo valida Android con la CA propia incluida en la app
 * (res/xml/network_security_config.xml); el token va en la cabecera Authorization de cada petición.
 */
class HttpStationSource(
    private val baseUrl: String,
    private val token: String,
) : StationSource {

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true }

    private fun request(url: String) = Request.Builder()
        .url(url)
        .header("Authorization", "Bearer $token")
        .build()

    override suspend fun metrics(): List<Metric> =
        json.decodeFromString(get("$baseUrl/api/metrics"))

    override suspend fun stations(): List<Station> =
        json.decodeFromString(get("$baseUrl/api/stations"))

    override suspend fun readings(metric: String, minutes: Int): Map<String, List<Point>> {
        val url = "$baseUrl/api/readings".toHttpUrl().newBuilder()
            .addQueryParameter("metric", metric)
            .addQueryParameter("minutes", minutes.toString())
            .build()
        return json.decodeFromString<ReadingsResponse>(get(url.toString()))
            .series.associate { it.stationId to it.points }
    }

    private suspend fun get(url: String): String = withContext(Dispatchers.IO) {
        client.newCall(request(url)).execute().use { response ->
            when {
                response.code == 401 -> throw IOException("token no válido (revisa tempstation.apiToken)")
                !response.isSuccessful -> throw IOException("HTTP ${response.code}")
            }
            response.body.string()
        }
    }

    override fun liveEvents(): Flow<LiveEvent> = callbackFlow {
        val socket = client.newWebSocket(request("$baseUrl/ws/readings"), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                trySend(LiveEvent.Connected)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val msg = runCatching { json.decodeFromString<LiveMessage>(text) }.getOrNull() ?: return
                when (msg.type) {
                    "reading" -> trySend(LiveEvent.Reading(LiveReading(msg.stationId, msg.ts, msg.values)))
                    "status" -> msg.online?.let { trySend(LiveEvent.Status(msg.stationId, it)) }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                close()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                close(t)
            }
        })
        awaitClose { socket.cancel() }
    }
}
