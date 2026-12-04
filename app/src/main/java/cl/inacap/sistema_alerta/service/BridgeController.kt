package cl.inacap.sistema_alerta.service

import cl.inacap.sistema_alerta.data.bluetooth.BluetoothManager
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
import kotlinx.coroutines.launch

class BridgeController(
    private val btManager: BluetoothManager,
    private val scope: CoroutineScope,
    private val onLog: (String) -> Unit
) {
    private val supabase = SupabaseClient.client
    private var jobBluetoothToCloud: Job? = null
    private var jobCloudToBluetooth: Job? = null
    private var ultimoComandoEnviado: String? = null

    fun iniciarPuente() {
        detenerPuente()
        ultimoComandoEnviado = null

        // FLUJO 1: Escuchar al Arduino (Bluetooth) -> Subir a Supabase
        jobBluetoothToCloud = scope.launch(Dispatchers.IO) {
            onLog("Puente activo: escuchando sensor HC-SR04...")
            try {
                while (btManager.estaConectado()) {
                    val linea = btManager.leerLinea()?.trim()
                    if (linea.isNullOrEmpty()) continue

                    onLog("Arduino -> $linea")
                    procesarTramaArduino(linea)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onLog("Conexión Bluetooth interrumpida: ${e.message}")
            }
        }

        // FLUJO 2: Escuchar órdenes remotas en Supabase (Realtime) -> Enviar al Arduino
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
                        btManager.enviarComando(cmd)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onLog("Error en Realtime: ${e.message}")
            }
        }
    }

    private suspend fun procesarTramaArduino(linea: String) {
        val partes = linea.split(",")
        val tipoTrama = partes.firstOrNull()?.trim() ?: return

        try {
            when (tipoTrama) {
                "INTRUSION" -> {
                    val distancia = partes.getOrNull(1)?.trim()?.toIntOrNull() ?: 0
                    supabase.from("system_events").insert(
                        SystemEventInsert(
                            userId = null,
                            eventType = "ALERTA_INTRUSION",
                            description = "Intrusión detectada por sensor a $distancia cm",
                            distanceCm = distancia
                        )
                    )
                    supabase.from("device_state").update({
                        set("is_alarm_active", true)
                        set("last_distance_cm", distancia)
                    }) { filter { eq("id", 1) } }
                }

                "ESTADO" -> {
                    val estado = partes.getOrNull(1)?.trim() ?: return
                    val armada = (estado == "ARMADO" || estado == "PANICO")
                    val alarmaActiva = (estado == "PANICO")

                    supabase.from("device_state").update({
                        set("is_armed", armada)
                        set("is_alarm_active", alarmaActiva)
                    }) { filter { eq("id", 1) } }

                    if (estado == "PANICO") {
                        supabase.from("system_events").insert(
                            SystemEventInsert(
                                userId = null,
                                eventType = "ALERTA_PROXIMIDAD_ON",
                                description = "Modo PÁNICO reportado desde el hardware",
                                distanceCm = null
                            )
                        )
                    }
                }
            }
        } catch (e: Exception) {
            onLog("Error subiendo a Supabase: ${e.message}")
        }
    }

    fun detenerPuente() {
        jobBluetoothToCloud?.cancel()
        jobCloudToBluetooth?.cancel()
        jobBluetoothToCloud = null
        jobCloudToBluetooth = null
    }
}