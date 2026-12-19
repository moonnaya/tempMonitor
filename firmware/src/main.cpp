#include <Arduino.h>
#include <WiFi.h>
#include <WiFiClientSecure.h>
#include <Wire.h>
#include <PubSubClient.h>
#include <ArduinoJson.h>
#include <Adafruit_AHTX0.h>
#include <Adafruit_BMP280.h>

#if __has_include("config.h")
#include "config.h"
#else
#error "Falta include/config.h: copia include/config.example.h como config.h y rellénalo."
#endif

#if __has_include("ca_cert.h")
#include "ca_cert.h"
#else
#error "Falta include/ca_cert.h: genéralo con scripts/gen-certs.sh <ip-del-pc>."
#endif

static const String TOPIC_READINGS = String("tempstation/") + STATION_ID + "/readings";
static const String TOPIC_STATUS = String("tempstation/") + STATION_ID + "/status";

WiFiClientSecure wifiClient;  // TLS: valida el certificado del broker con CA_CERT
PubSubClient mqtt(wifiClient);
Adafruit_AHTX0 aht;
Adafruit_BMP280 bmp(&Wire);

bool ahtOk = false;
bool bmpOk = false;
unsigned long lastPublish = 0;
unsigned long lastMqttAttempt = 0;

void initSensors() {
  Wire.begin(I2C_SDA, I2C_SCL);

  ahtOk = aht.begin();
  Serial.println(ahtOk ? "AHT20 OK" : "AHT20 no encontrado");

  // En estas placas combinadas el BMP280 suele estar en 0x77; algunas usan 0x76.
  bmpOk = bmp.begin(0x77) || bmp.begin(0x76);
  if (bmpOk) {
    bmp.setSampling(Adafruit_BMP280::MODE_NORMAL,
                    Adafruit_BMP280::SAMPLING_X2,   // temperatura
                    Adafruit_BMP280::SAMPLING_X16,  // presión
                    Adafruit_BMP280::FILTER_X16,
                    Adafruit_BMP280::STANDBY_MS_500);
  }
  Serial.println(bmpOk ? "BMP280 OK" : "BMP280 no encontrado");
}

void connectWifi() {
  if (WiFi.status() == WL_CONNECTED) return;
  Serial.printf("Conectando a WiFi %s", WIFI_SSID);
  WiFi.mode(WIFI_STA);
  WiFi.begin(WIFI_SSID, WIFI_PASSWORD);
  unsigned long start = millis();
  while (WiFi.status() != WL_CONNECTED && millis() - start < 15000) {
    delay(500);
    Serial.print(".");
  }
  if (WiFi.status() == WL_CONNECTED) {
    Serial.printf("\nWiFi conectado, IP %s\n", WiFi.localIP().toString().c_str());
  } else {
    Serial.println("\nWiFi no disponible, se reintentará");
  }
}

// No bloqueante: como mucho un intento cada 5 s.
void ensureMqtt() {
  if (mqtt.connected() || WiFi.status() != WL_CONNECTED) return;
  if (millis() - lastMqttAttempt < 5000 && lastMqttAttempt != 0) return;
  lastMqttAttempt = millis();

  String clientId = String("tempstation-") + STATION_ID;
  // El usuario MQTT es el STATION_ID: la ACL del broker solo le deja publicar en sus propios topics.
  // Last Will: si la estación se cae, el broker publica "offline" en su topic de estado.
  bool ok = mqtt.connect(clientId.c_str(), STATION_ID, MQTT_PASSWORD, TOPIC_STATUS.c_str(), 1, true, "offline");
  if (ok) {
    Serial.println("MQTT conectado");
    mqtt.publish(TOPIC_STATUS.c_str(), "online", true);
  } else {
    // -2: sin conexión TCP/TLS (IP, puerto, firewall o certificado); 4/5: usuario o contraseña incorrectos.
    char tlsError[100] = "";
    wifiClient.lastError(tlsError, sizeof(tlsError));
    Serial.printf("MQTT falló (estado %d, TLS: %s), se reintentará\n", mqtt.state(), tlsError);
  }
}

void publishReading() {
  JsonDocument doc;

  if (ahtOk) {
    sensors_event_t humidity, temp;
    if (aht.getEvent(&humidity, &temp)) {
      doc["temperature"] = serialized(String(temp.temperature, 2));
      doc["humidity"] = serialized(String(humidity.relative_humidity, 2));
    }
  }
  if (bmpOk) {
    float pressureHpa = bmp.readPressure() / 100.0f;
    if (!isnan(pressureHpa)) {
      doc["pressure"] = serialized(String(pressureHpa, 2));
    }
    // Sin AHT20, la temperatura sale del BMP280.
    if (doc["temperature"].isNull()) {
      float t = bmp.readTemperature();
      // Un NaN escrito como "nan" no es JSON válido y el backend descartaría el mensaje entero.
      if (!isnan(t)) doc["temperature"] = serialized(String(t, 2));
    }
  }

  if (doc.size() == 0) {
    Serial.println("Sin lecturas de sensores");
    return;
  }

  char payload[128];
  size_t len = serializeJson(doc, payload, sizeof(payload));
  bool sent = mqtt.publish(TOPIC_READINGS.c_str(), reinterpret_cast<const uint8_t*>(payload), len, false);
  Serial.printf("%s %s -> %s\n", sent ? "Enviado" : "ERROR al enviar", TOPIC_READINGS.c_str(), payload);
}

void setup() {
  Serial.begin(115200);
  delay(200);
  Serial.println("\nTempStation arrancando");
  initSensors();
  wifiClient.setCACert(CA_CERT);
  mqtt.setServer(MQTT_HOST, MQTT_PORT);
  connectWifi();
}

void loop() {
  if (WiFi.status() != WL_CONNECTED) {
    connectWifi();
    return;
  }
  ensureMqtt();
  mqtt.loop();

  if (mqtt.connected() && millis() - lastPublish >= PUBLISH_INTERVAL_MS) {
    lastPublish = millis();
    publishReading();
  }
}
