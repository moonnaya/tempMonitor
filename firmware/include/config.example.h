// Copia este archivo como config.h y rellena tus datos. config.h no se sube a git.
#pragma once

// WiFi (la ESP32 solo admite redes de 2,4 GHz)
#define WIFI_SSID "mi-wifi"
#define WIFI_PASSWORD "mi-contraseña"

// Broker MQTT: IP del ordenador donde corre Mosquitto (no uses "localhost")
#define MQTT_HOST "192.168.1.50"
#define MQTT_PORT 8883  // TLS
// El usuario MQTT es el STATION_ID. Contraseña: scripts/add-mqtt-user.sh <STATION_ID>
#define MQTT_PASSWORD ""

// Identificador de la estación, único por placa: publica en tempstation/<STATION_ID>/readings
#define STATION_ID "estacion-1"

// Cada cuánto se envía una lectura
#define PUBLISH_INTERVAL_MS 5000

// Bus I2C (pines por defecto de la ESP32 DevKit)
#define I2C_SDA 21
#define I2C_SCL 22
