package cl.inacap.sistema_alerta.data.remote

import cl.inacap.sistema_alerta.BuildConfig
import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.realtime.Realtime

object SupabaseClient {
    private val supabaseUrl: String = requerirConfig("SUPABASE_URL", BuildConfig.SUPABASE_URL)
    private val supabaseKey: String = requerirConfig("SUPABASE_KEY", BuildConfig.SUPABASE_KEY)

    val client = createSupabaseClient(
        supabaseUrl = supabaseUrl,
        supabaseKey = supabaseKey
    ) {
        install(Postgrest)
        install(Realtime)
    }

    private fun requerirConfig(nombre: String, valor: String): String {
        if (valor.isBlank()) {
            throw IllegalStateException(
                "Falta la credencial $nombre en local.properties (se inyecta via BuildConfig)"
            )
        }
        return valor
    }
}
