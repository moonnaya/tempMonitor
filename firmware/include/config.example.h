// Copia este archivo como config.h y rellena tus datos. config.h no se sube a git.
#pragma once

// WiFi (la ESP32 solo admite redes de 2,4 GHz)
#define WIFI_SSID "mi-wifi"
#define WIFI_PASSWORD "mi-contraseña"

// Broker MQTT: IP del ordenador donde corre Mosquitto (no uses "localhost")
#define MQTT_HOST "192.168.1.100"
#define MQTT_PORT 8883  // TLS

// El usuario MQTT es el ID de la placa (esp32-<MAC>), que se imprime por el puerto serie al arrancar.
// Contraseña: scripts/add-mqtt-user.sh <ID de la placa>
#define MQTT_PASSWORD ""

// Nombre legible opcional de la placa en la app (vacío = se muestra su ID)
#define DEVICE_NAME ""

// Cada cuánto se envía una lectura de cada módulo
#define PUBLISH_INTERVAL_MS 5000

// Módulos AHT20+BMP280, uno por bus I2C: el AHT20 tiene la dirección fija (0x38) y no caben dos en el
// mismo bus. El ID de cada módulo es el de su bus ("i2c0", "i2c1"); el nombre es opcional (vacío = ID).
#define SENSOR0_SDA 21
#define SENSOR0_SCL 22
#define SENSOR0_NAME ""

// Segundo módulo (opcional): descomenta estas tres líneas
// #define SENSOR1_SDA 25
// #define SENSOR1_SCL 26
// #define SENSOR1_NAME ""
