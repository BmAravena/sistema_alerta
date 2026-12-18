// =====================================================================
//  SISTEMA SEGURIDAD - Arduino + HC-05 + HC-SR04 + LCD I2C + buzzer/LED
//
//  Mejoras de seguridad / integridad / continuidad:
//   - Tramas firmadas con HMAC-SHA256 (64 bits truncados) + numero de
//     secuencia (anti-replay) en ambos sentidos.
//   - ACK de eventos desde Android: si no llega, el evento se guarda en
//     EEPROM y se reenvia automaticamente hasta confirmarse.
//   - Autonomia local: arranca ARMADO y opera sin Bluetooth.
//   - Ahorro energetico: lectura de sensor por cadencia, reporte de estado
//     cada 5 s, apagado de luz de fondo del LCD tras inactividad y sin
//     delays largos.
//
//  Cableado:
//    HC-05 TX  -> Arduino pin 10 (RX SoftwareSerial)
//    HC-05 RX  -> Arduino pin 11 (TX SoftwareSerial, via divisor 5V->3.3V)
//    HC-SR04 TRIG -> pin 2
//    HC-SR04 SIG/ECHO -> pin 3
//    Buzzer    -> pin 8
//    LED       -> pin 13 (activo en LOW)
//    LCD I2C   -> SDA A4 / SCL A5 (direccion 0x27)
//
//  Protocolo (texto, una trama por linea):
//    Arduino -> App : I,<seq>,<cm>,<hmac>      evento de intrusion
//                     S,<seq>,<ESTADO>,<hmac>  estado
//    App -> Arduino : C,<seq>,<1|0|A>,<hmac>   comando
//                     K,<seqAck>,<hmac>        ACK de evento
// =====================================================================

#include <Wire.h>
#include <LiquidCrystal_I2C.h>
#define _SS_MAX_RX_BUFF 128   // margen para tramas firmadas con HMAC
#include <SoftwareSerial.h>
#include <EEPROM.h>
#include <avr/pgmspace.h>
#include "secreto.h"

// ------------------------- HC-05 -------------------------
static const uint8_t PIN_BT_RX = 10;   // Arduino RX  <- HC-05 TX
static const uint8_t PIN_BT_TX = 11;   // Arduino TX  -> HC-05 RX
SoftwareSerial bluetooth(PIN_BT_RX, PIN_BT_TX);

// --------------------- Sensores / salidas ---------------------
static const uint8_t PIN_TRIG   = 2;    // Trigger HC-SR04
static const uint8_t PIN_SIG    = 3;    // Echo / SIG HC-SR04
static const uint8_t PIN_LED    = 13;   // LED, activo en LOW
static const uint8_t PIN_BUZZER = 8;

LiquidCrystal_I2C lcd(0x27, 16, 2);

// ------------------------ Configuracion ------------------------
static const int UMBRAL_CM     = 50;
static const int HISTERESIS_CM = 5;
static const unsigned long CADENCIA_SENSOR_MS   = 150;   // ahorro: antes 100 ms
static const unsigned long CADENCIA_ESTADO_MS   = 5000;  // ahorro: antes 2 s
static const unsigned long REINTENTO_EVENTO_MS  = 2500;  // reenvio hasta ACK
static const unsigned long LCD_TIMEOUT_MS       = 20000; // apaga backlight
static const int BUZZER_HZ = 2000;

// ------------------------ Seguridad ------------------------
static const uint8_t HMAC_BYTES = 8;   // 64 bits -> 16 hex (cabe en buffer)
static const uint8_t MAX_LINEA = 60;

// ------------------------ EEPROM ------------------------
static const int EEPROM_MAGIC_ADDR  = 0;
static const uint8_t EEPROM_MAGIC   = 0xA5;
static const int EEPROM_COUNT_ADDR  = 1;
static const int EEPROM_EVENTS_ADDR = 2;   // 8 eventos * 4 bytes = 32 bytes
static const int EEPROM_SEQ_ADDR    = 34;  // uint16 seqEvento
static const uint8_t MAX_PENDIENTES = 8;

struct EventoPendiente {
  uint16_t seq;
  uint16_t dist;
};

EventoPendiente pendientes[MAX_PENDIENTES];
uint8_t numPendientes = 0;
uint16_t seqEvento = 0;
uint16_t seqEstado = 0;
uint16_t lastCmdSeq = 0;

enum EstadoSistema { ARMADO, DESARMADO, PANICO };

EstadoSistema estado = ARMADO;   // autonomia local desde el arranque
bool alarmaActiva = false;
int  ultimaDistancia = -1;

unsigned long ultimaLecturaMs = 0;
unsigned long ultimoEstadoMs  = 0;
unsigned long ultimoReenvioPendienteMs = 0;
unsigned long ultimaActividadLcdMs = 0;

bool salidaAplicada = false;
bool salidaAlarmaPrevia = false;
bool backlightEncendida = true;

// Buffer de linea para tramas entrantes
char lineaBT[MAX_LINEA + 1];
uint8_t lineaBTlen = 0;

// =================== SHA-256 (implementacion compacta) ===================
struct Sha256Ctx {
  uint32_t state[8];
  uint32_t bitlen;
  uint8_t data[64];
  uint32_t datalen;
};

static const uint32_t SHA256_K[64] PROGMEM = {
  0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,
  0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,
  0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,
  0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,
  0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,
  0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
  0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,
  0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2
};

static inline uint32_t rotr(uint32_t x, uint8_t n) {
  return (x >> n) | (x << (32 - n));
}

void sha256Transform(Sha256Ctx *ctx, const uint8_t data[]) {
  uint32_t m[64];
  for (uint8_t i = 0, j = 0; i < 16; i++, j += 4) {
    m[i] = ((uint32_t)data[j] << 24) | ((uint32_t)data[j + 1] << 16) |
           ((uint32_t)data[j + 2] << 8) | (uint32_t)data[j + 3];
  }
  for (uint8_t i = 16; i < 64; i++) {
    uint32_t s0 = rotr(m[i - 15], 7) ^ rotr(m[i - 15], 18) ^ (m[i - 15] >> 3);
    uint32_t s1 = rotr(m[i - 2], 17) ^ rotr(m[i - 2], 19) ^ (m[i - 2] >> 10);
    m[i] = m[i - 16] + s0 + m[i - 7] + s1;
  }

  uint32_t a = ctx->state[0], b = ctx->state[1], c = ctx->state[2], d = ctx->state[3];
  uint32_t e = ctx->state[4], f = ctx->state[5], g = ctx->state[6], h = ctx->state[7];

  for (uint8_t i = 0; i < 64; i++) {
    uint32_t S1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
    uint32_t ch = (e & f) ^ (~e & g);
    uint32_t t1 = h + S1 + ch + pgm_read_dword(&SHA256_K[i]) + m[i];
    uint32_t S0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
    uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
    uint32_t t2 = S0 + maj;
    h = g; g = f; f = e; e = d + t1;
    d = c; c = b; b = a; a = t1 + t2;
  }

  ctx->state[0] += a; ctx->state[1] += b; ctx->state[2] += c; ctx->state[3] += d;
  ctx->state[4] += e; ctx->state[5] += f; ctx->state[6] += g; ctx->state[7] += h;
}

void sha256Init(Sha256Ctx *ctx) {
  ctx->datalen = 0;
  ctx->bitlen = 0;
  ctx->state[0] = 0x6a09e667; ctx->state[1] = 0xbb67ae85;
  ctx->state[2] = 0x3c6ef372; ctx->state[3] = 0xa54ff53a;
  ctx->state[4] = 0x510e527f; ctx->state[5] = 0x9b05688c;
  ctx->state[6] = 0x1f83d9ab; ctx->state[7] = 0x5be0cd19;
}

void sha256Update(Sha256Ctx *ctx, const uint8_t data[], size_t len) {
  for (size_t i = 0; i < len; i++) {
    ctx->data[ctx->datalen++] = data[i];
    if (ctx->datalen == 64) {
      sha256Transform(ctx, ctx->data);
      ctx->bitlen += 512;
      ctx->datalen = 0;
    }
  }
}

void sha256Final(Sha256Ctx *ctx, uint8_t hash[]) {
  uint32_t i = ctx->datalen;
  if (ctx->datalen < 56) {
    ctx->data[i++] = 0x80;
    while (i < 56) ctx->data[i++] = 0x00;
  } else {
    ctx->data[i++] = 0x80;
    while (i < 64) ctx->data[i++] = 0x00;
    sha256Transform(ctx, ctx->data);
    memset(ctx->data, 0, 56);
  }
  ctx->bitlen += ctx->datalen * 8;
  ctx->data[63] = ctx->bitlen;
  ctx->data[62] = ctx->bitlen >> 8;
  ctx->data[61] = ctx->bitlen >> 16;
  ctx->data[60] = ctx->bitlen >> 24;
  ctx->data[59] = 0;
  ctx->data[58] = 0;
  ctx->data[57] = 0;
  ctx->data[56] = 0;
  sha256Transform(ctx, ctx->data);

  for (i = 0; i < 4; i++) {
    hash[i]      = (ctx->state[0] >> (24 - i * 8)) & 0xFF;
    hash[i + 4]  = (ctx->state[1] >> (24 - i * 8)) & 0xFF;
    hash[i + 8]  = (ctx->state[2] >> (24 - i * 8)) & 0xFF;
    hash[i + 12] = (ctx->state[3] >> (24 - i * 8)) & 0xFF;
    hash[i + 16] = (ctx->state[4] >> (24 - i * 8)) & 0xFF;
    hash[i + 20] = (ctx->state[5] >> (24 - i * 8)) & 0xFF;
    hash[i + 24] = (ctx->state[6] >> (24 - i * 8)) & 0xFF;
    hash[i + 28] = (ctx->state[7] >> (24 - i * 8)) & 0xFF;
  }
}

void hmacSha256(const char *mensaje, uint8_t *salida) {
  uint8_t keyBlock[64];
  memset(keyBlock, 0, sizeof(keyBlock));
  size_t keyLen = strlen(BT_HMAC_KEY);
  if (keyLen > 64) {
    Sha256Ctx kctx;
    sha256Init(&kctx);
    sha256Update(&kctx, (const uint8_t *)BT_HMAC_KEY, keyLen);
    sha256Final(&kctx, keyBlock);
  } else {
    memcpy(keyBlock, BT_HMAC_KEY, keyLen);
  }

  uint8_t inner[32];
  uint8_t buffer[64];
  Sha256Ctx ctx;

  for (uint8_t i = 0; i < 64; i++) buffer[i] = keyBlock[i] ^ 0x36;
  sha256Init(&ctx);
  sha256Update(&ctx, buffer, 64);
  sha256Update(&ctx, (const uint8_t *)mensaje, strlen(mensaje));
  sha256Final(&ctx, inner);

  for (uint8_t i = 0; i < 64; i++) buffer[i] = keyBlock[i] ^ 0x5C;
  sha256Init(&ctx);
  sha256Update(&ctx, buffer, 64);
  sha256Update(&ctx, inner, 32);
  sha256Final(&ctx, salida);
}

void hmacHex(const char *mensaje, char *salida) {
  uint8_t digest[32];
  hmacSha256(mensaje, digest);
  const char *hex = "0123456789abcdef";
  for (uint8_t i = 0; i < HMAC_BYTES; i++) {
    salida[i * 2] = hex[digest[i] >> 4];
    salida[i * 2 + 1] = hex[digest[i] & 0x0F];
  }
  salida[HMAC_BYTES * 2] = '\0';
}

bool comparacionSegura(const char *a, const char *b, size_t len) {
  uint8_t diff = 0;
  for (size_t i = 0; i < len; i++) {
    char ca = a[i];
    if (ca >= 'A' && ca <= 'F') ca += ('a' - 'A');
    diff |= (uint8_t)(ca ^ b[i]);
  }
  return diff == 0;
}

void enviarTramaFirmada(const char *payload) {
  char firma[HMAC_BYTES * 2 + 1];
  hmacHex(payload, firma);
  bluetooth.print(payload);
  bluetooth.print(',');
  bluetooth.println(firma);
}

// ------------------------ EEPROM helpers ------------------------
void cargarEstadoEeprom() {
  if (EEPROM.read(EEPROM_MAGIC_ADDR) != EEPROM_MAGIC) {
    EEPROM.update(EEPROM_MAGIC_ADDR, EEPROM_MAGIC);
    EEPROM.update(EEPROM_COUNT_ADDR, 0);
    uint16_t seq = 0;
    EEPROM.put(EEPROM_SEQ_ADDR, seq);
    numPendientes = 0;
    seqEvento = 0;
    return;
  }
  numPendientes = EEPROM.read(EEPROM_COUNT_ADDR);
  if (numPendientes > MAX_PENDIENTES) numPendientes = 0;
  for (uint8_t i = 0; i < numPendientes; i++) {
    EEPROM.get(EEPROM_EVENTS_ADDR + i * sizeof(EventoPendiente), pendientes[i]);
  }
  EEPROM.get(EEPROM_SEQ_ADDR, seqEvento);
}

void guardarPendientes() {
  EEPROM.update(EEPROM_COUNT_ADDR, numPendientes);
  for (uint8_t i = 0; i < numPendientes; i++) {
    EEPROM.put(EEPROM_EVENTS_ADDR + i * sizeof(EventoPendiente), pendientes[i]);
  }
}

void agregarPendiente(uint16_t seq, uint16_t dist) {
  if (numPendientes >= MAX_PENDIENTES) {
    for (uint8_t i = 1; i < numPendientes; i++) pendientes[i - 1] = pendientes[i];
    numPendientes--;
  }
  pendientes[numPendientes].seq = seq;
  pendientes[numPendientes].dist = dist;
  numPendientes++;
  guardarPendientes();
}

void confirmarEventos(uint16_t seqAck) {
  uint8_t nuevo = 0;
  for (uint8_t i = 0; i < numPendientes; i++) {
    if (pendientes[i].seq > seqAck) {
      if (nuevo != i) pendientes[nuevo] = pendientes[i];
      nuevo++;
    }
  }
  if (nuevo != numPendientes) {
    numPendientes = nuevo;
    guardarPendientes();
  }
}

// ------------------------ Prototipos -----------------------
void leerBluetooth();
void procesarLineaBT(char *linea);
void evaluarAlarma(int distancia);
void reportarIntrusion(int distancia);
void reenviarPendientes();
void actualizarSalidas();
void enviarEstado();
int  medirDistanciaCm();
void dibujarLCD();
void despertarLcd();

void setup() {
  pinMode(PIN_TRIG, OUTPUT);
  pinMode(PIN_SIG, INPUT);
  pinMode(PIN_LED, OUTPUT);
  pinMode(PIN_BUZZER, OUTPUT);

  digitalWrite(PIN_LED, HIGH);        // LOW = encendido, HIGH = apagado
  digitalWrite(PIN_BUZZER, LOW);
  digitalWrite(PIN_TRIG, LOW);

  bluetooth.begin(9600);              // HC-05 configurado a 9600 baud
  Serial.begin(9600);

  cargarEstadoEeprom();

  lcd.init();
  lcd.backlight();
  backlightEncendida = true;
  dibujarLCD();

  ultimaLecturaMs = millis();
  ultimoEstadoMs  = millis();
  ultimaActividadLcdMs = millis();

  enviarEstado();                     // estado inicial si ya hay enlace
}

void loop() {
  // 1) Tramas entrantes del telefono (comandos C y ACK K).
  leerBluetooth();

  // 2) Lectura del sensor por cadencia (ahorro energetico).
  if (millis() - ultimaLecturaMs >= CADENCIA_SENSOR_MS) {
    ultimaLecturaMs = millis();
    int distancia = medirDistanciaCm();
    if (distancia > 0) {
      ultimaDistancia = distancia;
      evaluarAlarma(distancia);
    }
  }

  // 3) Actuadores y reenvio de eventos no confirmados (EEPROM).
  actualizarSalidas();
  reenviarPendientes();

  // 4) Reporte periodico de estado (mas espaciado para ahorrar energia).
  if (millis() - ultimoEstadoMs >= CADENCIA_ESTADO_MS) {
    ultimoEstadoMs = millis();
    enviarEstado();
    if (backlightEncendida) dibujarLCD();
  }

  // 5) Apagar luz de fondo del LCD tras inactividad.
  if (backlightEncendida && (millis() - ultimaActividadLcdMs >= LCD_TIMEOUT_MS)) {
    lcd.noBacklight();
    backlightEncendida = false;
  }

  delay(2);  // corto: SoftwareSerial alcanza a recibir sin perder bytes
}

void leerBluetooth() {
  while (bluetooth.available() > 0) {
    char c = (char)bluetooth.read();
    if (c == '\r') continue;
    if (c == '\n') {
      if (lineaBTlen > 0) {
        lineaBT[lineaBTlen] = '\0';
        procesarLineaBT(lineaBT);
        lineaBTlen = 0;
      }
      continue;
    }
    if (lineaBTlen < MAX_LINEA) {
      lineaBT[lineaBTlen++] = c;
    } else {
      // Trama demasiado larga: se descarta hasta el siguiente salto de linea.
      lineaBTlen = 0;
    }
  }
}

void procesarLineaBT(char *linea) {
  char *separador = strrchr(linea, ',');
  if (separador == NULL || separador == linea) return;
  *separador = '\0';
  const char *firmaRecibida = separador + 1;
  if (strlen(firmaRecibida) != HMAC_BYTES * 2) return;

  char firmaEsperada[HMAC_BYTES * 2 + 1];
  hmacHex(linea, firmaEsperada);
  if (!comparacionSegura(firmaRecibida, firmaEsperada, HMAC_BYTES * 2)) return;

  char *tipo = strtok(linea, ",");
  if (tipo == NULL) return;

  if (strcmp(tipo, "C") == 0) {
    char *seqStr = strtok(NULL, ",");
    char *cmd = strtok(NULL, ",");
    if (seqStr == NULL || cmd == NULL) return;
    uint16_t seq = (uint16_t)strtoul(seqStr, NULL, 10);
    if (seq == 0) return;
    if (!(seq > lastCmdSeq || seq == 1)) return;  // anti-replay
    lastCmdSeq = seq;

    if (strcmp(cmd, "1") == 0) {
      estado = ARMADO;
      alarmaActiva = false;
    } else if (strcmp(cmd, "0") == 0) {
      estado = DESARMADO;
      alarmaActiva = false;
    } else if (strcmp(cmd, "A") == 0 || strcmp(cmd, "a") == 0) {
      estado = PANICO;
      alarmaActiva = true;
    } else {
      return;
    }

    despertarLcd();
    actualizarSalidas();
    enviarEstado();
    dibujarLCD();
  } else if (strcmp(tipo, "K") == 0) {
    char *seqStr = strtok(NULL, ",");
    if (seqStr == NULL) return;
    uint16_t seqAck = (uint16_t)strtoul(seqStr, NULL, 10);
    confirmarEventos(seqAck);
  }
}

void evaluarAlarma(int distancia) {
  if (estado == PANICO) {
    alarmaActiva = true;
    return;
  }

  if (estado == ARMADO) {
    if (distancia <= UMBRAL_CM) {
      if (!alarmaActiva) {
        alarmaActiva = true;
        despertarLcd();
        reportarIntrusion(distancia);   // solo en el flanco de activacion
      }
    } else if (distancia > UMBRAL_CM + HISTERESIS_CM) {
      alarmaActiva = false;
    }
  } else {
    alarmaActiva = false;
  }
}

void reportarIntrusion(int distancia) {
  seqEvento++;
  if (seqEvento == 0) seqEvento = 1;
  EEPROM.put(EEPROM_SEQ_ADDR, seqEvento);

  agregarPendiente(seqEvento, (uint16_t)distancia);

  char payload[24];
  snprintf(payload, sizeof(payload), "I,%u,%u", (unsigned)seqEvento, (unsigned)distancia);
  enviarTramaFirmada(payload);
  ultimoReenvioPendienteMs = millis();
}

void reenviarPendientes() {
  if (numPendientes == 0) return;
  if (millis() - ultimoReenvioPendienteMs < REINTENTO_EVENTO_MS) return;
  ultimoReenvioPendienteMs = millis();

  char payload[24];
  snprintf(payload, sizeof(payload), "I,%u,%u", (unsigned)pendientes[0].seq, (unsigned)pendientes[0].dist);
  enviarTramaFirmada(payload);
}

void actualizarSalidas() {
  if (salidaAplicada && salidaAlarmaPrevia == alarmaActiva) return;

  if (alarmaActiva) {
    digitalWrite(PIN_LED, LOW);
    tone(PIN_BUZZER, BUZZER_HZ);
  } else {
    digitalWrite(PIN_LED, HIGH);
    noTone(PIN_BUZZER);
  }

  salidaAplicada = true;
  salidaAlarmaPrevia = alarmaActiva;
}

void enviarEstado() {
  seqEstado++;
  if (seqEstado == 0) seqEstado = 1;
  const char *nombre = (estado == PANICO) ? "PANICO" : (estado == ARMADO ? "ARMADO" : "DESARMADO");
  char payload[32];
  snprintf(payload, sizeof(payload), "S,%u,%s", (unsigned)seqEstado, nombre);
  enviarTramaFirmada(payload);
}

int medirDistanciaCm() {
  digitalWrite(PIN_TRIG, LOW);
  delayMicroseconds(2);
  digitalWrite(PIN_TRIG, HIGH);
  delayMicroseconds(10);
  digitalWrite(PIN_TRIG, LOW);

  unsigned long duracion = pulseIn(PIN_SIG, HIGH, 30000UL);
  if (duracion == 0) return -1;

  int cm = (int)(duracion / 58UL);
  if (cm <= 0 || cm > 400) return -1;
  return cm;
}

void despertarLcd() {
  ultimaActividadLcdMs = millis();
  if (!backlightEncendida) {
    lcd.backlight();
    backlightEncendida = true;
  }
}

void dibujarLCD() {
  lcd.setCursor(0, 0);
  lcd.print(F("Estado:"));
  if (estado == ARMADO) {
    lcd.print(F("ARMADO  "));
  } else if (estado == PANICO) {
    lcd.print(F("PANICO  "));
  } else {
    lcd.print(F("DESARM. "));
  }

  lcd.setCursor(0, 1);
  lcd.print(F("Dist:"));
  if (ultimaDistancia >= 0) {
    lcd.print(ultimaDistancia);
    lcd.print(F("cm"));
  } else {
    lcd.print(F("---"));
  }
  lcd.print(F("      "));
}
