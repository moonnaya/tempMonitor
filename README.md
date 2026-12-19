# TempStation

Estación meteorológica: ESP32 + AHT20/BMP280 → MQTT sobre TLS (Mosquitto) → backend Python (FastAPI + SQLite, HTTPS) → app Android (Kotlin/Compose) con gráfica en tiempo real de varias estaciones.

```
ESP32 (estacion-1) ─┐
ESP32 (estacion-2) ─┼─MQTT/TLS 8883─► Mosquitto ──► backend ──► SQLite
        ...        ─┘  usuario+ACL                     │
                                                       ├── HTTPS GET /api/readings  (histórico por estación)
                                                       └── WSS   /ws/readings       (lecturas y estado en directo)
                                                                  ▲  Bearer token
                                                             app Android
```

## Seguridad

| Tramo | Cifrado | Autenticación |
|---|---|---|
| ESP32 → Mosquitto | TLS 1.2 (puerto 8883; el 1883 no existe) validando el certificado con la CA propia | Usuario y contraseña por placa (usuario = `STATION_ID`) + ACL: cada placa solo publica en `tempstation/<su id>/...` |
| Backend → Mosquitto | TLS | Usuario `backend`, solo lectura |
| App → backend | HTTPS / WSS; la app solo confía en las CAs del sistema y en la CA propia | `Authorization: Bearer <API_TOKEN>` (salvo `/health`) |

Limitaciones conocidas: la contraseña WiFi/MQTT queda en claro en la flash de la ESP32 (no se ha activado el cifrado de flash) y el token va dentro del APK.

Secretos (todos en `.gitignore`): `certs/` (sobre todo `ca.key`), `mosquitto/passwd`, `backend/.env`, `firmware/include/config.h`, `android/local.properties`.

## Contrato MQTT

- `tempstation/<station_id>/readings` → `{"temperature": 21.4, "humidity": 48.1, "pressure": 1013.2}` (°C, %, hPa). Cualquier subconjunto vale. Opcional `"ts"` en segundos epoch; si no, el backend usa la hora de recepción.
- `tempstation/<station_id>/status` → `online` / `offline` (retenido; `offline` lo publica el broker como Last Will si la placa se cae).

## Puesta en marcha

### 1. Certificados y usuarios (una vez)

```bash
./scripts/gen-certs.sh 192.168.1.100          # IP del PC; repetir si cambia (no hay que reflashear)
./scripts/add-mqtt-user.sh backend           # -> MQTT_PASSWORD de backend/.env
./scripts/add-mqtt-user.sh estacion-1        # -> MQTT_PASSWORD del config.h de esa placa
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
cp include/config.example.h include/config.h   # WiFi, IP del PC, STATION_ID único, MQTT_PASSWORD
pio run -t upload && pio device monitor
```

`include/ca_cert.h` lo genera `gen-certs.sh`. Cableado I2C: SDA → GPIO21, SCL → GPIO22, VCC → 3V3, GND → GND.

**Añadir otra estación:** `./scripts/add-mqtt-user.sh estacion-2`, `docker compose restart mosquitto`, y flashear esa placa con `STATION_ID "estacion-2"` y la contraseña obtenida. Aparece sola en la app con el siguiente color.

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
| GET | `/api/stations` | `[{station_id, online, last_seen}]` |
| GET | `/api/readings?metric=temperature&minutes=15[&station_id=]` | `{metric, unit, series: [{station_id, points: [{ts, value}]}]}` (ts en ms) |
| WS | `/ws/readings` | `{type: "reading", station_id, ts, values}` y `{type: "status", station_id, online, ts}` |
| GET | `/health` | Comprobación de vida |

Para probar con curl desde Git Bash en Windows: `curl --ssl-no-revoke --cacert certs/ca.crt -H "Authorization: Bearer $TOKEN" https://192.168.1.100:8000/api/stations` (Schannel intenta comprobar la revocación, que una CA propia no publica).
