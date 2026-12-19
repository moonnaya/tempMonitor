"""Suscriptor MQTT. paho corre en su propio hilo y entrega cada mensaje al event loop de FastAPI."""

import logging
from collections.abc import Callable

import paho.mqtt.client as mqtt

from .config import Settings

log = logging.getLogger(__name__)

# Lecturas y estado (online/offline) de todas las estaciones.
TOPICS = [("tempstation/+/readings", 1), ("tempstation/+/status", 1)]


class MqttConsumer:
    def __init__(self, settings: Settings, on_message: Callable[[str, bytes], None]) -> None:
        self._settings = settings
        self._on_message = on_message
        self._client = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id="tempstation-backend")
        if settings.mqtt_username:
            self._client.username_pw_set(settings.mqtt_username, settings.mqtt_password)
        if settings.mqtt_ca_cert:
            # Valida el certificado del broker contra nuestra CA (y que el nombre del host coincida).
            self._client.tls_set(ca_certs=settings.mqtt_ca_cert)
        else:
            log.warning("MQTT sin TLS: define MQTT_CA_CERT para cifrar la conexión con el broker")
        self._client.on_connect = self._handle_connect
        self._client.on_disconnect = self._handle_disconnect
        self._client.on_message = self._handle_message
        self._client.reconnect_delay_set(min_delay=1, max_delay=30)

    def start(self) -> None:
        # connect_async + loop_start: no bloquea el arranque y reintenta solo si el broker no está.
        self._client.connect_async(self._settings.mqtt_host, self._settings.mqtt_port, keepalive=30)
        self._client.loop_start()

    def stop(self) -> None:
        self._client.disconnect()
        self._client.loop_stop()

    def _handle_connect(self, client, userdata, flags, reason_code, properties) -> None:
        if reason_code.is_failure:
            log.error("Conexión MQTT rechazada: %s", reason_code)
            return
        log.info("Conectado a MQTT %s:%s (%s)", self._settings.mqtt_host, self._settings.mqtt_port,
                 "TLS" if self._settings.mqtt_ca_cert else "sin TLS")
        # Suscribirse aquí hace que la suscripción se renueve tras cada reconexión.
        client.subscribe(TOPICS)

    def _handle_disconnect(self, client, userdata, flags, reason_code, properties) -> None:
        log.warning("Desconectado de MQTT (%s), reintentando...", reason_code)

    def _handle_message(self, client, userdata, msg: mqtt.MQTTMessage) -> None:
        self._on_message(msg.topic, msg.payload)
