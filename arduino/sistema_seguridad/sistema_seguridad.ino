// =====================================================================
//  SISTEMA SEGURIDAD - Arduino + HC-05 + HC-SR04 + LCD I2C + buzzer/LED
//
//  Fail-safe: el Arduino arranca ARMADO y opera solo aunque el Bluetooth
//  este caido. El loop usa millis() y delays de 2 ms para no perder
//  caracteres en SoftwareSerial.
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
//  Protocolo con la app Android:
//    Recibe: "1" = ARMAR, "0" = DESARMAR, "A" = PANICO
//    Envia : "INTRUSION,<cm>" y "ESTADO,<ARMADO|DESARMADO|PANICO>"
// =====================================================================

#include <Wire.h>
#include <LiquidCrystal_I2C.h>
#include <SoftwareSerial.h>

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
static const unsigned long CADENCIA_SENSOR_MS = 100;
static const unsigned long CADENCIA_ESTADO_MS = 2000;
static const int BUZZER_HZ     = 2000;

enum EstadoSistema { ARMADO, DESARMADO, PANICO };

EstadoSistema estado = ARMADO;   // autonomia local desde el arranque
bool alarmaActiva = false;
int  ultimaDistancia = -1;

unsigned long ultimaLecturaMs = 0;
unsigned long ultimoEstadoMs  = 0;

bool salidaAplicada = false;
bool salidaAlarmaPrevia = false;

// ----------------------- Prototipos -----------------------
void leerComandosBluetooth();
void evaluarAlarma(int distancia);
void reportarIntrusion(int distancia);
void actualizarSalidas();
void enviarEstado();
int  medirDistanciaCm();
void dibujarLCD();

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

  lcd.init();
  lcd.backlight();
  dibujarLCD();

  enviarEstado();                     // estado inicial si ya hay enlace

  ultimaLecturaMs = millis();
  ultimoEstadoMs  = millis();
}

void loop() {
  // 1) Comandos entrantes del telefono (nunca bloquea).
  leerComandosBluetooth();

  // 2) Lectura del sensor por cadencia, no por delay largo.
  if (millis() - ultimaLecturaMs >= CADENCIA_SENSOR_MS) {
    ultimaLecturaMs = millis();
    int distancia = medirDistanciaCm();
    if (distancia > 0) {
      ultimaDistancia = distancia;
      evaluarAlarma(distancia);
    }
  }

  // 3) Actuadores.
  actualizarSalidas();

  // 4) Reporte periodico de estado.
  if (millis() - ultimoEstadoMs >= CADENCIA_ESTADO_MS) {
    ultimoEstadoMs = millis();
    enviarEstado();
    dibujarLCD();
  }

  delay(2);  // corto: SoftwareSerial alcanza a recibir sin perder bytes
}

void leerComandosBluetooth() {
  while (bluetooth.available() > 0) {
    char c = (char)bluetooth.read();
    if (c == '\r' || c == '\n' || c == ' ') continue;

    if (c == '1') {
      estado = ARMADO;
      alarmaActiva = false;
    } else if (c == '0') {
      estado = DESARMADO;
      alarmaActiva = false;
    } else if (c == 'A' || c == 'a') {
      estado = PANICO;
      alarmaActiva = true;
    } else {
      continue;  // caracter desconocido, se ignora
    }

    actualizarSalidas();
    enviarEstado();
    dibujarLCD();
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
        reportarIntrusion(distancia);   // solo en el flanco de activacion
      }
    } else if (distancia > UMBRAL_CM + HISTERESIS_CM) {
      alarmaActiva = false;             // histeresis evita parpadeo
    }
  } else {
    alarmaActiva = false;               // DESARMADO
  }
}

void reportarIntrusion(int distancia) {
  bluetooth.print(F("INTRUSION,"));
  bluetooth.println(distancia);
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
  bluetooth.print(F("ESTADO,"));
  if (estado == PANICO) {
    bluetooth.println(F("PANICO"));
  } else if (estado == ARMADO) {
    bluetooth.println(F("ARMADO"));
  } else {
    bluetooth.println(F("DESARMADO"));
  }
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
  if (cm <= 0 || cm > 400) return -1;   // fuera de rango / timeout
  return cm;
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
