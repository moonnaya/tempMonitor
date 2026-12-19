import json
import time

import pytest
from fastapi.testclient import TestClient
from starlette.websockets import WebSocketDisconnect

from app.config import Settings
from app.main import create_app

TOKEN = "secreto-de-prueba"
AUTH = {"Authorization": f"Bearer {TOKEN}"}


@pytest.fixture
def client():
    app = create_app(Settings(api_token=TOKEN, db_path=":memory:", mqtt_enabled=False))
    with TestClient(app, headers=AUTH) as c:
        yield c


def publish(client, topic, payload: bytes):
    """Simula un mensaje MQTT pasando por el mismo Ingestor que usa el consumidor."""
    return client.portal.call(client.app.state.ingestor.handle, topic, payload)


def ingest(client, station, **values):
    return publish(client, f"tempstation/{station}/readings", json.dumps(values).encode())


def test_requires_token():
    with pytest.raises(RuntimeError):
        create_app(Settings(api_token="", mqtt_enabled=False))


@pytest.mark.parametrize("headers", [{}, {"Authorization": "Bearer otro"}, {"Authorization": TOKEN}])
def test_rejects_bad_token(client, headers):
    client.headers.clear()
    assert client.get("/api/metrics", headers=headers).status_code == 401
    assert client.get("/health").status_code == 200  # health no lleva token


def test_websocket_rejects_bad_token(client):
    client.headers.clear()
    with pytest.raises(WebSocketDisconnect):
        with client.websocket_connect("/ws/readings", headers={"Authorization": "Bearer otro"}) as ws:
            ws.receive_json()


def test_metrics(client):
    keys = [m["key"] for m in client.get("/api/metrics").json()]
    assert keys == ["temperature", "humidity", "pressure"]


def test_readings_grouped_by_station(client):
    ingest(client, "s1", temperature=20.0, humidity=50.0)
    ingest(client, "s2", temperature=22.0)
    ingest(client, "s1", temperature=20.5)

    body = client.get("/api/readings", params={"metric": "temperature", "minutes": 5}).json()
    assert body["unit"] == "°C"
    assert {s["station_id"]: [p["value"] for p in s["points"]] for s in body["series"]} == {
        "s1": [20.0, 20.5],
        "s2": [22.0],
    }

    only_s2 = client.get("/api/readings", params={"metric": "temperature", "station_id": "s2"}).json()
    assert [s["station_id"] for s in only_s2["series"]] == ["s2"]


def test_station_status(client):
    ingest(client, "s1", temperature=20.0)
    publish(client, "tempstation/s2/status", b"online")
    publish(client, "tempstation/s1/status", b"offline")
    stations = {s["station_id"]: s["online"] for s in client.get("/api/stations").json()}
    assert stations == {"s1": False, "s2": True}

    ingest(client, "s1", temperature=21.0)  # vuelve a enviar: en línea otra vez
    assert client.get("/api/stations").json()[0]["online"] is True


def test_readings_respects_window(client):
    db = client.app.state.db
    now = int(time.time() * 1000)
    db.insert_reading("s1", now - 20 * 60_000, {"pressure": 1000.0})
    db.insert_reading("s1", now - 60_000, {"pressure": 1010.0})
    series = client.get("/api/readings", params={"metric": "pressure", "minutes": 10}).json()["series"]
    assert [p["value"] for p in series[0]["points"]] == [1010.0]


def test_readings_validation(client):
    assert client.get("/api/readings", params={"metric": "viento"}).status_code == 404
    assert client.get("/api/readings", params={"metric": "temperature", "minutes": 0}).status_code == 422


def test_websocket_receives_readings_and_status(client):
    with client.websocket_connect("/ws/readings") as ws:
        ingest(client, "s1", temperature=19.5, pressure=1012.0)
        reading = ws.receive_json()
        publish(client, "tempstation/s1/status", b"offline")
        st = ws.receive_json()
    assert reading["type"] == "reading" and reading["station_id"] == "s1"
    assert reading["values"] == {"temperature": 19.5, "pressure": 1012.0}
    assert st == {"type": "status", "station_id": "s1", "online": False, "ts": st["ts"]}
