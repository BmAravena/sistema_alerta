package cl.inacap.sistema_alerta.data.bluetooth

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.util.UUID

class BluetoothManager(
    private val context: Context,
    private val bluetoothAdapter: BluetoothAdapter?
) {

    private var socket: BluetoothSocket? = null
    private var outputStream: OutputStream? = null
    private var reader: BufferedReader? = null

    // UUID estándar para Serial Port Profile (SPP) en módulos HC-05 / HC-06
    private val sppUuid: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

    @SuppressLint("MissingPermission")
    suspend fun conectar(device: BluetoothDevice): Boolean = withContext(Dispatchers.IO) {
        cerrar()
        return@withContext try {
            val tienePermisoScan = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                    ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) ==
                    PackageManager.PERMISSION_GRANTED

            if (tienePermisoScan) {
                try {
                    if (bluetoothAdapter?.isDiscovering == true) {
                        bluetoothAdapter.cancelDiscovery()
                    }
                } catch (_: SecurityException) {
                    // No bloquear la conexión RFCOMM si cancelDiscovery es rechazado
                }
            }

            val nuevoSocket = device.createRfcommSocketToServiceRecord(sppUuid)
            nuevoSocket.connect()
            socket = nuevoSocket
            outputStream = nuevoSocket.outputStream
            reader = BufferedReader(InputStreamReader(nuevoSocket.inputStream))
            true
        } catch (e: Exception) {
            e.printStackTrace()
            cerrar()
            false
        }
    }

    suspend fun enviarComando(comando: String): Boolean = withContext(Dispatchers.IO) {
        val limpio = comando.trim()
        if (limpio.isEmpty()) return@withContext false
        try {
            val salida = outputStream ?: return@withContext false
            // Las tramas se delimitan por linea para el parser del Arduino.
            salida.write((limpio + "\n").toByteArray(Charsets.UTF_8))
            salida.flush()
            true
        } catch (e: Exception) {
            e.printStackTrace()
            // Si falla el envio el socket quedo inservible: se cierra para
            // que el puente detecte la caida y vuelva a conectar.
            cerrar()
            false
        }
    }

    suspend fun leerLinea(): String? = withContext(Dispatchers.IO) {
        try {
            reader?.readLine()?.trim()
        } catch (e: Exception) {
            e.printStackTrace()
            // Un fallo de lectura implica socket muerto; se cierra para forzar reconexion.
            cerrar()
            throw e
        }
    }

    fun estaConectado(): Boolean = socket?.isConnected == true

    fun cerrar() {
        try {
            reader?.close()
        } catch (_: Exception) {
        }
        try {
            outputStream?.close()
        } catch (_: Exception) {
        }
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        reader = null
        outputStream = null
        socket = null
    }
}