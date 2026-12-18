# Sistema de Alerta (IoT)

Aplicacion Android (Kotlin + Jetpack Compose + Supabase) que funciona como puente entre un Arduino con modulo Bluetooth HC-05 (sensor de proximidad / alarma) y la nube.

## Requisitos

- Android Studio (SDK compilado con API 37, minSdk 24)
- Un proyecto de Supabase con las tablas `users`, `device_state` y `system_events`

## Configuracion de credenciales (importante)

Las credenciales de Supabase **no** estan en el codigo fuente. Se leen desde `local.properties`, que esta ignorado por git, y se inyectan en la app mediante `BuildConfig` (`SUPABASE_URL` y `SUPABASE_KEY`).

1. Copia la plantilla en la raiz del proyecto:

   ```powershell
   Copy-Item local.properties.example local.properties
   ```

   (En macOS/Linux: `cp local.properties.example local.properties`)

2. Edita `local.properties` y completa:

   ```properties
   sdk.dir=/ruta/a/Android/Sdk
   SUPABASE_URL=https://tu-proyecto.supabase.co
   SUPABASE_KEY=tu_publishable_key
   ```

   - En Windows la ruta del SDK suele verse como:
     `sdk.dir=C\:\\Users\\tu_usuario\\AppData\\Local\\Android\\Sdk`
   - Si abres el proyecto con Android Studio, la linea `sdk.dir` puede generarse automaticamente; solo agrega `SUPABASE_URL` y `SUPABASE_KEY`.
   - Las credenciales reales se entregan por un canal aparte, no se versionan en el repositorio.

3. Sincroniza Gradle y ejecuta la app. Si falta alguna credencial, la app mostrara un error indicando cual falta.

> Nunca subas tu `local.properties` real ni una `service_role` key al repositorio.

## Estructura relevante

- `app/src/main/java/cl/inacap/sistema_alerta/data/local/PendingEventsStore.kt`: cola local atomica de eventos pendientes de Supabase (fail-safe offline).
- `app/src/main/java/cl/inacap/sistema_alerta/service/BridgeController.kt`: puente Bluetooth -> Supabase con reconexion automatica, reenvio de estado y reintentos Realtime.
- `app/src/main/java/cl/inacap/sistema_alerta/data/bluetooth/BluetoothManager.kt`: conexion SPP con HC-05.
- `app/src/main/java/cl/inacap/sistema_alerta/data/remote/SupabaseClient.kt`: cliente Supabase usando `BuildConfig`.
- `arduino/sistema_seguridad/sistema_seguridad.ino`: sketch Arduino con autonomia local (ARMADO al inicio, LCD I2C 0x27, LED pin 13 activo en LOW, buzzer pin 8, HC-05 en pines 10/11 a 9600 baud, sensor TRIG pin 2 / SIG pin 3).

## Roles

- `operador`: control operativo (Armar / Desarmar / Panico e historial).
- `admin`: control operativo + administracion de usuarios y auditoria.
- `puente`: unico rol que puede vincular el dispositivo Bluetooth y ver los logs del puente.
