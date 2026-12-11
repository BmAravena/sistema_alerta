package cl.inacap.sistema_alerta.data.local

import android.content.Context
import cl.inacap.sistema_alerta.data.models.SystemEventInsert
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Cola local de eventos que no pudieron subirse a Supabase.
 *
 * Se guarda en `filesDir/eventos_pendientes_supabase.json` de forma atomica
 * (se escribe un .tmp y luego se renombra) para no dejar el archivo a medias
 * si la app muere durante la escritura.
 */
class PendingEventsStore(context: Context) {

    private val archivo = File(context.filesDir, ARCHIVO)
    private val archivoTmp = File(context.filesDir, "$ARCHIVO.tmp")
    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(SystemEventInsert.serializer())
    private val mutex = Mutex()

    suspend fun agregar(evento: SystemEventInsert) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val lista = leerInterno().toMutableList()
            lista.add(evento)
            escribirInterno(lista)
        }
    }

    suspend fun remover(evento: SystemEventInsert) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val lista = leerInterno().toMutableList()
            val indice = lista.indexOf(evento)
            if (indice >= 0) {
                lista.removeAt(indice)
                escribirInterno(lista)
            }
        }
    }

    suspend fun listar(): List<SystemEventInsert> = withContext(Dispatchers.IO) {
        mutex.withLock { leerInterno() }
    }

    suspend fun contar(): Int = withContext(Dispatchers.IO) {
        mutex.withLock { leerInterno().size }
    }

    private fun leerInterno(): List<SystemEventInsert> {
        if (!archivo.exists()) return emptyList()
        return try {
            val texto = archivo.readText()
            if (texto.isBlank()) emptyList() else json.decodeFromString(serializer, texto)
        } catch (_: Exception) {
            // JSON corrupto: se respalda y se empieza la cola vacia para no bloquear la app.
            val respaldo = File(
                archivo.parentFile,
                "eventos_pendientes_supabase_corrupto_${System.currentTimeMillis()}.json"
            )
            try {
                archivo.renameTo(respaldo)
            } catch (_: Exception) {
                archivo.delete()
            }
            emptyList()
        }
    }

    private fun escribirInterno(lista: List<SystemEventInsert>) {
        val texto = json.encodeToString(serializer, lista)
        try {
            archivoTmp.writeText(texto)
            // renameTo no reemplaza de forma fiable un archivo existente en todas
            // las plataformas: se elimina el destino justo antes de renombrar.
            if (archivo.exists()) archivo.delete()
            if (!archivoTmp.renameTo(archivo)) {
                // Ultimo recurso si el sistema rechaza el rename.
                archivo.writeText(texto)
                archivoTmp.delete()
            }
        } catch (_: Exception) {
            try {
                archivoTmp.delete()
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        const val ARCHIVO = "eventos_pendientes_supabase.json"
    }
}
