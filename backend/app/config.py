"""Configuración del backend, leída de variables de entorno (run.py carga antes el archivo .env)."""

import os
from dataclasses import dataclass


def _bool(value: str) -> bool:
    return value.strip().lower() in {"1", "true", "yes", "on"}


@dataclass(frozen=True)
class Settings:
    # Token que deben enviar los clientes de la API: "Authorization: Bearer <token>". Obligatorio.
    api_token: str = ""
    db_path: str = "data/tempstation.db"
    mqtt_enabled: bool = True
    mqtt_host: str = "localhost"
    mqtt_port: int = 8883
    mqtt_username: str | None = None
    mqtt_password: str | None = None
    # CA con la que se valida el certificado del broker. Sin ella, la conexión MQTT va sin TLS.
    mqtt_ca_cert: str | None = None

    @classmethod
    def from_env(cls) -> "Settings":
        return cls(
            api_token=os.getenv("API_TOKEN", ""),
            db_path=os.getenv("DB_PATH", cls.db_path),
            mqtt_enabled=_bool(os.getenv("MQTT_ENABLED", "true")),
            mqtt_host=os.getenv("MQTT_HOST", cls.mqtt_host),
            mqtt_port=int(os.getenv("MQTT_PORT", str(cls.mqtt_port))),
            mqtt_username=os.getenv("MQTT_USERNAME") or None,
            mqtt_password=os.getenv("MQTT_PASSWORD") or None,
            mqtt_ca_cert=os.getenv("MQTT_CA_CERT") or None,
        )
