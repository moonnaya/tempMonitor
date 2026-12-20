# TempStation

Estación meteorológica: placas ESP32 con uno o dos módulos AHT20/BMP280 → MQTT sobre TLS (Mosquitto) → backend Python (FastAPI + SQLite, HTTPS) → app Android (Kotlin/Compose) con gráfica en tiempo real de cada sensor.

```
ESP32 esp32-<MAC> (i2c0, i2c1) ─┐
ESP32 esp32-<MAC> (i2c0, i2c1) ─┼─MQTT/TLS 8883─► Mosquitto ──► backend ──► SQLite
              ...              ─┘  usuario+ACL                     │
                                                                   ├── HTTPS GET /api/readings  (histórico por sensor)
                                                                   └── WSS   /ws/readings       (lecturas y estado en directo)
                                                                              ▲  Bearer token
                                                                         app Android
```

## Seguridad

| Tramo | Cifrado | Autenticación |
|---|---|---|
| ESP32 → Mosquitto | TLS 1.2 (puerto 8883; el 1883 no existe) validando el certificado con la CA propia | Usuario y contraseña por placa (usuario = ID de la placa, `esp32-<MAC>`) + ACL: cada placa solo publica en `tempstation/<su id>/...`, y el backend descarta los mensajes cuyo `deviceId` no coincide con el del topic |
| Backend → Mosquitto | TLS | Usuario `backend`, solo lectura |
| App → backend | HTTPS / WSS; la app solo confía en las CAs del sistema y en la CA propia | `Authorization: Bearer <API_TOKEN>` (salvo `/health`) |

Limitaciones conocidas: la contraseña WiFi/MQTT queda en claro en la flash de la ESP32 (no se ha activado el cifrado de flash) y el token va dentro del APK.

Secretos (todos en `.gitignore`): `certs/` (sobre todo `ca.key`), `mosquitto/passwd`, `backend/.env`, `firmware/include/config.h`, `android/local.properties`.

## Identificadores

- **Placa (`deviceId`):** `esp32-` + la MAC de fábrica del chip (grabada en sus eFuses: única y no cambia al reflashear), p. ej. `esp32-7c9ebd4a12f0`. Se imprime por el puerto serie al arrancar.
- **Sensor (`sensorId`):** cada módulo AHT20+BMP280 es un sensor. Ninguno de los dos chips tiene número de serie, así que su ID es el bus I2C en el que está: `i2c0` o `i2c1`. El AHT20 tiene la dirección fija (0x38), por lo que **no caben dos módulos en el mismo bus**: el segundo va al segundo bus de la ESP32, en otros pines.
- **Alias opcionales:** `DEVICE_NAME` y `SENSORn_NAME` en `config.h`. La app muestra "placa - sensor" con el alias si lo hay y el ID si no.

## Contrato MQTT

Cada placa publica en su propio topic (el backend los consume todos con una sola suscripción, `tempstation/+/readings`), un mensaje por sensor:

- `tempstation/<deviceId>/readings`:
  ```json
  {"deviceId": "esp32-7c9ebd4a12f0", "sensorId": "i2c0",
   "deviceName": "salon", "sensorName": "ventana",
   "values": {"temperature": 21.4, "humidity": 48.1, "pressure": 1013.2}}
  ```
  `deviceName`, `sensorName` y `ts` (segundos epoch; si falta, el backend usa la hora de recepción) son opcionales; en `values` vale cualquier subconjunto de las medidas. El `deviceId` debe coincidir con el del topic.
- `tempstation/<deviceId>/status` → `online` / `offline` (retenido; `offline` lo publica el broker como Last Will si la placa se cae).

## Puesta en marcha

### 1. Certificados y usuarios (una vez)

```bash
./scripts/gen-certs.sh 192.168.1.100          # IP del PC; repetir si cambia (no hay que reflashear)
./scripts/add-mqtt-user.sh backend           # -> MQTT_PASSWORD de backend/.env
cp backend/.env.example backend/.env         # rellenar API_TOKEN (openssl rand -hex 32) y MQTT_PASSWORD
```

Reserva la IP del PC en el router: el certificado se emite para esa IP.

### 2. Broker + backend

```bash
docker compose up -d --build                 # Mosquitto :8883 (TLS) y backend :8000 (HTTPS)
```

O el backend en local (para depurar; F5 en VS Code sobre `run.py`):

```bash
docker compose up -d mosquitto
cd backend && .venv/Scripts/pip install -r requirements-dev.txt
.venv/Scripts/python run.py                  # lee backend/.env
.venv/Scripts/pytest                         # tests
```

No ejecutes a la vez el backend local y el de Docker (comparten client-id MQTT y puerto).

### 3. Firmware de cada ESP32 (PlatformIO)

```bash
cd firmware
cp include/config.example.h include/config.h   # WiFi, IP del PC, alias opcionales, pines de los módulos
pio run -t upload && pio device monitor
```

`include/ca_cert.h` lo genera `gen-certs.sh`.

**Dar de alta una placa:**
1. Flashéala y mira su ID en el monitor serie (`TempStation arrancando. ID de la placa: esp32-…`). Sin usuario, MQTT fallará con estado 5 y te dirá el comando a ejecutar.
2. `./scripts/add-mqtt-user.sh esp32-…` y `docker compose restart mosquitto`.
3. Pon la contraseña en `MQTT_PASSWORD` de su `config.h` y vuelve a flashear. Aparece sola en la app.

**Cableado de los módulos** (VCC → 3V3, GND → GND en ambos):

| Módulo | ID | SDA | SCL | En `config.h` |
|---|---|---|---|---|
| 1 | `i2c0` | GPIO21 | GPIO22 | `SENSOR0_*` |
| 2 (opcional) | `i2c1` | GPIO25 | GPIO26 | descomentar `SENSOR1_*` |

### 4. App Android

En `android/local.properties`:

```
tempstation.backendUrl=https://10.0.2.2:8000        # emulador
# tempstation.backendUrl=https://192.168.1.100:8000  # móvil real
tempstation.apiToken=<API_TOKEN de backend/.env>
```

`./gradlew testDebugUnitTest assembleDebug` (con el JDK de Android Studio) o desde Android Studio.

### Firewall de Windows (móvil real y ESP32)

```powershell
# PowerShell como administrador; la red WiFi debe ser de tipo Privada
New-NetFirewallRule -DisplayName "TempStation MQTT TLS" -Direction Inbound -Protocol TCP -LocalPort 8883 -Action Allow -Profile Private
New-NetFirewallRule -DisplayName "TempStation backend" -Direction Inbound -Protocol TCP -LocalPort 8000 -Action Allow -Profile Private
```

## API (todas con `Authorization: Bearer <token>` salvo `/health`)

| Método | Ruta | Descripción |
|---|---|---|
| GET | `/api/metrics` | Medidas disponibles con etiqueta y unidad |
| GET | `/api/devices` | `[{device_id, name, online, last_seen, sensors: [{sensor_id, name, last_seen}]}]` |
| GET | `/api/readings?metric=temperature&minutes=15[&device_id=][&sensor_id=]` | Últimos minutos (máx. 7 días): `{metric, unit, from_ts, to_ts, bucket_ms, series: [{device_id, sensor_id, points: [{ts, value}]}]}` (ts en ms) |
| GET | `/api/readings?metric=…&from_ts=…&to_ts=…[&max_points=600]` | Un rango cualquiera del histórico (máx. 31 días). Con `max_points` (10–5000) agrupa en tramos de `bucket_ms` y devuelve la media de cada uno; los tramos van alineados a múltiplos fijos, así que no cambian al desplazarse |
| WS | `/ws/readings` | `{type: "reading", device_id, sensor_id, device_name, sensor_name, ts, values}` y `{type: "status", device_id, online, ts}` |
| GET | `/health` | Comprobación de vida |

Para probar con curl desde Git Bash en Windows: `curl --ssl-no-revoke --cacert certs/ca.crt -H "Authorization: Bearer $TOKEN" https://192.168.1.100:8000/api/devices` (Schannel intenta comprobar la revocación, que una CA propia no publica).

## Histórico en la app

Las lecturas se guardan para siempre en SQLite, dentro del volumen de Docker `backend-data`: `docker compose down` no las borra, solo `docker compose down -v`.

En la app, arrastrar la gráfica hacia la derecha muestra el pasado; la ventana elegida (5 min a 24 h) es el ancho que se ve. Mientras se mira el pasado aparece el rango de fechas y el botón **Ahora ›** para volver al directo (también se vuelve solo al arrastrar hasta el presente). La app pide al backend la ventana visible y una a cada lado, resumida en unos 600 puntos, y pide más al acercarse al borde de lo descargado. Donde una placa estuvo apagada, la línea se corta en vez de unir los extremos.

## Migración de datos

El backend migra solo una base de datos de la versión anterior (con "estaciones"): cada estación pasa a ser una placa con un único sensor `default`, sin perder lecturas.
