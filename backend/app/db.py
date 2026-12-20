"""Persistencia en SQLite: una fila por (placa, sensor, medida, instante), más placas y sensores conocidos."""

import os
import sqlite3
import threading

SCHEMA_VERSION = 2

SCHEMA = """
CREATE TABLE IF NOT EXISTS measurements (
    id         INTEGER PRIMARY KEY AUTOINCREMENT,
    device_id  TEXT    NOT NULL,
    sensor_id  TEXT    NOT NULL,
    metric     TEXT    NOT NULL,
    value      REAL    NOT NULL,
    ts         INTEGER NOT NULL  -- epoch en milisegundos (UTC)
);
CREATE INDEX IF NOT EXISTS idx_measurements_metric_ts ON measurements (metric, ts);

CREATE TABLE IF NOT EXISTS devices (
    device_id TEXT    PRIMARY KEY,
    name      TEXT,               -- alias legible opcional (DEVICE_NAME del firmware)
    online    INTEGER NOT NULL DEFAULT 0,
    last_seen INTEGER
);

CREATE TABLE IF NOT EXISTS sensors (
    device_id TEXT NOT NULL,
    sensor_id TEXT NOT NULL,
    name      TEXT,               -- alias legible opcional (SENSORn_NAME del firmware)
    last_seen INTEGER,
    PRIMARY KEY (device_id, sensor_id)
);
"""


def _columns(conn: sqlite3.Connection, table: str) -> set[str]:
    return {row[1] for row in conn.execute(f"PRAGMA table_info({table})")}


def _migrate_v1(conn: sqlite3.Connection) -> None:
    """Versión 1: una "estación" por placa y sin sensores. Cada estación pasa a ser una placa con un
    único sensor llamado "default"; no se pierde ninguna lectura."""
    conn.executescript("""
        ALTER TABLE measurements RENAME COLUMN station_id TO device_id;
        ALTER TABLE measurements ADD COLUMN sensor_id TEXT NOT NULL DEFAULT 'default';
    """)
    conn.executescript(SCHEMA)
    if "station_id" in _columns(conn, "stations"):
        conn.execute("INSERT OR IGNORE INTO devices (device_id, online, last_seen) "
                     "SELECT station_id, online, last_seen FROM stations")
        conn.execute("DROP TABLE stations")
    conn.execute("INSERT OR IGNORE INTO devices (device_id, last_seen) "
                 "SELECT device_id, MAX(ts) FROM measurements GROUP BY device_id")
    conn.execute("INSERT OR IGNORE INTO sensors (device_id, sensor_id, last_seen) "
                 "SELECT device_id, sensor_id, MAX(ts) FROM measurements GROUP BY device_id, sensor_id")


class Database:
    def __init__(self, path: str) -> None:
        if path != ":memory:":
            os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
        self._conn = sqlite3.connect(path, check_same_thread=False)
        self._lock = threading.Lock()
        with self._lock, self._conn:
            if path != ":memory:":
                self._conn.execute("PRAGMA journal_mode=WAL")
            if "station_id" in _columns(self._conn, "measurements"):
                _migrate_v1(self._conn)
            self._conn.executescript(SCHEMA)
            self._conn.execute(f"PRAGMA user_version = {SCHEMA_VERSION}")

    def insert_reading(self, device_id: str, sensor_id: str, ts: int, values: dict[str, float],
                       device_name: str | None = None, sensor_name: str | None = None) -> None:
        rows = [(device_id, sensor_id, metric, value, ts) for metric, value in values.items()]
        with self._lock, self._conn:
            self._conn.executemany(
                "INSERT INTO measurements (device_id, sensor_id, metric, value, ts) VALUES (?, ?, ?, ?, ?)", rows)
            # Si envía lecturas, está en línea. El nombre es el que lleve el mensaje (sin nombre = se quita).
            self._conn.execute(
                "INSERT INTO devices (device_id, name, online, last_seen) VALUES (?, ?, 1, ?) "
                "ON CONFLICT(device_id) DO UPDATE SET name = excluded.name, online = 1, "
                "last_seen = MAX(COALESCE(last_seen, 0), excluded.last_seen)",
                (device_id, device_name, ts))
            self._conn.execute(
                "INSERT INTO sensors (device_id, sensor_id, name, last_seen) VALUES (?, ?, ?, ?) "
                "ON CONFLICT(device_id, sensor_id) DO UPDATE SET name = excluded.name, "
                "last_seen = MAX(COALESCE(last_seen, 0), excluded.last_seen)",
                (device_id, sensor_id, sensor_name, ts))

    def set_status(self, device_id: str, online: bool, ts: int) -> None:
        with self._lock, self._conn:
            self._conn.execute(
                "INSERT INTO devices (device_id, online, last_seen) VALUES (?, ?, ?) "
                "ON CONFLICT(device_id) DO UPDATE SET online = excluded.online, last_seen = excluded.last_seen",
                (device_id, int(online), ts))

    def query(self, metric: str, since_ts: int, device_id: str | None = None, sensor_id: str | None = None,
              until_ts: int | None = None, bucket_ms: int | None = None) -> list[tuple[str, str, int, float]]:
        """Lecturas de [since_ts, until_ts]. Con bucket_ms, la media de cada tramo de ese tamaño (con la hora
        del centro del tramo): así un rango de días se puede dibujar sin enviar decenas de miles de puntos.
        Los tramos van alineados a múltiplos de bucket_ms, no al inicio del rango: al desplazar la gráfica
        los tramos (y sus medias) no cambian, y los puntos no "bailan"."""
        where = "metric = ? AND ts >= ?"
        params: list[object] = [metric, since_ts]
        if until_ts is not None:
            where += " AND ts <= ?"
            params.append(until_ts)
        if device_id is not None:
            where += " AND device_id = ?"
            params.append(device_id)
        if sensor_id is not None:
            where += " AND sensor_id = ?"
            params.append(sensor_id)
        if bucket_ms and bucket_ms > 1:
            sql = (f"SELECT device_id, sensor_id, (ts / {int(bucket_ms)}) * {int(bucket_ms)} + {int(bucket_ms) // 2} AS t, "
                   f"AVG(value) FROM measurements WHERE {where} "
                   f"GROUP BY device_id, sensor_id, ts / {int(bucket_ms)} ORDER BY t")
        else:
            sql = f"SELECT device_id, sensor_id, ts, value FROM measurements WHERE {where} ORDER BY ts"
        with self._lock:
            return self._conn.execute(sql, params).fetchall()

    def devices(self) -> list[dict]:
        with self._lock:
            devices = self._conn.execute(
                "SELECT device_id, name, online, last_seen FROM devices ORDER BY device_id").fetchall()
            sensors = self._conn.execute(
                "SELECT device_id, sensor_id, name, last_seen FROM sensors ORDER BY device_id, sensor_id").fetchall()
        by_device: dict[str, list[dict]] = {}
        for d, s, name, last_seen in sensors:
            by_device.setdefault(d, []).append({"sensor_id": s, "name": name, "last_seen": last_seen})
        return [
            {"device_id": d, "name": name, "online": bool(online), "last_seen": last_seen,
             "sensors": by_device.get(d, [])}
            for d, name, online, last_seen in devices
        ]

    def close(self) -> None:
        with self._lock:
            self._conn.close()
