# Sistema de Alerta (IoT)

Aplicacion Android (Kotlin + Jetpack Compose + Supabase) que funciona como puente entre un Arduino con modulo Bluetooth HC-05 (sensor de proximidad / alarma) y la nube.

## Requisitos

- Android Studio (compileSdk 37, minSdk 24)
- Un proyecto de Supabase con las tablas `users`, `device_state` y `system_events`
- Arduino IDE con librerias `LiquidCrystal_I2C` (direccion 0x27) y `SoftwareSerial` (incluida), placa Arduino Uno/Nano
- Modulo HC-05 configurado a 9600 baud y emparejado con el telefono

## Configuracion (Android)

Las credenciales **no** estan en el codigo fuente. Se leen desde `local.properties` (ignorado por git) y se inyectan en la app mediante `BuildConfig`:

- `SUPABASE_URL`
- `SUPABASE_KEY`
- `BT_HMAC_KEY` (clave compartida para firmar las tramas Bluetooth)

1. Copia la plantilla:

   ```powershell
   Copy-Item local.properties.example local.properties
   ```

2. Completa los valores en `local.properties`:

   ```properties
   sdk.dir=/ruta/a/Android/Sdk
   SUPABASE_URL=https://tu-proyecto.supabase.co
   SUPABASE_KEY=tu_publishable_key
   BT_HMAC_KEY=cambia_esta_clave_hmac_compartida
   ```

   En Windows la ruta del SDK suele verse como `sdk.dir=C\:\\Users\\tu_usuario\\AppData\\Local\\Android\\Sdk`. Si abres el proyecto con Android Studio, la linea `sdk.dir` puede generarse automaticamente.

3. Sincroniza Gradle y ejecuta. Si falta una credencial, la app lanza un error indicando cual falta.

## Configuracion (Arduino)

1. Copia `arduino/sistema_seguridad/secreto.h.example` a `arduino/sistema_seguridad/secreto.h` (ignorado por git).
2. Coloca en `secreto.h` exactamente la misma clave que `BT_HMAC_KEY`.
3. Abre `arduino/sistema_seguridad/sistema_seguridad.ino` en Arduino IDE y carga el sketch.

> Nunca subas `local.properties` ni `secreto.h` reales al repositorio.

## Protocolo Bluetooth seguro

El enlace RFCOMM con el HC-05 es transparente y no ofrece cifrado; por eso la seguridad se aplica en la capa de aplicacion. Cada trama es texto delimitado por linea con:

- **Autenticacion e integridad**: HMAC-SHA256 con clave compartida, truncado a 16 caracteres hex (64 bits) para caber en el buffer de 64 bytes de `SoftwareSerial`, comparado en tiempo constante.
- **Anti-replay / orden**: numero de secuencia creciente en cada trama; la app descarta eventos con `seq` ya procesado (persistido en `SharedPreferences`) y el Arduino descarta comandos con `seq` repetido.
- **Confirmacion (ACK)**: la app confirma cada evento (`K,<seqAck>,<hmac>`); el Arduino solo lo elimina de su buffer EEPROM al recibir el ACK.

Formato:

| Direccion | Trama | Significado |
|---|---|---|
| Arduino -> App | `I,<seq>,<cm>,<hmac>` | Evento de intrusion |
| Arduino -> App | `S,<seq>,<ESTADO>,<hmac>` | Estado `ARMADO` / `DESARMADO` / `PANICO` |
| App -> Arduino | `C,<seq>,<1\|0\|A>,<hmac>` | Comando: armar, desarmar, panico |
| App -> Arduino | `K,<seqAck>,<hmac>` | ACK del evento recibido |

Toda trama con firma invalida, formato incorrecto o secuencia rechazada se ignora (se registra "Trama rechazada" en el puente). El codigo Android esta en `data/bluetooth/SecureFrame.kt` y el del Arduino en `sistema_seguridad.ino` (SHA-256 + HMAC propios, sin librerias externas).

## Almacenamiento temporal (fail-safe)

- **Android**: `PendingEventsStore` guarda en `filesDir/eventos_pendientes_supabase.json` los eventos que no se pudieron subir a Supabase. Escritura atomica (`.tmp` + rename) y **cifrado AES-GCM** con clave del Android Keystore (no queda texto plano). Se sincroniza al iniciar, al recuperar red, en cada evento nuevo, periodicamente y con el boton manual.
- **Arduino**: los eventos de intrusion se guardan en **EEPROM** (buffer circular de 8 eventos) hasta recibir ACK de la app. Si no hay enlace Bluetooth, se reenvian periodicamente y se conservan aunque se reinicie el Arduino (incluido el contador de secuencia). La alarma sigue operando de forma autonoma.

## Reconexion automatica

- `BridgeController` reintenta el socket Bluetooth cada 4 s, informando el estado `CONECTADO / RECONECTANDO / DESCONECTADO`, y al reconectar reenvia el ultimo comando de `device_state`.
- El canal Realtime de comandos y el de la UI se re-suscriben automaticamente cada 5 s si se caen.
- La UI de cualquier rol se recupera sola al volver la red (no requiere relogin).

## Ahorro energetico

**Arduino (`sistema_seguridad.ino`)**

- Lectura del sensor por cadencia de 150 ms (antes 100 ms) con `millis()`; sin `delay()` largos.
- Reporte de estado cada 5 s (antes 2 s), reduciendo transmisiones Bluetooth.
- Luz de fondo del LCD apagada tras 20 s sin actividad; se enciende ante comandos o intrusions.
- Buzzer y LED solo activos durante alarma; hist eresis evita disparos repetidos.
- Reintento de eventos EEPROM cada 2,5 s (no envio continuo).
- Estimacion orientativa: apagar el backlight del LCD ahorra ~15-20 mA; bajar el envio de estado y la cadencia del sensor reduce el ciclo de trabajo del microcontrolador y las transmisiones del modulo HC-05 (que es el mayor consumidor, ~30-40 mA en transmision).

**Android**

- Sin polling continuo: comandos por Realtime y sincronizacion solo cuando hay pendientes.
- Reconexion Bluetooth cada 4 s e intentos Realtime cada 5 s (no bucles cerrados).
- La cola local solo se toca ante eventos o sincronizaciones.

## Compatibilidad Android

- `minSdk 24`, `targetSdk 37`.
- Bluetooth clasico: `BLUETOOTH` y `BLUETOOTH_ADMIN` con `maxSdkVersion="30"`; `BLUETOOTH_CONNECT` en Android 12+.
- Chequeos `Build.VERSION.SDK_INT` para permisos y APIs; sin `BLUETOOTH_SCAN` ni ubicacion (no se escanea, solo dispositivos emparejados).
- Cifrado AES-GCM disponible desde API 23; Keystore disponible en todas las versiones soportadas.

## Controles de seguridad (mapeo ISO/IEC 27001-27002)

| Control | Implementacion |
|---|---|
| Control de acceso / minimo privilegio | Roles `operador`, `admin`, `puente`; solo `puente` vincula Bluetooth y ve logs; permisos Android minimos. |
| Autenticacion de usuarios | Login con BCrypt y bloqueo tras 3 intentos fallidos (`LoginActivity`, `PasswordHelper`). |
| Proteccion de credenciales | Credenciales fuera del codigo (`local.properties` + `BuildConfig`); `local.properties` y `secreto.h` ignorados por git. |
| Cifrado en transito | Supabase por HTTPS; payload Bluetooth autenticado con HMAC-SHA256 y clave compartida. |
| Integridad y anti-replay | HMAC-SHA256 por trama + numero de secuencia en ambos sentidos + ACK. |
| Proteccion de datos en reposo | `allowBackup="false"`; cola offline cifrada con AES-GCM/Android Keystore. |
| Trazabilidad | Eventos en `system_events` (quien, que, cuando) y logs del puente. |
| Disponibilidad / continuidad | Cola offline con reintentos, reconexion automatica BT y Realtime, buffer EEPROM y Arduino autonomo ARMADO. |
| Respaldo / recuperacion | JSON corrupto se respalda y se reinicia la cola; eventos EEPROM persistentes. |

## Estructura relevante

- `app/src/main/java/cl/inacap/sistema_alerta/data/bluetooth/SecureFrame.kt`: tramas HMAC-SHA256 + secuencia.
- `app/src/main/java/cl/inacap/sistema_alerta/data/local/PendingEventsStore.kt`: cola local cifrada AES-GCM + ultimo `seq`.
- `app/src/main/java/cl/inacap/sistema_alerta/service/BridgeController.kt`: puente Bluetooth -> Supabase, ACK, reconexion y reintentos.
- `app/src/main/java/cl/inacap/sistema_alerta/data/bluetooth/BluetoothManager.kt`: conexion SPP con HC-05.
- `app/src/main/java/cl/inacap/sistema_alerta/data/remote/SupabaseClient.kt`: cliente Supabase usando `BuildConfig`.
- `arduino/sistema_seguridad/sistema_seguridad.ino`: sketch Arduino con HMAC, EEPROM, autonomia y ahorro energetico.
- `arduino/sistema_seguridad/secreto.h.example`: plantilla de clave HMAC para Arduino.
