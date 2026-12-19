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

    @app.get("/api/stations", dependencies=protected)
    async def stations():
        return app.state.db.stations()

    @app.get("/api/readings", dependencies=protected)
    async def readings(
        metric: str,
        minutes: int = Query(15, ge=1, le=MAX_MINUTES),
        station_id: str | None = None,
    ):
        if metric not in METRICS:
            raise HTTPException(404, f"Medida desconocida: {metric}")
        since = int(time.time() * 1000) - minutes * 60_000
        by_station: dict[str, list[dict]] = defaultdict(list)
        for station, ts, value in app.state.db.query(metric, since, station_id):
            by_station[station].append({"ts": ts, "value": value})
        return {
            "metric": metric,
            "unit": METRICS[metric]["unit"],
            "series": [{"station_id": s, "points": pts} for s, pts in sorted(by_station.items())],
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
