package io.github.moonnaya.tempstation.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class Metric(val key: String, val label: String, val unit: String)

@Serializable
data class Point(val ts: Long, val value: Double)

@Serializable
data class StationSeries(@SerialName("station_id") val stationId: String, val points: List<Point>)

@Serializable
data class ReadingsResponse(val metric: String, val unit: String, val series: List<StationSeries>)

@Serializable
data class Station(
    @SerialName("station_id") val stationId: String,
    val online: Boolean,
    @SerialName("last_seen") val lastSeen: Long? = null,
)

/** Mensaje del WebSocket: "reading" (valores de un instante) o "status" (online/offline). */
@Serializable
data class LiveMessage(
    val type: String,
    @SerialName("station_id") val stationId: String,
    val ts: Long,
    val values: Map<String, Double> = emptyMap(),
    val online: Boolean? = null,
)

data class LiveReading(val stationId: String, val ts: Long, val values: Map<String, Double>)

sealed interface LiveEvent {
    data object Connected : LiveEvent
    data class Reading(val reading: LiveReading) : LiveEvent
    data class Status(val stationId: String, val online: Boolean) : LiveEvent
}
