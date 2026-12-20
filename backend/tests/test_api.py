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


def ingest(client, device, sensor="i2c0", device_name=None, sensor_name=None, **values):
    data = {"deviceId": device, "sensorId": sensor, "values": values}
    if device_name:
        data["deviceName"] = device_name
    if sensor_name:
        data["sensorName"] = sensor_name
    return publish(client, f"tempstation/{device}/readings", json.dumps(data).encode())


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


def test_readings_one_series_per_sensor(client):
    # El escenario pedido: dos placas con dos sensores cada una
    ingest(client, "d1", "i2c0", temperature=20.0, humidity=50.0)
    ingest(client, "d1", "i2c1", temperature=21.0)
    ingest(client, "d2", "i2c0", temperature=22.0)
    ingest(client, "d2", "i2c1", temperature=23.0)
    ingest(client, "d1", "i2c0", temperature=20.5)

    body = client.get("/api/readings", params={"metric": "temperature", "minutes": 5}).json()
    assert body["unit"] == "°C"
    assert {(s["device_id"], s["sensor_id"]): [p["value"] for p in s["points"]] for s in body["series"]} == {
        ("d1", "i2c0"): [20.0, 20.5],
        ("d1", "i2c1"): [21.0],
        ("d2", "i2c0"): [22.0],
        ("d2", "i2c1"): [23.0],
    }

    only = client.get("/api/readings", params={"metric": "temperature", "device_id": "d2", "sensor_id": "i2c1"}).json()
    assert [(s["device_id"], s["sensor_id"]) for s in only["series"]] == [("d2", "i2c1")]


def test_devices_with_sensors_names_and_status(client):
    ingest(client, "d1", "i2c0", device_name="salon", sensor_name="ventana", temperature=20.0)
    ingest(client, "d1", "i2c1", device_name="salon", temperature=20.0)
    publish(client, "tempstation/d2/status", b"online")
    publish(client, "tempstation/d1/status", b"offline")

    devices = {d["device_id"]: d for d in client.get("/api/devices").json()}
    assert devices["d1"]["name"] == "salon" and devices["d1"]["online"] is False
    assert [(s["sensor_id"], s["name"]) for s in devices["d1"]["sensors"]] == [("i2c0", "ventana"), ("i2c1", None)]
    assert devices["d2"]["online"] is True and devices["d2"]["sensors"] == []

    ingest(client, "d1", temperature=21.0)  # vuelve a enviar: en línea otra vez
    assert {d["device_id"]: d["online"] for d in client.get("/api/devices").json()}["d1"] is True


def test_spoofed_device_is_not_stored(client):
    publish(client, "tempstation/d1/readings",
            json.dumps({"deviceId": "d2", "sensorId": "i2c0", "values": {"temperature": 99}}).encode())
    assert client.get("/api/readings", params={"metric": "temperature"}).json()["series"] == []


def test_readings_respects_window(client):
    db = client.app.state.db
    now = int(time.time() * 1000)
    db.insert_reading("d1", "i2c0", now - 20 * 60_000, {"pressure": 1000.0})
    db.insert_reading("d1", "i2c0", now - 60_000, {"pressure": 1010.0})
    series = client.get("/api/readings", params={"metric": "pressure", "minutes": 10}).json()["series"]
    assert [p["value"] for p in series[0]["points"]] == [1010.0]


def test_readings_by_range_and_downsampled(client):
    db = client.app.state.db
    day = 86_400_000
    t0 = 1_700_000_000_000
    # Dos días atrás: 10 lecturas, una por minuto, con valores 0..9
    for i in range(10):
        db.insert_reading("d1", "i2c0", t0 + i * 60_000, {"temperature": float(i)})
    db.insert_reading("d1", "i2c0", t0 + 2 * day, {"temperature": 50.0})  # fuera del rango pedido

    raw = client.get("/api/readings", params={"metric": "temperature", "from_ts": t0, "to_ts": t0 + 600_000}).json()
    assert [p["value"] for p in raw["series"][0]["points"]] == [float(i) for i in range(10)]
    assert raw["bucket_ms"] == 0

    # 20 minutos en ~10 puntos: tramos de 2 minutos con la media de las lecturas de cada uno. Los tramos van
    # alineados a múltiplos absolutos de su tamaño (no al inicio del rango) para que no cambien al desplazarse.
    ds = client.get("/api/readings", params={"metric": "temperature", "from_ts": t0, "to_ts": t0 + 1_200_000,
                                             "max_points": 10}).json()
    assert ds["bucket_ms"] == 120_000
    groups: dict[int, list[float]] = {}
    for i in range(10):
        groups.setdefault((t0 + i * 60_000) // 120_000, []).append(float(i))
    expected = [sum(v) / len(v) for _, v in sorted(groups.items())]
    points = ds["series"][0]["points"]
    assert [p["value"] for p in points] == expected
    assert len(points) <= 10 + 1  # el primer y el último tramo pueden quedar a medias

    # Desplazar el rango no cambia los tramos: los puntos comunes son idénticos
    shifted = client.get("/api/readings", params={"metric": "temperature", "from_ts": t0 + 240_000,
                                                  "to_ts": t0 + 1_440_000, "max_points": 10}).json()
    common = {p["ts"]: p["value"] for p in shifted["series"][0]["points"]}
    assert all(common[p["ts"]] == p["value"] for p in points if p["ts"] in common and p["ts"] >= t0 + 360_000)


@pytest.mark.parametrize("params", [{"from_ts": 10}, {"from_ts": 10, "to_ts": 5},
                                    {"from_ts": 0, "to_ts": 40 * 86_400_000}, {"max_points": 1}])
def test_readings_range_validation(client, params):
    assert client.get("/api/readings", params={"metric": "temperature", **params}).status_code == 422


def test_readings_validation(client):
    assert client.get("/api/readings", params={"metric": "viento"}).status_code == 404
    assert client.get("/api/readings", params={"metric": "temperature", "minutes": 0}).status_code == 422


def test_websocket_receives_readings_and_status(client):
    with client.websocket_connect("/ws/readings") as ws:
        ingest(client, "d1", "i2c1", device_name="salon", sensor_name="exterior", temperature=19.5, pressure=1012.0)
        reading = ws.receive_json()
        publish(client, "tempstation/d1/status", b"offline")
        st = ws.receive_json()
    assert reading["type"] == "reading"
    assert (reading["device_id"], reading["sensor_id"]) == ("d1", "i2c1")
    assert (reading["device_name"], reading["sensor_name"]) == ("salon", "exterior")
    assert reading["values"] == {"temperature": 19.5, "pressure": 1012.0}
    assert st == {"type": "status", "device_id": "d1", "online": False, "ts": st["ts"]}
