package io.github.moonnaya.tempstation.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class Metric(val key: String, val label: String, val unit: String)

@Serializable
data class Point(val ts: Long, val value: Double)

/** Identifica una serie de la gráfica: un sensor (módulo) de una placa. */
data class SensorKey(val deviceId: String, val sensorId: String)

@Serializable
data class SensorSeries(
    @SerialName("device_id") val deviceId: String,
    @SerialName("sensor_id") val sensorId: String,
    val points: List<Point>,
)

@Serializable
data class ReadingsResponse(val metric: String, val unit: String, val series: List<SensorSeries>)

@Serializable
data class SensorInfo(
    @SerialName("sensor_id") val sensorId: String,
    val name: String? = null,
)

@Serializable
data class Device(
    @SerialName("device_id") val deviceId: String,
    val name: String? = null,
    val online: Boolean,
    val sensors: List<SensorInfo> = emptyList(),
)

/** Mensaje del WebSocket: "reading" (valores de un sensor en un instante) o "status" (placa online/offline). */
@Serializable
data class LiveMessage(
    val type: String,
    @SerialName("device_id") val deviceId: String,
    @SerialName("sensor_id") val sensorId: String? = null,
    @SerialName("device_name") val deviceName: String? = null,
    @SerialName("sensor_name") val sensorName: String? = null,
    val ts: Long,
    val values: Map<String, Double> = emptyMap(),
    val online: Boolean? = null,
)

data class LiveReading(
    val key: SensorKey,
    val ts: Long,
    val values: Map<String, Double>,
    val deviceName: String? = null,
    val sensorName: String? = null,
)

sealed interface LiveEvent {
    data object Connected : LiveEvent
    data class Reading(val reading: LiveReading) : LiveEvent
    data class Status(val deviceId: String, val online: Boolean) : LiveEvent
}
