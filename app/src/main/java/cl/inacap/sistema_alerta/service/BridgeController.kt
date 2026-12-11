package cl.inacap.sistema_alerta.service

import android.bluetooth.BluetoothDevice
import cl.inacap.sistema_alerta.data.bluetooth.BluetoothManager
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

class BridgeController(
    private val btManager: BluetoothManager,
    private val scope: CoroutineScope,
    private val onLog: (String) -> Unit,
    private val pendientesStore: PendingEventsStore,
    private val onPendientesCambiaron: (Int) -> Unit = {}
) {
    private val supabase = SupabaseClient.client
    private var jobBluetoothToCloud: Job? = null
    private var jobCloudToBluetooth: Job? = null
    private var jobSyncPeriodico: Job? = null
    private var ultimoComandoEnviado: String? = null
    private var dispositivo: BluetoothDevice? = null
    private val syncMutex = Mutex()

    @Volatile
    private var puenteActivo = false

    fun iniciarPuente(device: BluetoothDevice? = null) {
        if (device != null) dispositivo = device
        detenerPuente()
        puenteActivo = true
        ultimoComandoEnviado = null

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
            while (puenteActivo) {
                val dev = dispositivo
                if (dev == null) {
                    delay(RECONEXION_MS)
                    continue
                }

                if (!btManager.estaConectado()) {
                    onLog("Bluetooth desconectado. Reintentando...")
                    val reconectado = btManager.conectar(dev)
                    if (!reconectado) {
                        delay(RECONEXION_MS)
                        continue
                    }
                    onLog("Bluetooth reconectado. Restaurando estado...")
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
                    procesarTramaArduino(linea)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onLog("Conexión Bluetooth interrumpida: ${e.message}")
                    btManager.cerrar()
                    delay(RECONEXION_MS)
                }
            }
        }
    }

    // FLUJO 2: Escuchar ordenes remotas en Supabase (Realtime) -> Enviar al Arduino.
    private fun iniciarFlujoCloud() {
        jobCloudToBluetooth = scope.launch(Dispatchers.IO) {
            try {
                val canal = supabase.channel("puente-device-state")
                val cambios = canal.postgresChangeFlow<PostgresAction.Update>(schema = "public") {
                    table = "device_state"
                }
                canal.subscribe()
                onLog("Suscrito a Supabase Realtime (device_state)")

                cambios.collect { accion ->
                    val estado = accion.decodeRecord<DeviceState>()
                    val cmd = estado.currentCommand.trim()
                    if (cmd.isNotEmpty() && cmd != ultimoComandoEnviado) {
                        ultimoComandoEnviado = cmd
                        onLog("Nube -> Comando recibido: '$cmd'")
                        if (!btManager.enviarComando(cmd)) {
                            onLog("No se pudo enviar '$cmd' (socket caído); se reintentará al reconectar")
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onLog("Error en Realtime: ${e.message}")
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

            ultimoComandoEnviado = cmd
            val enviado = btManager.enviarComando(cmd)
            onLog("Estado reenviado al reconectar: '$cmd'${if (enviado) "" else " (falló)"}")
        } catch (e: Exception) {
            onLog("No se pudo leer device_state al reconectar: ${e.message}")
        }
    }

    private suspend fun procesarTramaArduino(linea: String) {
        val partes = linea.split(",")
        val tipoTrama = partes.firstOrNull()?.trim() ?: return

        try {
            when (tipoTrama) {
                "INTRUSION" -> {
                    val distancia = partes.getOrNull(1)?.trim()?.toIntOrNull() ?: 0
                    subirEventoOEncolar(
                        SystemEventInsert(
                            userId = null,
                            eventType = "ALERTA_INTRUSION",
                            description = "Intrusión detectada por sensor a $distancia cm",
                            distanceCm = distancia
                        )
                    )
                    actualizarEstadoRemoto(isArmed = true, isAlarmActive = true, distancia = distancia)
                    sincronizarEventosPendientes()
                }

                "ESTADO" -> {
                    val estado = partes.getOrNull(1)?.trim() ?: return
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
            }
        } catch (e: Exception) {
            onLog("Error procesando trama: ${e.message}")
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
    }

    companion object {
        private const val RECONEXION_MS = 4_000L
        private const val INTERVALO_SYNC_MS = 15_000L
    }
}
