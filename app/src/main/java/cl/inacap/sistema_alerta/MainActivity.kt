package cl.inacap.sistema_alerta

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager as AndroidBluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import cl.inacap.sistema_alerta.data.*
import cl.inacap.sistema_alerta.data.bluetooth.BluetoothManager
import cl.inacap.sistema_alerta.data.local.PendingEventsStore
import cl.inacap.sistema_alerta.data.models.DeviceState
import cl.inacap.sistema_alerta.data.models.SystemEventInsert
import cl.inacap.sistema_alerta.data.models.UserDto
import cl.inacap.sistema_alerta.data.models.UserInsertDto
import cl.inacap.sistema_alerta.data.remote.SupabaseClient
import cl.inacap.sistema_alerta.service.BridgeController
import cl.inacap.sistema_alerta.service.EstadoPuente
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.postgrest.query.Columns
import io.github.jan.supabase.postgrest.query.Order
import io.github.jan.supabase.realtime.PostgresAction
import io.github.jan.supabase.realtime.channel
import io.github.jan.supabase.realtime.decodeRecord
import io.github.jan.supabase.realtime.postgresChangeFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.mindrot.jbcrypt.BCrypt

@Serializable
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val userId = intent.getIntExtra("USER_ID", -1)
        val username = intent.getStringExtra("USERNAME") ?: "Invitado"
        val role = intent.getStringExtra("ROLE") ?: "operador"

        setContent {
            MaterialTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    DashboardScreen(userId = userId, username = username, role = role)
                }
            }
        }
    }
}

fun formatearFechaHora(isoTimestamp: String): String {
    return try {
        val partes = isoTimestamp.split("T")
        val fecha = partes[0].split("-")
        val hora = partes[1].substring(0, 8)
        "${fecha[2]}/${fecha[1]}/${fecha[0]} | $hora"
    } catch (e: Exception) {
        isoTimestamp
    }
}

@Composable
fun DashboardScreen(userId: Int, username: String, role: String) {
    val esAdmin = role.equals("admin", ignoreCase = true)
    val esPuente = role.equals("puente", ignoreCase = true)
    val uidValido = if (userId != -1) userId else null

    var alertaProximidadActiva by remember { mutableStateOf(false) }
    var sistemaArmado by remember { mutableStateOf(false) }
    var ultimaDistanciaCm by remember { mutableStateOf<Int?>(null) }
    var dispositivoVinculado by remember { mutableStateOf(false) }
    var estadoPuente by remember { mutableStateOf(EstadoPuente.DESCONECTADO) }
    val nombreDispositivo = "grupo_e"

    var distanciaUmbral by remember { mutableFloatStateOf(50f) }
    var estadoConexionCloud by remember { mutableStateOf("Sin verificar") }

    var mostrarDialogoUsuario by remember { mutableStateOf(false) }
    var mostrarDialogoEliminar by remember { mutableStateOf(false) }
    var listaUsuariosActivos by remember { mutableStateOf<List<UserDto>>(emptyList()) }

    var eventos by remember { mutableStateOf<List<SystemEventDetailDto>>(emptyList()) }
    var cargandoHistorial by remember { mutableStateOf(false) }
    var logsPuente by remember { mutableStateOf<List<String>>(emptyList()) }
    var eventosPendientes by remember { mutableIntStateOf(0) }

    val coroutineScope = rememberCoroutineScope()
    val context = LocalContext.current
    val pendientesStore = remember { PendingEventsStore(context) }

    val androidBtAdapter: BluetoothAdapter? = remember {
        context.getSystemService(AndroidBluetoothManager::class.java)?.adapter
    }
    val btManager = remember {
        BluetoothManager(
            context = context,
            bluetoothAdapter = androidBtAdapter
        )
    }
    val bridgeController = remember {
        BridgeController(
            btManager = btManager,
            scope = coroutineScope,
            onLog = { mensaje ->
                coroutineScope.launch(Dispatchers.Main) {
                    logsPuente = (listOf(mensaje) + logsPuente).take(12)
                }
            },
            pendientesStore = pendientesStore,
            onPendientesCambiaron = { total ->
                coroutineScope.launch(Dispatchers.Main) {
                    eventosPendientes = total
                }
            },
            onEstadoPuenteCambio = { estado ->
                coroutineScope.launch(Dispatchers.Main) {
                    estadoPuente = estado
                }
            }
        )
    }

    val permisoBluetoothLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { concedido ->
        if (concedido) {
            Toast.makeText(context, "Permiso concedido, vuelve a pulsar Vincular", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(context, "Permiso denegado: habilítalo en Ajustes", Toast.LENGTH_LONG).show()
        }
    }

    val permisoNotificacionesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { concedido ->
        if (!concedido) {
            Toast.makeText(context, "Notificaciones desactivadas: puedes activarlas en Ajustes", Toast.LENGTH_SHORT).show()
        }
    }

    fun cargarHistorial() {
        coroutineScope.launch {
            cargandoHistorial = true
            try {
                eventos = SupabaseClient.client
                    .from("system_events")
                    .select(
                        columns = Columns.raw("id, event_type, description, created_at, users(username, role)")
                    ) {
                        if (!esAdmin) {
                            filter {
                                isIn("event_type", listOf("ALERTA_PROXIMIDAD_ON", "ALERTA_INTRUSION"))
                            }
                        }
                        order(column = "created_at", order = Order.DESCENDING)
                    }
                    .decodeList<SystemEventDetailDto>()
            } catch (e: Exception) {
                Toast.makeText(context, "Error al cargar historial: ${e.message}", Toast.LENGTH_SHORT).show()
            } finally {
                cargandoHistorial = false
            }
        }
    }

    fun registrarEvento(uid: Int?, tipo: String, descripcion: String, distancia: Int? = ultimaDistanciaCm) {
        coroutineScope.launch {
            val evento = SystemEventInsert(
                userId = uid,
                eventType = tipo,
                description = descripcion,
                distanceCm = distancia
            )
            try {
                SupabaseClient.client.from("system_events").insert(evento)

                if (tipo == "ALERTA_INTRUSION" || tipo == "ALERTA_PROXIMIDAD_ON") {
                    AlertaNotificationHelper.mostrarNotificacionAlerta(
                        context = context,
                        titulo = if (tipo == "ALERTA_INTRUSION") {
                            "¡Alerta de Intrusión Detectada!"
                        } else {
                            "Alerta de Proximidad Activada"
                        },
                        mensaje = descripcion
                    )
                }

                cargarHistorial()
            } catch (e: Exception) {
                // Fail-safe: el evento no se pierde si no hay red.
                pendientesStore.agregar(evento)
                eventosPendientes = pendientesStore.contar()
                Toast.makeText(
                    context,
                    "Sin conexión: evento guardado localmente para sincronizar",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    fun enviarComandoRemoto(comando: String, armada: Boolean, alarmaActiva: Boolean, tipoEvento: String, descripcion: String) {
        coroutineScope.launch {
            try {
                SupabaseClient.client.from("device_state").update({
                    set("current_command", comando)
                    set("is_armed", armada)
                    set("is_alarm_active", alarmaActiva)
                    uidValido?.let { set("updated_by", it) }
                }) {
                    filter { eq("id", 1) }
                }

                sistemaArmado = armada
                alertaProximidadActiva = alarmaActiva
                registrarEvento(uidValido, tipoEvento, descripcion)
            } catch (e: Exception) {
                Toast.makeText(context, "Error al actualizar estado remoto: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    LaunchedEffect(Unit) {
        AlertaNotificationHelper.crearCanal(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val tienePermiso = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!tienePermiso) {
                permisoNotificacionesLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        cargarHistorial()

        // Fail-safe: reintenta la cola local al abrir el panel (sin bloquear la UI).
        launch { bridgeController.sincronizarEventosPendientes() }

        // Realtime de la UI con reintento automatico ante cortes de red.
        while (true) {
            val canal = SupabaseClient.client.channel("ui-device-state")
            try {
                val estadoInicial = SupabaseClient.client
                    .from("device_state")
                    .select { filter { eq("id", 1) } }
                    .decodeSingleOrNull<DeviceState>()

                if (estadoInicial != null) {
                    sistemaArmado = estadoInicial.isArmed
                    alertaProximidadActiva = estadoInicial.isAlarmActive
                    ultimaDistanciaCm = estadoInicial.lastDistanceCm
                }

                val flujo = canal.postgresChangeFlow<PostgresAction.Update>(schema = "public") {
                    table = "device_state"
                }
                canal.subscribe()
                cargarHistorial()

                flujo.collect { accion ->
                    val nuevoEstado = accion.decodeRecord<DeviceState>()
                    sistemaArmado = nuevoEstado.isArmed
                    alertaProximidadActiva = nuevoEstado.isAlarmActive
                    ultimaDistanciaCm = nuevoEstado.lastDistanceCm
                    cargarHistorial()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Sin red o canal caido: se reintenta tras una pausa.
            } finally {
                try {
                    canal.unsubscribe()
                } catch (_: Exception) {
                }
            }
            delay(5_000L)
        }
    }

    DisposableEffect(Unit) {
        val connectivityManager = context.getSystemService(ConnectivityManager::class.java)
        val callbackRed = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                // Al recuperar red, se reintenta subir lo pendiente.
                coroutineScope.launch {
                    bridgeController.sincronizarEventosPendientes()
                }
            }
        }
        try {
            connectivityManager?.registerDefaultNetworkCallback(callbackRed)
        } catch (_: Exception) {
        }

        onDispose {
            try {
                connectivityManager?.unregisterNetworkCallback(callbackRed)
            } catch (_: Exception) {
            }
            bridgeController.detenerPuente()
            btManager.cerrar()
        }
    }

    // Modal: Crear nuevo usuario
    if (mostrarDialogoUsuario && esAdmin) {
        CrearUsuarioDialog(
            onDismiss = { mostrarDialogoUsuario = false },
            onConfirm = { nuevoUser, nuevaPass, nuevoRol ->
                coroutineScope.launch {
                    try {
                        val hash = BCrypt.hashpw(nuevaPass, BCrypt.gensalt(10))
                        SupabaseClient.client.from("users").insert(
                            UserInsertDto(
                                username = nuevoUser.trim(),
                                password_hash = hash,
                                role = nuevoRol.lowercase(),
                                is_active = true
                            )
                        )
                        registrarEvento(
                            uid = uidValido,
                            tipo = "USUARIO_CREADO",
                            descripcion = "Admin ($username) creó usuario '$nuevoUser' con rol ${nuevoRol.uppercase()}"
                        )
                        Toast.makeText(context, "Usuario '$nuevoUser' creado con éxito", Toast.LENGTH_SHORT).show()
                        mostrarDialogoUsuario = false
                    } catch (e: Exception) {
                        Toast.makeText(context, "Error al crear usuario: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        )
    }

    // Modal: Desactivar usuario (Borrado Lógico)
    if (mostrarDialogoEliminar && esAdmin) {
        EliminarUsuarioDialog(
            usuarios = listaUsuariosActivos,
            onDismiss = { mostrarDialogoEliminar = false },
            onConfirmEliminar = { usuarioObjetivo ->
                coroutineScope.launch {
                    try {
                        SupabaseClient.client
                            .from("users")
                            .update({ set("is_active", false) }) {
                                filter { eq("id", usuarioObjetivo.id) }
                            }

                        registrarEvento(
                            uid = uidValido,
                            tipo = "USUARIO_DESACTIVADO",
                            descripcion = "Admin ($username) dio de baja lógica al usuario '${usuarioObjetivo.username}'"
                        )
                        Toast.makeText(context, "Usuario '${usuarioObjetivo.username}' desactivado", Toast.LENGTH_SHORT).show()
                        mostrarDialogoEliminar = false
                    } catch (e: Exception) {
                        Toast.makeText(context, "Error al desactivar: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        )
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1. Cabecera
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = "Panel de Control Cloud",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Usuario: $username | Rol: ${role.uppercase()}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (esAdmin) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondary,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                OutlinedButton(onClick = {
                    bridgeController.detenerPuente()
                    btManager.cerrar()
                    val intent = Intent(context, LoginActivity::class.java)
                    context.startActivity(intent)
                    (context as? ComponentActivity)?.finish()
                }) {
                    Text("Salir")
                }
            }
        }

        // 2. Control Operativo Base (Disponible para Usuario Común y Administrador)
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                elevation = CardDefaults.cardElevation(defaultElevation = 4.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = if (esPuente) "Puente IoT Bluetooth" else "Control Operativo",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(12.dp))

                    // Acción 1: Vincular / Conectar Puente Bluetooth (solo rol "puente")
                    if (esPuente) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Dispositivo: $nombreDispositivo",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = when (estadoPuente) {
                                    EstadoPuente.CONECTADO -> "Puente: CONECTADO"
                                    EstadoPuente.RECONECTANDO -> "Puente: RECONECTANDO..."
                                    EstadoPuente.DESCONECTADO -> "Puente: DESCONECTADO"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = when (estadoPuente) {
                                    EstadoPuente.CONECTADO -> Color(0xFF2E7D32)
                                    EstadoPuente.RECONECTANDO -> Color(0xFFEF6C00)
                                    EstadoPuente.DESCONECTADO -> Color.Gray
                                }
                            )
                            ultimaDistanciaCm?.let { dist ->
                                Text(
                                    text = "Última lectura HC-SR04: $dist cm",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }



                        Button(
                            onClick = {
                                if (!dispositivoVinculado) {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                                        ContextCompat.checkSelfPermission(
                                            context,
                                            Manifest.permission.BLUETOOTH_CONNECT
                                        ) != PackageManager.PERMISSION_GRANTED
                                    ) {
                                        permisoBluetoothLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
                                        return@Button
                                    }

                                    coroutineScope.launch {
                                        val validacion = withContext(Dispatchers.IO) {
                                            validarYConectarBluetooth(
                                                context = context,
                                                nombreEsperado = nombreDispositivo
                                            )
                                        }

                                        when (validacion) {
                                            is BluetoothCheckResult.Error -> {
                                                dispositivoVinculado = false
                                                Toast.makeText(
                                                    context,
                                                    validacion.mensaje,
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                                return@launch
                                            }

                                            is BluetoothCheckResult.Vinculado -> {
                                                val conectado = withContext(Dispatchers.IO) {
                                                    btManager.conectar(validacion.device)
                                                }
                                                dispositivoVinculado = conectado
                                                if (conectado) {
                                                    bridgeController.iniciarPuente(validacion.device)
                                                    Toast.makeText(
                                                        context,
                                                        "Puente SPP activo con $nombreDispositivo",
                                                        Toast.LENGTH_SHORT
                                                    ).show()
                                                    registrarEvento(
                                                        uid = uidValido,
                                                        tipo = "DISPOSITIVO_VINCULADO",
                                                        descripcion = "Dispositivo $nombreDispositivo vinculado por $username"
                                                    )
                                                } else {
                                                    Toast.makeText(
                                                        context,
                                                        "No se pudo abrir el socket Bluetooth",
                                                        Toast.LENGTH_SHORT
                                                    ).show()
                                                }
                                            }
                                        }
                                    }
                                } else {
                                    bridgeController.detenerPuente()
                                    btManager.cerrar()
                                    dispositivoVinculado = false
                                    registrarEvento(
                                        uid = uidValido,
                                        tipo = "DISPOSITIVO_DESVINCULADO",
                                        descripcion = "Dispositivo $nombreDispositivo desvinculado por $username"
                                    )
                                    Toast.makeText(context, "Dispositivo desvinculado", Toast.LENGTH_SHORT).show()
                                }
                            }
                        ) {
                            Text(if (dispositivoVinculado) "Desvincular" else "Vincular Dispositivo")
                        }

                    }
                    } // fin bloque rol puente

                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Eventos pendientes: $eventosPendientes",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = if (eventosPendientes > 0) {
                                Color(0xFFC62828)
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                        OutlinedButton(
                            onClick = {
                                coroutineScope.launch {
                                    bridgeController.sincronizarEventosPendientes()
                                }
                            },
                            enabled = eventosPendientes > 0
                        ) {
                            Text("Sincronizar")
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))
                    HorizontalDivider()
                    Spacer(modifier = Modifier.height(12.dp))

                    // Acción 2: Activar y Apagar Alerta de Proximidad
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(
                                text = "Alerta de Proximidad",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = if (alertaProximidadActiva) "ACTIVADA" else "APAGADA",
                                fontWeight = FontWeight.Bold,
                                color = if (alertaProximidadActiva) Color(0xFF2E7D32) else Color(0xFFC62828)
                            )
                        }
                        Switch(
                            checked = alertaProximidadActiva,
                            onCheckedChange = { nuevoEstado ->
                                val comando = if (nuevoEstado) "A" else "0"
                                val tipo = if (nuevoEstado) "ALERTA_PROXIMIDAD_ON" else "ALERTA_PROXIMIDAD_OFF"
                                val desc = if (nuevoEstado) {
                                    "Activación manual | Distancia configurada: ${distanciaUmbral.toInt()} cm"
                                } else {
                                    "Alerta de proximidad apagada por $username"
                                }
                                enviarComandoRemoto(
                                    comando = comando,
                                    armada = sistemaArmado,
                                    alarmaActiva = nuevoEstado,
                                    tipoEvento = tipo,
                                    descripcion = desc
                                )
                            }
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))
                    HorizontalDivider()
                    Spacer(modifier = Modifier.height(12.dp))

                    // Acción 3: Comandos Remotos (ARMAR '1' / DESARMAR '0' / PÁNICO 'A')
                    Text(
                        text = "Estado del sistema: ${if (sistemaArmado) "ARMADO" else "DESARMADO"}",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                enviarComandoRemoto(
                                    comando = "1",
                                    armada = true,
                                    alarmaActiva = false,
                                    tipoEvento = "SISTEMA_ARMADO",
                                    descripcion = "Sistema ARMADO remotamente por $username"
                                )
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Armar")
                        }

                        OutlinedButton(
                            onClick = {
                                enviarComandoRemoto(
                                    comando = "0",
                                    armada = false,
                                    alarmaActiva = false,
                                    tipoEvento = "SISTEMA_DESARMADO",
                                    descripcion = "Sistema DESARMADO remotamente por $username"
                                )
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Desarmar")
                        }

                        Button(
                            onClick = {
                                enviarComandoRemoto(
                                    comando = "A",
                                    armada = true,
                                    alarmaActiva = true,
                                    tipoEvento = "ALERTA_PROXIMIDAD_ON",
                                    descripcion = "PÁNICO activado remotamente por $username"
                                )
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error
                            ),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Pánico")
                        }
                    }

                    if (esPuente && logsPuente.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(12.dp))
                        HorizontalDivider()
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "Tramas / Logs del Puente:",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold
                        )
                        logsPuente.forEach { log ->
                            Text(
                                text = "• $log",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        // 3. Panel Exclusivo de Administrador (RBAC - ISO 27400)
        if (esAdmin) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer
                    ),
                    elevation = CardDefaults.cardElevation(defaultElevation = 4.dp)
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "Administración Avanzada (Solo Admin)",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )

                        Spacer(modifier = Modifier.height(12.dp))

                        // 1. Verificar estado de conexión
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Conexión Cloud / IoT",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = "Estado: $estadoConexionCloud",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (estadoConexionCloud.startsWith("EN LÍNEA")) Color(0xFF2E7D32) else MaterialTheme.colorScheme.onSecondaryContainer
                                )
                            }
                            OutlinedButton(
                                onClick = {
                                    coroutineScope.launch {
                                        val inicio = System.currentTimeMillis()
                                        try {
                                            SupabaseClient.client
                                                .from("users")
                                                .select(columns = Columns.raw("id")) { limit(1) }
                                            val latencia = System.currentTimeMillis() - inicio
                                            estadoConexionCloud = "EN LÍNEA (${latencia} ms)"
                                            registrarEvento(
                                                uid = uidValido,
                                                tipo = "VERIFICACION_CONEXION",
                                                descripcion = "Conexión verificada por $username (${latencia} ms)"
                                            )
                                        } catch (e: Exception) {
                                            estadoConexionCloud = "SIN CONEXIÓN"
                                            Toast.makeText(context, "Fallo de conexión: ${e.message}", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                }
                            ) {
                                Text("Verificar Conexión")
                            }
                        }

                        Spacer(modifier = Modifier.height(12.dp))
                        HorizontalDivider()
                        Spacer(modifier = Modifier.height(12.dp))

                        // 2. Configurar el umbral de distancia
                        Text(
                            text = "Umbral de distancia sensor: ${distanciaUmbral.toInt()} cm",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium
                        )
                        Slider(
                            value = distanciaUmbral,
                            onValueChange = { distanciaUmbral = it },
                            valueRange = 10f..200f,
                            steps = 18
                        )
                        Button(
                            onClick = {
                                registrarEvento(
                                    uid = uidValido,
                                    tipo = "CONFIG_DISTANCIA",
                                    descripcion = "Umbral ajustado a ${distanciaUmbral.toInt()} cm por $username"
                                )
                                Toast.makeText(context, "Umbral guardado: ${distanciaUmbral.toInt()} cm", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Guardar Umbral de Distancia")
                        }

                        Spacer(modifier = Modifier.height(12.dp))
                        HorizontalDivider()
                        Spacer(modifier = Modifier.height(12.dp))

                        // 3 y 4. Crear usuario y Eliminar usuario (Borrado lógico)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = { mostrarDialogoUsuario = true },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Crear Usuario")
                            }

                            OutlinedButton(
                                onClick = {
                                    coroutineScope.launch {
                                        try {
                                            val todos = SupabaseClient.client
                                                .from("users")
                                                .select {
                                                    filter { eq("is_active", true) }
                                                }
                                                .decodeList<UserDto>()
                                            listaUsuariosActivos = todos.filter { it.id != userId }
                                            mostrarDialogoEliminar = true
                                        } catch (e: Exception) {
                                            Toast.makeText(context, "Error al cargar usuarios: ${e.message}", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                },
                                colors = ButtonDefaults.outlinedButtonColors(
                                    contentColor = MaterialTheme.colorScheme.error
                                ),
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Eliminar Usuario")
                            }
                        }
                    }
                }
            }
        }

        // 4. Encabezado del Historial (Diferenciado por rol)
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (esAdmin) "Auditoría Completa del Sistema" else "Historial de Activación de Alarma",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                TextButton(onClick = { cargarHistorial() }) {
                    Text("Actualizar")
                }
            }
            if (cargandoHistorial) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }

        // 5. Tarjetas de Eventos
        items(eventos) { evento ->
            val esAlerta = evento.event_type == "ALERTA_INTRUSION" || evento.event_type == "ALERTA_PROXIMIDAD_ON"
            val tituloEvento = if (esAdmin) {
                evento.event_type
            } else {
                if (evento.event_type == "ALERTA_INTRUSION") "ALARMA AUTOMÁTICA (SENSOR)" else "ALARMA ACTIVADA MANUALMENTE"
            }
            val autor = evento.users?.let { "${it.username} (${it.role.uppercase()})" } ?: "Sensor / Sistema Automático"

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = if (esAlerta) Color(0xFFFFEBEE) else MaterialTheme.colorScheme.surfaceVariant
                )
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        text = tituloEvento,
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.labelLarge,
                        color = if (esAlerta) Color(0xFFC62828) else MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Fecha y Hora: ${formatearFechaHora(evento.created_at)}",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = evento.description,
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        text = "Origen: $autor",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                }
            }
        }
    }
}

@Composable
fun CrearUsuarioDialog(
    onDismiss: () -> Unit,
    onConfirm: (String, String, String) -> Unit
) {
    var nuevoUsername by remember { mutableStateOf("") }
    var nuevaPassword by remember { mutableStateOf("") }
    var rolSeleccionado by remember { mutableStateOf("operador") }
    var verificando by remember { mutableStateOf(false) }

    val validacionPass = remember(nuevaPassword) {
        validarPasswordSegura(nuevaPassword)
    }

    val coroutineScope = rememberCoroutineScope()
    val context = LocalContext.current

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Registrar Nuevo Usuario (BCrypt)") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = nuevoUsername,
                    onValueChange = { nuevoUsername = it },
                    label = { Text("Nombre de usuario") },
                    singleLine = true,
                    enabled = !verificando
                )
                OutlinedTextField(
                    value = nuevaPassword,
                    onValueChange = { nuevaPassword = it },
                    label = { Text("Contraseña") },
                    singleLine = true,
                    enabled = !verificando,
                    visualTransformation = PasswordVisualTransformation()
                )
                if (nuevaPassword.isNotEmpty() && !validacionPass.isValid) {
                    Text(
                        text = "Falta: ${validacionPass.missingRequirements.joinToString(", ")}",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.labelSmall
                    )
                }
                Text("Rol asignado:", style = MaterialTheme.typography.labelMedium)
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(
                            selected = rolSeleccionado == "operador",
                            onClick = { rolSeleccionado = "operador" },
                            enabled = !verificando
                        )
                        Text("Operador")
                        Spacer(modifier = Modifier.width(16.dp))
                        RadioButton(
                            selected = rolSeleccionado == "admin",
                            onClick = { rolSeleccionado = "admin" },
                            enabled = !verificando
                        )
                        Text("Admin")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(
                            selected = rolSeleccionado == "puente",
                            onClick = { rolSeleccionado = "puente" },
                            enabled = !verificando
                        )
                        Text("Puente")
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val userLimpio = nuevoUsername.trim()
                    if (userLimpio.isNotEmpty() && validacionPass.isValid && !verificando) {
                        coroutineScope.launch {
                            verificando = true
                            try {
                                val existe = validarExistencia(table = "users", username = userLimpio)
                                if (existe) {
                                    Toast.makeText(
                                        context,
                                        "El usuario '$userLimpio' ya existe",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                } else {
                                    onConfirm(userLimpio, nuevaPassword, rolSeleccionado)
                                }
                            } catch (e: Exception) {
                                Toast.makeText(
                                    context,
                                    "Error al verificar usuario: ${e.message}",
                                    Toast.LENGTH_LONG
                                ).show()
                            } finally {
                                verificando = false
                            }
                        }
                    }
                },
                enabled = nuevoUsername.isNotBlank() && validacionPass.isValid && !verificando
            ) {
                Text(if (verificando) "Verificando..." else "Crear")
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !verificando
            ) {
                Text("Cancelar")
            }
        }
    )
}

@Composable
fun EliminarUsuarioDialog(
    usuarios: List<UserDto>,
    onDismiss: () -> Unit,
    onConfirmEliminar: (UserDto) -> Unit
) {
    var seleccionado by remember(usuarios) { mutableStateOf<UserDto?>(usuarios.firstOrNull()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Desactivar Usuario (Borrado Lógico)") },
        text = {
            if (usuarios.isEmpty()) {
                Text("No hay otros usuarios activos para desactivar.")
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    usuarios.forEach { user ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            RadioButton(
                                selected = seleccionado?.id == user.id,
                                onClick = { seleccionado = user }
                            )
                            Text("${user.username} (${user.role.uppercase()})")
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { seleccionado?.let { onConfirmEliminar(it) } },
                enabled = seleccionado != null
            ) {
                Text("Desactivar")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancelar")
            }
        }
    )
}