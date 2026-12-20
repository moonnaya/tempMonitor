import sqlite3

from app.db import SCHEMA_VERSION, Database


def test_migrates_v1_database(tmp_path):
    """Una base de datos de la versión con "estaciones" se convierte sin perder lecturas."""
    path = str(tmp_path / "v1.db")
    old = sqlite3.connect(path)
    old.executescript("""
        CREATE TABLE measurements (id INTEGER PRIMARY KEY AUTOINCREMENT, station_id TEXT NOT NULL,
            metric TEXT NOT NULL, value REAL NOT NULL, ts INTEGER NOT NULL);
        CREATE TABLE stations (station_id TEXT PRIMARY KEY, online INTEGER NOT NULL DEFAULT 0, last_seen INTEGER);
        INSERT INTO measurements (station_id, metric, value, ts) VALUES
            ('estacion-1', 'temperature', 21.0, 1000), ('estacion-1', 'humidity', 50.0, 1000);
        INSERT INTO stations VALUES ('estacion-1', 1, 1000);
    """)
    old.commit()
    old.close()

    db = Database(path)
    assert db.query("temperature", 0) == [("estacion-1", "default", 1000, 21.0)]
    assert db.devices() == [{"device_id": "estacion-1", "name": None, "online": True, "last_seen": 1000,
                             "sensors": [{"sensor_id": "default", "name": None, "last_seen": 1000}]}]
    db.close()

    # Abrirla otra vez no vuelve a migrar
    db = Database(path)
    assert len(db.query("humidity", 0)) == 1
    db.close()
    assert sqlite3.connect(path).execute("PRAGMA user_version").fetchone()[0] == SCHEMA_VERSION


def test_names_follow_the_latest_reading():
    db = Database(":memory:")
    db.insert_reading("d1", "i2c0", 1, {"temperature": 1.0}, "salon", "ventana")
    db.insert_reading("d1", "i2c0", 2, {"temperature": 1.0})  # se quitó el alias en el firmware
    dev = db.devices()[0]
    assert dev["name"] is None and dev["sensors"][0]["name"] is None
