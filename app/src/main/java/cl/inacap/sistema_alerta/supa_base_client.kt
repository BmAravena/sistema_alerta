package cl.inacap.sistema_alerta

import cl.inacap.sistema_alerta.data.remote.SupabaseClient

/**
 * Alias historico. Delega en el cliente unico de data.remote para no
 * duplicar la configuracion ni las credenciales (inyectadas via BuildConfig).
 */
object SupabaseClientInstance {
    val client = SupabaseClient.client
}
