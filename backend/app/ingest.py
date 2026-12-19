"""Convierte los mensajes MQTT en lecturas o cambios de estado, los guarda y los reenvía a los WebSockets."""

import json
import logging
import math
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
    station_id: str
    ts: int
    values: dict[str, float]

    def to_json(self) -> dict:
        return {"type": "reading", "station_id": self.station_id, "ts": self.ts, "values": self.values}


@dataclass(frozen=True)
class Status:
    station_id: str
    online: bool
    ts: int

    def to_json(self) -> dict:
        return {"type": "status", "station_id": self.station_id, "online": self.online, "ts": self.ts}


def split_topic(topic: str) -> tuple[str, str]:
    """tempstation/<station_id>/<kind> -> (station_id, kind)."""
    parts = topic.split("/")
    if len(parts) != 3 or parts[0] != "tempstation" or not parts[1] or parts[2] not in {"readings", "status"}:
        raise InvalidMessage(f"topic inesperado: {topic}")
    return parts[1], parts[2]


def parse_message(topic: str, payload: bytes, now_ms: int) -> Reading:
    """Payload: JSON con las medidas, p. ej. {"temperature": 21.4, "humidity": 48.1, "pressure": 1013.2}.
    Si trae "ts" (epoch en segundos, de una ESP32 con NTP) se usa; si no, la hora de recepción.
    """
    station_id, kind = split_topic(topic)
    if kind != "readings":
        raise InvalidMessage(f"no es un topic de lecturas: {topic}")

    try:
        data = json.loads(payload)
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise InvalidMessage(f"payload no es JSON: {exc}") from exc
    if not isinstance(data, dict):
        raise InvalidMessage("el payload debe ser un objeto JSON")

    values: dict[str, float] = {}
    for metric in METRICS:
        raw = data.get(metric)
        if isinstance(raw, (int, float)) and not isinstance(raw, bool) and math.isfinite(raw):
            values[metric] = float(raw)
    if not values:
        raise InvalidMessage("el payload no contiene ninguna medida válida")

    ts = now_ms
    raw_ts = data.get("ts")
    # Solo se acepta una hora plausible (posterior a 2020); una ESP32 sin NTP envía segundos desde el arranque.
    if isinstance(raw_ts, (int, float)) and not isinstance(raw_ts, bool) and raw_ts > 1_577_836_800:
        ts = int(raw_ts * 1000)

    return Reading(station_id=station_id, ts=ts, values=values)


def parse_status(topic: str, payload: bytes, now_ms: int) -> Status:
    """La ESP32 publica "online" al conectar; el broker publica "offline" (Last Will) si se cae."""
    station_id, kind = split_topic(topic)
    if kind != "status":
        raise InvalidMessage(f"no es un topic de estado: {topic}")
    text = payload.decode("utf-8", errors="replace").strip().lower()
    if text not in {"online", "offline"}:
        raise InvalidMessage(f"estado desconocido: {text!r}")
    return Status(station_id=station_id, online=text == "online", ts=now_ms)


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
                self._db.set_status(status.station_id, status.online, status.ts)
                await self._hub.broadcast(status.to_json())
                return status
            reading = parse_message(topic, payload, now_ms)
        except InvalidMessage as exc:
            log.warning("Mensaje descartado (%s): %s", topic, exc)
            return None
        self._db.insert_reading(reading.station_id, reading.ts, reading.values)
        await self._hub.broadcast(reading.to_json())
        return reading
