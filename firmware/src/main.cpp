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

// Un módulo AHT20+BMP280 en su propio bus I2C. Su ID es el del bus: es lo único que lo distingue,
// porque ninguno de los dos chips tiene número de serie.
struct SensorModule {
  const char* id;
  const char* name;
  TwoWire* wire;
  int sda;
  int scl;
  Adafruit_AHTX0 aht;
  Adafruit_BMP280 bmp;
  bool ahtOk = false;
  bool bmpOk = false;

  SensorModule(const char* id, const char* name, TwoWire* wire, int sda, int scl)
      : id(id), name(name), wire(wire), sda(sda), scl(scl), bmp(wire) {}
};

SensorModule modules[] = {
    {"i2c0", SENSOR0_NAME, &Wire, SENSOR0_SDA, SENSOR0_SCL},
#ifdef SENSOR1_SDA
    {"i2c1", SENSOR1_NAME, &Wire1, SENSOR1_SDA, SENSOR1_SCL},
#endif
};

WiFiClientSecure wifiClient;  // TLS: valida el certificado del broker con CA_CERT
PubSubClient mqtt(wifiClient);

String deviceId;        // esp32-<MAC de fábrica>, también usuario MQTT
String topicReadings;   // tempstation/<deviceId>/readings
String topicStatus;     // tempstation/<deviceId>/status

unsigned long lastPublish = 0;
unsigned long lastMqttAttempt = 0;

// La MAC de fábrica está grabada en los eFuses del chip: es única y no cambia al reflashear.
String readDeviceId() {
  uint64_t mac = ESP.getEfuseMac();  // byte 0 de la MAC en los 8 bits bajos
  char id[20];
  snprintf(id, sizeof(id), "esp32-%02x%02x%02x%02x%02x%02x",
           (uint8_t)mac, (uint8_t)(mac >> 8), (uint8_t)(mac >> 16),
           (uint8_t)(mac >> 24), (uint8_t)(mac >> 32), (uint8_t)(mac >> 40));
  return String(id);
}

void initSensors() {
  for (SensorModule& m : modules) {
    m.wire->begin(m.sda, m.scl);
    m.ahtOk = m.aht.begin(m.wire);
    // En estas placas combinadas el BMP280 suele estar en 0x77; algunas usan 0x76.
    m.bmpOk = m.bmp.begin(0x77) || m.bmp.begin(0x76);
    if (m.bmpOk) {
      m.bmp.setSampling(Adafruit_BMP280::MODE_NORMAL,
                        Adafruit_BMP280::SAMPLING_X2,   // temperatura
                        Adafruit_BMP280::SAMPLING_X16,  // presión
                        Adafruit_BMP280::FILTER_X16,
                        Adafruit_BMP280::STANDBY_MS_500);
    }
    Serial.printf("Módulo %s (SDA %d, SCL %d): AHT20 %s, BMP280 %s\n", m.id, m.sda, m.scl,
                  m.ahtOk ? "OK" : "no encontrado", m.bmpOk ? "OK" : "no encontrado");
  }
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

  // El usuario MQTT es el ID de la placa: la ACL del broker solo le deja publicar en sus propios topics.
  // Last Will: si la placa se cae, el broker publica "offline" en su topic de estado.
  bool ok = mqtt.connect(deviceId.c_str(), deviceId.c_str(), MQTT_PASSWORD, topicStatus.c_str(), 1, true, "offline");
  if (ok) {
    Serial.println("MQTT conectado");
    mqtt.publish(topicStatus.c_str(), "online", true);
  } else {
    // -2: sin conexión TCP/TLS (IP, puerto, firewall o certificado); 4/5: usuario o contraseña incorrectos.
    char tlsError[100] = "";
    wifiClient.lastError(tlsError, sizeof(tlsError));
    Serial.printf("MQTT falló (estado %d, TLS: %s), se reintentará\n", mqtt.state(), tlsError);
    if (mqtt.state() == 4 || mqtt.state() == 5) {
      Serial.printf("¿Existe el usuario? Créalo con: scripts/add-mqtt-user.sh %s\n", deviceId.c_str());
    }
  }
}

// Un mensaje por módulo:
// {"deviceId":"esp32-…","sensorId":"i2c0","deviceName":"…","sensorName":"…","values":{"temperature":…}}
void publishModule(SensorModule& m) {
  JsonDocument doc;
  doc["deviceId"] = deviceId;
  doc["sensorId"] = m.id;
  if (strlen(DEVICE_NAME)) doc["deviceName"] = DEVICE_NAME;
  if (strlen(m.name)) doc["sensorName"] = m.name;
  JsonObject values = doc["values"].to<JsonObject>();

  if (m.ahtOk) {
    sensors_event_t humidity, temp;
    if (m.aht.getEvent(&humidity, &temp)) {
      if (!isnan(temp.temperature)) values["temperature"] = serialized(String(temp.temperature, 2));
      if (!isnan(humidity.relative_humidity)) values["humidity"] = serialized(String(humidity.relative_humidity, 2));
    }
  }
  if (m.bmpOk) {
    float pressureHpa = m.bmp.readPressure() / 100.0f;
    if (!isnan(pressureHpa)) values["pressure"] = serialized(String(pressureHpa, 2));
    // Sin AHT20, la temperatura sale del BMP280.
    if (values["temperature"].isNull()) {
      float t = m.bmp.readTemperature();
      // Un NaN escrito como "nan" no es JSON válido y el backend descartaría el mensaje entero.
      if (!isnan(t)) values["temperature"] = serialized(String(t, 2));
    }
  }

  if (values.size() == 0) {
    Serial.printf("Módulo %s: sin lecturas\n", m.id);
    return;
  }

  char payload[384];
  size_t len = serializeJson(doc, payload, sizeof(payload));
  if (len == 0 || len >= sizeof(payload) - 1) {
    Serial.println("ERROR: mensaje demasiado largo (¿nombres muy largos?)");
    return;
  }
  bool sent = mqtt.publish(topicReadings.c_str(), reinterpret_cast<const uint8_t*>(payload), len, false);
  Serial.printf("%s %s -> %s\n", sent ? "Enviado" : "ERROR al enviar", topicReadings.c_str(), payload);
}

void setup() {
  Serial.begin(115200);
  delay(200);
  deviceId = readDeviceId();
  topicReadings = "tempstation/" + deviceId + "/readings";
  topicStatus = "tempstation/" + deviceId + "/status";
  Serial.printf("\nTempStation arrancando. ID de la placa: %s\n", deviceId.c_str());

  initSensors();
  wifiClient.setCACert(CA_CERT);
  mqtt.setServer(MQTT_HOST, MQTT_PORT);
  mqtt.setBufferSize(512);  // por defecto 256 bytes: poco para topic + JSON con nombres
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
    for (SensorModule& m : modules) publishModule(m);
  }
}
