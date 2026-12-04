package cl.inacap.sistema_alerta.data.models

import kotlinx.serialization.Serializable

@Serializable
data class UserDto(
    val id: Int,
    val username: String,
    val password_hash: String,
    val role: String,
    val is_active: Boolean = true
)


data class UserInsertDto(
    val username: String,
    val password_hash: String,
    val role: String,
    val is_active: Boolean = true
)