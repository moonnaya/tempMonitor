"""Persistencia en SQLite: una fila por (estación, medida, instante) y el estado de cada estación."""

import os
import sqlite3
import threading

SCHEMA = """
CREATE TABLE IF NOT EXISTS measurements (
    id         INTEGER PRIMARY KEY AUTOINCREMENT,
    station_id TEXT    NOT NULL,
    metric     TEXT    NOT NULL,
    value      REAL    NOT NULL,
    ts         INTEGER NOT NULL  -- epoch en milisegundos (UTC)
);
CREATE INDEX IF NOT EXISTS idx_measurements_metric_ts
    ON measurements (metric, ts);

CREATE TABLE IF NOT EXISTS stations (
    station_id TEXT    PRIMARY KEY,
    online     INTEGER NOT NULL DEFAULT 0,
    last_seen  INTEGER            -- ms de la última lectura o cambio de estado
);
"""


class Database:
    def __init__(self, path: str) -> None:
        if path != ":memory:":
            os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
        self._conn = sqlite3.connect(path, check_same_thread=False)
        self._lock = threading.Lock()
        with self._lock:
            if path != ":memory:":
                self._conn.execute("PRAGMA journal_mode=WAL")
            self._conn.executescript(SCHEMA)
            # Bases de datos de la versión anterior: dar de alta las estaciones que ya tenían lecturas.
            self._conn.execute(
                "INSERT OR IGNORE INTO stations (station_id, last_seen) "
                "SELECT station_id, MAX(ts) FROM measurements GROUP BY station_id"
            )
            self._conn.commit()

    def insert_reading(self, station_id: str, ts: int, values: dict[str, float]) -> None:
        rows = [(station_id, metric, value, ts) for metric, value in values.items()]
        with self._lock, self._conn:
            self._conn.executemany(
                "INSERT INTO measurements (station_id, metric, value, ts) VALUES (?, ?, ?, ?)",
                rows,
            )
            # Si envía lecturas, está en línea.
            self._conn.execute(
                "INSERT INTO stations (station_id, online, last_seen) VALUES (?, 1, ?) "
                "ON CONFLICT(station_id) DO UPDATE SET online = 1, last_seen = MAX(COALESCE(last_seen, 0), excluded.last_seen)",
                (station_id, ts),
            )

    def set_status(self, station_id: str, online: bool, ts: int) -> None:
        with self._lock, self._conn:
            self._conn.execute(
                "INSERT INTO stations (station_id, online, last_seen) VALUES (?, ?, ?) "
                "ON CONFLICT(station_id) DO UPDATE SET online = excluded.online, last_seen = excluded.last_seen",
                (station_id, int(online), ts),
            )

    def query(self, metric: str, since_ts: int, station_id: str | None = None) -> list[tuple[str, int, float]]:
        sql = "SELECT station_id, ts, value FROM measurements WHERE metric = ? AND ts >= ?"
        params: list[object] = [metric, since_ts]
        if station_id is not None:
            sql += " AND station_id = ?"
            params.append(station_id)
        sql += " ORDER BY ts"
        with self._lock:
            return self._conn.execute(sql, params).fetchall()

    def stations(self) -> list[dict]:
        with self._lock:
            rows = self._conn.execute(
                "SELECT station_id, online, last_seen FROM stations ORDER BY station_id"
            ).fetchall()
        return [{"station_id": s, "online": bool(o), "last_seen": t} for s, o, t in rows]

    def close(self) -> None:
        with self._lock:
            self._conn.close()
