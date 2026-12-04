package cl.inacap.sistema_alerta.data.remote

import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.realtime.Realtime

object SupabaseClient {
    val client = createSupabaseClient(
        supabaseUrl = "https://bsuxatfbsjjtubfifbfb.supabase.co",
        supabaseKey = "sb_publishable_qVROrRwSzECznHzG_Ub7Dw_tJKuGKpQ"
    ) {
        install(Postgrest)
        install(Realtime)
    }
}