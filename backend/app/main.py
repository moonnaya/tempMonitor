"""API REST + WebSocket de la estación meteorológica."""

import asyncio
import logging
import secrets
import time
from collections import defaultdict
from contextlib import asynccontextmanager

from fastapi import Depends, FastAPI, Header, HTTPException, Query, WebSocket, WebSocketDisconnect, status

from .config import Settings
from .db import Database
from .hub import ReadingHub
from .ingest import Ingestor
from .metrics import METRICS
from .mqtt_consumer import MqttConsumer

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s: %(message)s")
log = logging.getLogger("tempstation")

MAX_MINUTES = 7 * 24 * 60
MAX_RANGE_MS = 31 * 86_400_000  # un mes por petición como mucho


def token_is_valid(authorization: str | None, expected: str) -> bool:
    if not authorization or not authorization.startswith("Bearer "):
        return False
    # compare_digest: tarda lo mismo acierte o falle, para no filtrar el token por tiempos.
    return secrets.compare_digest(authorization.removeprefix("Bearer ").encode(), expected.encode())


def create_app(settings: Settings | None = None) -> FastAPI:
    settings = settings or Settings.from_env()
    if not settings.api_token:
        raise RuntimeError("Falta API_TOKEN: defínelo en backend/.env (ver .env.example)")

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        db = Database(settings.db_path)
        hub = ReadingHub()
        ingestor = Ingestor(db, hub)
        app.state.db, app.state.hub, app.state.ingestor = db, hub, ingestor

        consumer = None
        if settings.mqtt_enabled:
            loop = asyncio.get_running_loop()

            def on_message(topic: str, payload: bytes) -> None:
                # Llamado desde el hilo de paho: se pasa el trabajo al event loop.
                asyncio.run_coroutine_threadsafe(ingestor.handle(topic, payload), loop)

            consumer = MqttConsumer(settings, on_message)
            consumer.start()
        yield
        if consumer:
            consumer.stop()
        db.close()

    def require_token(authorization: str | None = Header(default=None)) -> None:
        if not token_is_valid(authorization, settings.api_token):
            raise HTTPException(status.HTTP_401_UNAUTHORIZED, "Token no válido",
                                headers={"WWW-Authenticate": "Bearer"})

    app = FastAPI(title="TempStation", lifespan=lifespan)
    protected = [Depends(require_token)]

    @app.get("/health")  # sin token: solo dice si el servidor está vivo
    async def health():
        return {"status": "ok"}

    @app.get("/api/metrics", dependencies=protected)
    async def metrics():
        return [{"key": key, **meta} for key, meta in METRICS.items()]

    @app.get("/api/devices", dependencies=protected)
    async def devices():
        """Placas conocidas, con su estado y sus sensores (y los alias de ambos, si los tienen)."""
        return app.state.db.devices()

    @app.get("/api/readings", dependencies=protected)
    async def readings(
        metric: str,
        minutes: int = Query(15, ge=1, le=MAX_MINUTES),
        from_ts: int | None = Query(None, description="Inicio del rango (ms epoch). Con to_ts, sustituye a minutes"),
        to_ts: int | None = Query(None, description="Fin del rango (ms epoch)"),
        max_points: int | None = Query(None, ge=10, le=5000,
                                       description="Si el rango tiene más lecturas, se promedian por tramos"),
        device_id: str | None = None,
        sensor_id: str | None = None,
    ):
        if metric not in METRICS:
            raise HTTPException(404, f"Medida desconocida: {metric}")
        if (from_ts is None) != (to_ts is None):
            raise HTTPException(422, "from_ts y to_ts van juntos")
        if from_ts is not None:
            if to_ts <= from_ts:
                raise HTTPException(422, "to_ts debe ser posterior a from_ts")
            if to_ts - from_ts > MAX_RANGE_MS:
                raise HTTPException(422, f"El rango no puede superar {MAX_RANGE_MS // 86_400_000} días")
            since, until = from_ts, to_ts
        else:
            until = int(time.time() * 1000)
            since = until - minutes * 60_000
        # Tramo para que cada serie tenga como mucho max_points puntos (0 = lecturas sin agrupar).
        bucket = -(-(until - since) // max_points) if max_points else 0

        # Una serie por sensor de cada placa.
        by_sensor: dict[tuple[str, str], list[dict]] = defaultdict(list)
        for device, sensor, ts, value in app.state.db.query(metric, since, device_id, sensor_id,
                                                             until_ts=until, bucket_ms=bucket):
            by_sensor[(device, sensor)].append({"ts": ts, "value": round(value, 3)})
        return {
            "metric": metric,
            "unit": METRICS[metric]["unit"],
            "from_ts": since,
            "to_ts": until,
            "bucket_ms": bucket,
            "series": [{"device_id": d, "sensor_id": s, "points": pts} for (d, s), pts in sorted(by_sensor.items())],
        }

    @app.websocket("/ws/readings")
    async def ws_readings(ws: WebSocket):
        if not token_is_valid(ws.headers.get("authorization"), settings.api_token):
            # Cerrar antes de aceptar: el cliente recibe un 403 en el handshake.
            await ws.close(code=status.WS_1008_POLICY_VIOLATION)
            return
        hub: ReadingHub = app.state.hub
        await hub.connect(ws)
        try:
            while True:
                await ws.receive_text()  # el cliente no necesita enviar nada; solo mantiene la conexión
        except WebSocketDisconnect:
            pass
        finally:
            hub.disconnect(ws)

    return app
