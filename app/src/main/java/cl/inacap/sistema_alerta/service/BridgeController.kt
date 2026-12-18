package cl.inacap.sistema_alerta.service

import android.bluetooth.BluetoothDevice
import cl.inacap.sistema_alerta.data.bluetooth.BluetoothManager
import cl.inacap.sistema_alerta.data.bluetooth.SecureFrame
import cl.inacap.sistema_alerta.data.bluetooth.SecureFrameCodec
import cl.inacap.sistema_alerta.data.local.PendingEventsStore
import cl.inacap.sistema_alerta.data.models.DeviceState
import cl.inacap.sistema_alerta.data.models.SystemEventInsert
import cl.inacap.sistema_alerta.data.remote.SupabaseClient
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.realtime.PostgresAction
import io.github.jan.supabase.realtime.channel
import io.github.jan.supabase.realtime.decodeRecord
import io.github.jan.supabase.realtime.postgresChangeFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class EstadoPuente { CONECTADO, RECONECTANDO, DESCONECTADO }

class BridgeController(
    private val btManager: BluetoothManager,
    private val scope: CoroutineScope,
    private val onLog: (String) -> Unit,
    private val pendientesStore: PendingEventsStore,
    private val onPendientesCambiaron: (Int) -> Unit = {},
    private val onEstadoPuenteCambio: (EstadoPuente) -> Unit = {}
) {
    private val supabase = SupabaseClient.client
    private var jobBluetoothToCloud: Job? = null
    private var jobCloudToBluetooth: Job? = null
    private var jobSyncPeriodico: Job? = null
    private var ultimoComandoEnviado: String? = null
    private var dispositivo: BluetoothDevice? = null
    private val syncMutex = Mutex()
    private var seqComando: Int = 0
    private var ultimoSeqEvento: Int = pendientesStore.obtenerUltimoSeqEvento()

    @Volatile
    private var puenteActivo = false

    fun iniciarPuente(device: BluetoothDevice? = null) {
        if (device != null) dispositivo = device
        detenerPuente()
        puenteActivo = true
        ultimoComandoEnviado = null
        seqComando = 0

        onEstadoPuenteCambio(
            if (btManager.estaConectado()) EstadoPuente.CONECTADO else EstadoPuente.RECONECTANDO
        )

        iniciarFlujoBluetooth()
        iniciarFlujoCloud()
        iniciarSyncPeriodico()

        // Reintento inmediato de eventos que quedaron pendientes de otra sesion.
        scope.launch { sincronizarEventosPendientes() }
    }

    // FLUJO 1: Escuchar al Arduino (Bluetooth) -> Supabase, con reconexion automatica.
    private fun iniciarFlujoBluetooth() {
        jobBluetoothToCloud = scope.launch(Dispatchers.IO) {
            onLog("Puente activo: escuchando sensor HC-SR04...")
            var desconexionReportada = false

            while (puenteActivo) {
                val dev = dispositivo
                if (dev == null) {
                    delay(RECONEXION_MS)
                    continue
                }

                if (!btManager.estaConectado()) {
                    if (!desconexionReportada) {
                        onLog("Bluetooth desconectado. Reintentando cada ${RECONEXION_MS / 1000}s...")
                        onEstadoPuenteCambio(EstadoPuente.RECONECTANDO)
                        desconexionReportada = true
                    }
                    val reconectado = btManager.conectar(dev)
                    if (!reconectado) {
                        delay(RECONEXION_MS)
                        continue
                    }
                    onLog("Bluetooth reconectado. Restaurando estado...")
                    onEstadoPuenteCambio(EstadoPuente.CONECTADO)
                    desconexionReportada = false
                    reenviarUltimoComandoRemoto()
                }

                try {
                    val linea = btManager.leerLinea()?.trim()
                    if (linea.isNullOrEmpty()) {
                        // Si el socket se cerro por un corte, el bucle reconecta.
                        delay(if (btManager.estaConectado()) 150 else RECONEXION_MS)
                        continue
                    }
                    onLog("Arduino -> $linea")
                    when (val frame = SecureFrameCodec.parse(linea)) {
                        is SecureFrame.Invalido -> onLog("Trama rechazada (firma o formato inválido)")
                        else -> procesarFrameArduino(frame)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onLog("Conexión Bluetooth interrumpida: ${e.message}")
                    btManager.cerrar()
                    onEstadoPuenteCambio(EstadoPuente.RECONECTANDO)
                    desconexionReportada = true
                    delay(RECONEXION_MS)
                }
            }
        }
    }

    // FLUJO 2: Escuchar ordenes remotas en Supabase (Realtime) -> Enviar al Arduino.
    // Se re-suscribe automaticamente si el canal se cae (p. ej. internet por tethering BT).
    private fun iniciarFlujoCloud() {
        jobCloudToBluetooth = scope.launch(Dispatchers.IO) {
            while (puenteActivo) {
                val canal = supabase.channel("puente-device-state")
                try {
                    val cambios = canal.postgresChangeFlow<PostgresAction.Update>(schema = "public") {
                        table = "device_state"
                    }
                    canal.subscribe()
                    onLog("Suscrito a Supabase Realtime (device_state)")

                    cambios.collect { accion ->
                        val estado = accion.decodeRecord<DeviceState>()
                        val cmd = estado.currentCommand.trim()
                        if (cmd.isNotEmpty() && cmd != ultimoComandoEnviado) {
                            onLog("Nube -> Comando recibido: '$cmd'")
                            if (enviarComandoSeguro(cmd)) {
                                ultimoComandoEnviado = cmd
                            } else {
                                ultimoComandoEnviado = null
                                onLog("No se pudo enviar '$cmd' (socket caído); se reintentará al reconectar")
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onLog("Error en Realtime: ${e.message}. Reintentando en ${REINTENTO_CLOUD_MS / 1000}s...")
                } finally {
                    try {
                        canal.unsubscribe()
                    } catch (_: Exception) {
                    }
                }

                if (puenteActivo) delay(REINTENTO_CLOUD_MS)
            }
        }
    }

    private fun iniciarSyncPeriodico() {
        jobSyncPeriodico = scope.launch(Dispatchers.IO) {
            while (puenteActivo) {
                delay(INTERVALO_SYNC_MS)
                if (pendientesStore.contar() > 0) {
                    sincronizarEventosPendientes()
                }
            }
        }
    }

    /**
     * Reintenta subir los eventos locales. Solo elimina los que se suben con exito.
     * Devuelve cuantos eventos quedan pendientes.
     */
    suspend fun sincronizarEventosPendientes(): Int = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            val pendientes = pendientesStore.listar()
            if (pendientes.isEmpty()) {
                onPendientesCambiaron(0)
                return@withLock 0
            }

            var subidos = 0
            for (evento in pendientes) {
                val exito = try {
                    supabase.from("system_events").insert(evento)
                    true
                } catch (e: Exception) {
                    onLog("Pendiente no enviado, se reintentará: ${e.message}")
                    false
                }

                if (exito) {
                    pendientesStore.remover(evento)
                    subidos++
                } else {
                    // Sin red: no seguir martillando el servidor.
                    break
                }
            }

            val restantes = pendientesStore.contar()
            if (subidos > 0) {
                onLog("Sincronizados $subidos evento(s). Pendientes: $restantes")
            }
            onPendientesCambiaron(restantes)
            restantes
        }
    }

    private suspend fun reenviarUltimoComandoRemoto() {
        try {
            val estado = supabase.from("device_state")
                .select { filter { eq("id", 1) } }
                .decodeSingleOrNull<DeviceState>()
            val cmd = estado?.currentCommand?.trim()
            if (cmd.isNullOrEmpty()) return

            val enviado = enviarComandoSeguro(cmd)
            ultimoComandoEnviado = if (enviado) cmd else null
            onLog("Estado reenviado al reconectar: '$cmd'${if (enviado) "" else " (falló)"}")
        } catch (e: Exception) {
            onLog("No se pudo leer device_state al reconectar: ${e.message}")
        }
    }

    private suspend fun procesarFrameArduino(frame: SecureFrame) {
        try {
            when (frame) {
                is SecureFrame.Evento -> {
                    val seq = frame.seq
                    val distancia = frame.distanciaCm

                    if (seq > ultimoSeqEvento) {
                        subirEventoOEncolar(
                            SystemEventInsert(
                                userId = null,
                                eventType = "ALERTA_INTRUSION",
                                description = "Intrusión detectada por sensor a $distancia cm",
                                distanceCm = distancia
                            )
                        )
                        ultimoSeqEvento = seq
                        pendientesStore.guardarUltimoSeqEvento(seq)
                        actualizarEstadoRemoto(isArmed = true, isAlarmActive = true, distancia = distancia)
                        sincronizarEventosPendientes()
                    } else {
                        onLog("Evento duplicado seq=$seq (ya procesado)")
                    }

                    // Confirmar recepcion para que el Arduino limpie su buffer EEPROM.
                    enviarAck(seq)
                }

                is SecureFrame.Estado -> {
                    val estado = frame.estado
                    val armada = (estado == "ARMADO" || estado == "PANICO")
                    val alarmaActiva = (estado == "PANICO")

                    actualizarEstadoRemoto(
                        isArmed = armada,
                        isAlarmActive = alarmaActiva,
                        distancia = null
                    )

                    if (estado == "PANICO") {
                        subirEventoOEncolar(
                            SystemEventInsert(
                                userId = null,
                                eventType = "ALERTA_PROXIMIDAD_ON",
                                description = "Modo PÁNICO reportado desde el hardware",
                                distanceCm = null
                            )
                        )
                        sincronizarEventosPendientes()
                    }
                }

                is SecureFrame.Ack -> {
                    // El Arduino no envia ACK de comandos en este protocolo.
                }

                is SecureFrame.Comando -> {
                    // Un comando no deberia llegar desde el Arduino.
                }

                SecureFrame.Invalido -> {
                    onLog("Trama rechazada")
                }
            }
        } catch (e: Exception) {
            onLog("Error procesando trama: ${e.message}")
        }
    }

    private suspend fun enviarComandoSeguro(comando: String): Boolean {
        seqComando++
        if (seqComando > 65535) seqComando = 1
        val trama = SecureFrameCodec.encodeCommand(seqComando, comando)
        return btManager.enviarComando(trama)
    }

    private suspend fun enviarAck(seq: Int) {
        if (!btManager.enviarComando(SecureFrameCodec.encodeAck(seq))) {
            onLog("No se pudo enviar ACK seq=$seq")
        }
    }

    /** Intenta subir el evento; si falla lo deja en la cola local. */
    private suspend fun subirEventoOEncolar(evento: SystemEventInsert) {
        try {
            supabase.from("system_events").insert(evento)
        } catch (e: Exception) {
            pendientesStore.agregar(evento)
            val total = pendientesStore.contar()
            onLog("Sin conexión: evento guardado localmente ($total pendientes)")
            onPendientesCambiaron(total)
        }
    }

    private suspend fun actualizarEstadoRemoto(
        isArmed: Boolean,
        isAlarmActive: Boolean,
        distancia: Int?
    ) {
        try {
            supabase.from("device_state").update({
                set("is_armed", isArmed)
                set("is_alarm_active", isAlarmActive)
                distancia?.let { set("last_distance_cm", it) }
            }) { filter { eq("id", 1) } }
        } catch (e: Exception) {
            onLog("No se pudo actualizar device_state: ${e.message}")
        }
    }

    fun detenerPuente() {
        puenteActivo = false
        jobBluetoothToCloud?.cancel()
        jobCloudToBluetooth?.cancel()
        jobSyncPeriodico?.cancel()
        jobBluetoothToCloud = null
        jobCloudToBluetooth = null
        jobSyncPeriodico = null
        onEstadoPuenteCambio(EstadoPuente.DESCONECTADO)
    }

    companion object {
        private const val RECONEXION_MS = 4_000L
        private const val INTERVALO_SYNC_MS = 15_000L
        private const val REINTENTO_CLOUD_MS = 5_000L
    }
}
