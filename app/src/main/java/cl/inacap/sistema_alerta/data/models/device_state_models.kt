package cl.inacap.sistema_alerta.data.models

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class DeviceState(
    val id: Int = 1,
    @SerialName("current_command") val currentCommand: String,
    @SerialName("is_armed") val isArmed: Boolean,
    @SerialName("is_alarm_active") val isAlarmActive: Boolean,
    @SerialName("last_distance_cm") val lastDistanceCm: Int? = 0,
    @SerialName("updated_by") val updatedBy: Int? = null
)

@Serializable
data class SystemEventInsert(
    @SerialName("user_id") val userId: Int? = null,
    @SerialName("event_type") val eventType: String,
    val description: String,
    @SerialName("distance_cm") val distanceCm: Int? = null
)