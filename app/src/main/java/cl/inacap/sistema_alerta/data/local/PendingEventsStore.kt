package cl.inacap.sistema_alerta.data.local

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import cl.inacap.sistema_alerta.data.models.SystemEventInsert
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Cola local de eventos que no pudieron subirse a Supabase.
 *
 * - Se guarda en `filesDir/eventos_pendientes_supabase.json` de forma atomica
 *   (se escribe un .tmp y luego se renombra).
 * - El contenido se cifra con AES-GCM usando una clave generada y custodiada
 *   por Android Keystore (no queda texto plano en disco).
 */
class PendingEventsStore(context: Context) {

    private val appContext = context.applicationContext
    private val archivo = File(appContext.filesDir, ARCHIVO)
    private val archivoTmp = File(appContext.filesDir, "$ARCHIVO.tmp")
    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(SystemEventInsert.serializer())
    private val mutex = Mutex()
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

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

    /** Ultimo numero de secuencia de evento aceptado desde el Arduino (anti-replay y dedupe). */
    fun obtenerUltimoSeqEvento(): Int = prefs.getInt(KEY_ULTIMO_SEQ, 0)

    fun guardarUltimoSeqEvento(seq: Int) {
        prefs.edit().putInt(KEY_ULTIMO_SEQ, seq).apply()
    }

    private fun leerInterno(): List<SystemEventInsert> {
        if (!archivo.exists()) return emptyList()
        return try {
            val contenido = archivo.readText()
            if (contenido.isBlank()) return emptyList()

            val textoPlano = descifrar(contenido)
                ?: if (contenido.trimStart().startsWith("[")) contenido else null

            if (textoPlano == null) {
                respaldarCorrupto()
                emptyList()
            } else {
                json.decodeFromString(serializer, textoPlano)
            }
        } catch (_: Exception) {
            respaldarCorrupto()
            emptyList()
        }
    }

    private fun respaldarCorrupto() {
        val respaldo = File(
            archivo.parentFile,
            "eventos_pendientes_supabase_corrupto_${System.currentTimeMillis()}.json"
        )
        try {
            archivo.renameTo(respaldo)
        } catch (_: Exception) {
            archivo.delete()
        }
    }

    private fun escribirInterno(lista: List<SystemEventInsert>) {
        val texto = json.encodeToString(serializer, lista)
        try {
            val cifrado = cifrar(texto)
            archivoTmp.writeText(cifrado)
            // renameTo no reemplaza de forma fiable un archivo existente en todas
            // las plataformas: se elimina el destino justo antes de renombrar.
            if (archivo.exists()) archivo.delete()
            if (!archivoTmp.renameTo(archivo)) {
                // Ultimo recurso si el sistema rechaza el rename.
                archivo.writeText(cifrado)
                archivoTmp.delete()
            }
        } catch (_: Exception) {
            try {
                archivoTmp.delete()
            } catch (_: Exception) {
            }
        }
    }

    private fun cifrar(textoPlano: String): String {
        val cipher = Cipher.getInstance(TRANSFORMACION)
        val iv = ByteArray(IV_BYTES).also { SecureRandom().nextBytes(it) }
        cipher.init(Cipher.ENCRYPT_MODE, obtenerClave(), GCMParameterSpec(TAG_BITS, iv))
        val cifrado = cipher.doFinal(textoPlano.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(iv, Base64.NO_WRAP) +
            ":" +
            Base64.encodeToString(cifrado, Base64.NO_WRAP)
    }

    private fun descifrar(contenido: String): String? {
        return try {
            val partes = contenido.trim().split(":")
            if (partes.size != 2) return null
            val iv = Base64.decode(partes[0], Base64.NO_WRAP)
            val cifrado = Base64.decode(partes[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMACION)
            cipher.init(Cipher.DECRYPT_MODE, obtenerClave(), GCMParameterSpec(TAG_BITS, iv))
            String(cipher.doFinal(cifrado), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    private fun obtenerClave(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existente = keyStore.getEntry(ALIAS_CLAVE, null) as? KeyStore.SecretKeyEntry
        if (existente != null) return existente.secretKey

        val generador = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generador.init(
            KeyGenParameterSpec.Builder(
                ALIAS_CLAVE,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generador.generateKey()
    }

    companion object {
        const val ARCHIVO = "eventos_pendientes_supabase.json"
        private const val PREFS_NAME = "bridge_state"
        private const val KEY_ULTIMO_SEQ = "ultimo_seq_evento"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val ALIAS_CLAVE = "sistema_alerta_pendientes_key"
        private const val TRANSFORMACION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128
    }
}
