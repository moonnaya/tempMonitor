"""Convierte los mensajes MQTT en lecturas o cambios de estado, los guarda y los reenvía a los WebSockets."""

import json
import logging
import math
import re
import time
from dataclasses import dataclass

from .db import Database
from .hub import ReadingHub
from .metrics import METRICS

log = logging.getLogger(__name__)


class InvalidMessage(ValueError):
    pass


@dataclass(frozen=True)
class Reading:
    device_id: str
    sensor_id: str
    ts: int
    values: dict[str, float]
    device_name: str | None = None
    sensor_name: str | None = None

    def to_json(self) -> dict:
        return {
            "type": "reading", "device_id": self.device_id, "sensor_id": self.sensor_id,
            "device_name": self.device_name, "sensor_name": self.sensor_name,
            "ts": self.ts, "values": self.values,
        }


@dataclass(frozen=True)
class Status:
    device_id: str
    online: bool
    ts: int

    def to_json(self) -> dict:
        return {"type": "status", "device_id": self.device_id, "online": self.online, "ts": self.ts}


# IDs de placa y sensor: letras, números y . _ : - (los de la ESP32 son p. ej. "esp32-7c9ebd4a12f0" e "i2c0").
ID_PATTERN = re.compile(r"[A-Za-z0-9._:-]{1,64}")
MAX_NAME = 64


def split_topic(topic: str) -> tuple[str, str]:
    """tempstation/<device_id>/<kind> -> (device_id, kind)."""
    parts = topic.split("/")
    if len(parts) != 3 or parts[0] != "tempstation" or not parts[1] or parts[2] not in {"readings", "status"}:
        raise InvalidMessage(f"topic inesperado: {topic}")
    return parts[1], parts[2]


def _name(raw: object) -> str | None:
    """Alias opcional: texto no vacío, recortado a MAX_NAME caracteres. Cualquier otra cosa se ignora."""
    if isinstance(raw, str) and raw.strip():
        return raw.strip()[:MAX_NAME]
    return None


def parse_message(topic: str, payload: bytes, now_ms: int) -> Reading:
    """Payload de una lectura de un sensor (un módulo AHT20+BMP280) de una placa:

        {"deviceId": "esp32-7c9ebd4a12f0", "sensorId": "i2c0",
         "deviceName": "salon", "sensorName": "ventana",          (opcionales)
         "values": {"temperature": 21.4, "humidity": 48.1, "pressure": 1013.2},
         "ts": 1766000000}                                        (opcional, epoch en segundos)

    El deviceId tiene que coincidir con el del topic: la ACL de Mosquitto garantiza que cada placa solo
    publica en su topic, así que esto impide que una placa envíe datos en nombre de otra.
    """
    topic_device, kind = split_topic(topic)
    if kind != "readings":
        raise InvalidMessage(f"no es un topic de lecturas: {topic}")

    try:
        data = json.loads(payload)
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise InvalidMessage(f"payload no es JSON: {exc}") from exc
    if not isinstance(data, dict):
        raise InvalidMessage("el payload debe ser un objeto JSON")

    device_id = data.get("deviceId")
    if device_id != topic_device:
        raise InvalidMessage(f"deviceId {device_id!r} no coincide con el del topic ({topic_device!r})")
    sensor_id = data.get("sensorId")
    if not isinstance(sensor_id, str) or not ID_PATTERN.fullmatch(sensor_id):
        raise InvalidMessage(f"sensorId no válido: {sensor_id!r}")

    raw_values = data.get("values")
    if not isinstance(raw_values, dict):
        raise InvalidMessage('falta el objeto "values" con las medidas')
    values: dict[str, float] = {}
    for metric in METRICS:
        raw = raw_values.get(metric)
        if isinstance(raw, (int, float)) and not isinstance(raw, bool) and math.isfinite(raw):
            values[metric] = float(raw)
    if not values:
        raise InvalidMessage("el payload no contiene ninguna medida válida")

    ts = now_ms
    raw_ts = data.get("ts")
    # Solo se acepta una hora plausible (posterior a 2020); una ESP32 sin NTP envía segundos desde el arranque.
    if isinstance(raw_ts, (int, float)) and not isinstance(raw_ts, bool) and raw_ts > 1_577_836_800:
        ts = int(raw_ts * 1000)

    return Reading(device_id=device_id, sensor_id=sensor_id, ts=ts, values=values,
                   device_name=_name(data.get("deviceName")), sensor_name=_name(data.get("sensorName")))


def parse_status(topic: str, payload: bytes, now_ms: int) -> Status:
    """La ESP32 publica "online" al conectar; el broker publica "offline" (Last Will) si se cae."""
    device_id, kind = split_topic(topic)
    if kind != "status":
        raise InvalidMessage(f"no es un topic de estado: {topic}")
    text = payload.decode("utf-8", errors="replace").strip().lower()
    if text not in {"online", "offline"}:
        raise InvalidMessage(f"estado desconocido: {text!r}")
    return Status(device_id=device_id, online=text == "online", ts=now_ms)


class Ingestor:
    def __init__(self, db: Database, hub: ReadingHub) -> None:
        self._db = db
        self._hub = hub

    async def handle(self, topic: str, payload: bytes) -> Reading | Status | None:
        now_ms = int(time.time() * 1000)
        try:
            _, kind = split_topic(topic)
            if kind == "status":
                status = parse_status(topic, payload, now_ms)
                self._db.set_status(status.device_id, status.online, status.ts)
                await self._hub.broadcast(status.to_json())
                return status
            reading = parse_message(topic, payload, now_ms)
        except InvalidMessage as exc:
            log.warning("Mensaje descartado (%s): %s", topic, exc)
            return None
        self._db.insert_reading(reading.device_id, reading.sensor_id, reading.ts, reading.values,
                               reading.device_name, reading.sensor_name)
        await self._hub.broadcast(reading.to_json())
        return reading
