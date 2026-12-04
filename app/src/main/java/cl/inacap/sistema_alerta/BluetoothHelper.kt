package cl.inacap.sistema_alerta

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

sealed class BluetoothCheckResult {
    data class Vinculado(
        val device: BluetoothDevice,
        val detalle: String
    ) : BluetoothCheckResult()

    data class Error(val mensaje: String) : BluetoothCheckResult()
}

fun validarYConectarBluetooth(
    context: Context,
    nombreEsperado: String
): BluetoothCheckResult {
    val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    val adapter: BluetoothAdapter? = bluetoothManager?.adapter

    if (adapter == null) {
        return BluetoothCheckResult.Error("Este dispositivo no soporta Bluetooth")
    }

    if (!adapter.isEnabled) {
        return BluetoothCheckResult.Error("Activa el Bluetooth del teléfono antes de vincular")
    }

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val tienePermisoConnect = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.BLUETOOTH_CONNECT
        ) == PackageManager.PERMISSION_GRANTED

        if (!tienePermisoConnect) {
            return BluetoothCheckResult.Error("Falta el permiso de Dispositivos cercanos (Bluetooth)")
        }
    }

    val emparejados: Set<BluetoothDevice> = try {
        adapter.bondedDevices ?: emptySet()
    } catch (_: SecurityException) {
        return BluetoothCheckResult.Error("Permiso Bluetooth denegado por el sistema")
    }

    @Suppress("MissingPermission")
    val dispositivoObjetivo = emparejados.firstOrNull {
        it.name.equals(nombreEsperado, ignoreCase = true) ||
                it.name?.contains("HC-05", ignoreCase = true) == true
    }

    if (dispositivoObjetivo == null) {
        return BluetoothCheckResult.Error(
            "Bluetooth activo, pero '$nombreEsperado' no está emparejado en Ajustes"
        )
    }

    val tienePermisoScan = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_SCAN
            ) == PackageManager.PERMISSION_GRANTED

    if (tienePermisoScan) {
        try {
            if (adapter.isDiscovering) {
                @Suppress("MissingPermission")
                adapter.cancelDiscovery()
            }
        } catch (_: SecurityException) {
            // No bloquear la conexión RFCOMM si el sistema rechaza cancelDiscovery
        }
    }

    @Suppress("MissingPermission")
    val nombreReal = dispositivoObjetivo.name ?: nombreEsperado

    return BluetoothCheckResult.Vinculado(
        device = dispositivoObjetivo,
        detalle = "Listo con $nombreReal (${dispositivoObjetivo.address})"
    )
}