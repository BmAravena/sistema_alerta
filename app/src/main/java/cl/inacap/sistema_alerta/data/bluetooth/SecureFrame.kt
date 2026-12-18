package cl.inacap.sistema_alerta.data.bluetooth

import cl.inacap.sistema_alerta.BuildConfig
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Tramas autenticadas para el enlace Bluetooth RFCOMM con el HC-05.
 *
 * Formato en texto: "<payload>,<hmac>"
 *   - I,<seq>,<cm>        Arduino -> App  : evento de intrusion
 *   - S,<seq>,<ESTADO>    Arduino -> App  : estado (ARMADO/DESARMADO/PANICO)
 *   - C,<seq>,<CMD>       App -> Arduino  : comando (1, 0, A)
 *   - K,<seqAck>          App -> Arduino  : confirmacion de recepcion de evento
 *
 * El HMAC-SHA256 se trunca a 16 caracteres hex (64 bits) para que la trama
 * quepa en el buffer de 64 bytes de SoftwareSerial en el Arduino Uno.
 */
sealed class SecureFrame {
    data class Evento(val seq: Int, val distanciaCm: Int) : SecureFrame()
    data class Estado(val seq: Int, val estado: String) : SecureFrame()
    data class Ack(val seqAck: Int) : SecureFrame()
    data class Comando(val seq: Int, val comando: String) : SecureFrame()
    object Invalido : SecureFrame()
}

object SecureFrameCodec {
    private const val HMAC_ALGORITHM = "HmacSHA256"
    private const val TAG_HEX_LENGTH = 16
    private const val HEX = "0123456789abcdef"

    private val keyBytes: ByteArray by lazy {
        val key = BuildConfig.BT_HMAC_KEY
        require(key.isNotBlank()) {
            "Falta BT_HMAC_KEY en local.properties (se inyecta via BuildConfig)"
        }
        key.toByteArray(Charsets.UTF_8)
    }

    fun encodeCommand(seq: Int, comando: String): String = sign("C,$seq,$comando")

    fun encodeAck(seqAck: Int): String = sign("K,$seqAck")

    fun parse(linea: String): SecureFrame {
        val limpio = linea.trim()
        val separator = limpio.lastIndexOf(',')
        if (separator <= 0) return SecureFrame.Invalido

        val payload = limpio.substring(0, separator)
        val firma = limpio.substring(separator + 1)
        if (!firmaValida(payload, firma)) return SecureFrame.Invalido

        val partes = payload.split(",")
        return when (partes.firstOrNull()) {
            "I" -> {
                if (partes.size != 3) return SecureFrame.Invalido
                val seq = partes[1].toIntOrNull() ?: return SecureFrame.Invalido
                val distancia = partes[2].toIntOrNull() ?: return SecureFrame.Invalido
                SecureFrame.Evento(seq, distancia)
            }

            "S" -> {
                if (partes.size != 3) return SecureFrame.Invalido
                val seq = partes[1].toIntOrNull() ?: return SecureFrame.Invalido
                val estado = partes[2]
                if (estado != "ARMADO" && estado != "DESARMADO" && estado != "PANICO") {
                    return SecureFrame.Invalido
                }
                SecureFrame.Estado(seq, estado)
            }

            "K" -> {
                if (partes.size != 2) return SecureFrame.Invalido
                val seqAck = partes[1].toIntOrNull() ?: return SecureFrame.Invalido
                SecureFrame.Ack(seqAck)
            }

            else -> SecureFrame.Invalido
        }
    }

    private fun sign(payload: String): String = "$payload,${hmacHex(payload)}"

    private fun hmacHex(payload: String): String {
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(SecretKeySpec(keyBytes, HMAC_ALGORITHM))
        val digest = mac.doFinal(payload.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(TAG_HEX_LENGTH)
        var i = 0
        while (sb.length < TAG_HEX_LENGTH && i < digest.size) {
            val b = digest[i].toInt() and 0xFF
            sb.append(HEX[b ushr 4]).append(HEX[b and 0x0F])
            i++
        }
        return sb.toString()
    }

    private fun firmaValida(payload: String, firma: String): Boolean {
        if (firma.length != TAG_HEX_LENGTH) return false
        val esperada = hmacHex(payload).toByteArray(Charsets.UTF_8)
        val recibida = firma.lowercase().toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(esperada, recibida)
    }
}
